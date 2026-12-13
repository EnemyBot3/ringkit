package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * A Ring location (a home): its cameras, chimes and intercoms, location modes, history, and — with an Alarm base
 * station or a Smart Lighting bridge — the hub connection for alarm and lighting devices. Ported from location.ts.
 *
 * <p>The hub parts are ported without hardware to test on; reports from Alarm/Smart Lighting owners are welcome.
 */
public final class RingLocation {
    public static final String MODE_DISARMED = "none", MODE_HOME = "some", MODE_AWAY = "all";
    private static final String DEVICE_LIST = "DeviceInfoDocGetList";
    private static final long WAIT_MS = 20_000;

    public interface HubListener {
        /** Every message from the hub (msg, datatype, src, body). */
        default void onMessage(JSONObject message) {
        }

        /** A device's data changed (already merged into {@link RingDevice#data}). */
        default void onDeviceUpdate(RingDevice device) {
        }

        default void onConnected(boolean connected) {
        }
    }

    public final String id, name;
    public final JSONObject details;
    public final boolean hasHubs, hasAlarmBaseStation;
    public final List<RingCamera> cameras = new ArrayList<>();
    public final List<RingChime> chimes = new ArrayList<>();
    public final List<RingIntercom> intercoms = new ArrayList<>();
    private final Ring ring;

    // hub connection
    private final List<HubListener> hubListeners = new CopyOnWriteArrayList<>();
    private final Map<String, RingDevice> devices = Collections.synchronizedMap(new LinkedHashMap<>());
    private final List<String> receivedLists = new CopyOnWriteArrayList<>(), offlineAssets = new CopyOnWriteArrayList<>();
    private volatile List<JSONObject> assets = new ArrayList<>();
    private volatile WebSocket socket;
    private volatile CountDownLatch allLists = new CountDownLatch(1);
    private volatile boolean disconnected;
    private int seq = 1;
    /** Tests: receives hub messages instead of a real connection. */
    java.util.function.Consumer<String> hubSink;

    RingLocation(Ring ring, JSONObject details, boolean hasHubs, boolean hasAlarmBaseStation) {
        this.ring = ring;
        this.details = details;
        this.id = details.optString("location_id");
        this.name = details.optString("name");
        this.hasHubs = hasHubs;
        this.hasAlarmBaseStation = hasAlarmBaseStation;
    }

    // ---- REST: history, monitoring, modes ----

    /** Alarm and device history (options such as limit, offset, category; maxLevel defaults to 50). */
    public JSONArray history(Map<String, Object> options) throws Exception {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("accountId", id);
        if (options != null) q.putAll(options);
        if (q.get("maxLevel") == null) q.put("maxLevel", 50);
        Object r = ring.requestJson("GET", Ring.APP_API + "rs/history" + Ring.query(q), null);
        return r instanceof JSONArray ? (JSONArray) r : new JSONArray();
    }

    /** Camera events for the whole location (options as {@link RingCamera#events}). */
    public JSONObject cameraEvents(Map<String, ?> options) throws Exception {
        return ring.getJson(Ring.CLIENT_API + "locations/" + id + "/events" + Ring.query(options));
    }

    /** Professional monitoring status. */
    public JSONObject accountMonitoringStatus() throws Exception {
        return ring.getJson(Ring.APP_API + "rs/monitoring/accounts/" + id);
    }

    /** {mode: home/away/disarmed/disabled/unset, readOnly, ...}; for locations without an Alarm. */
    public JSONObject locationMode() throws Exception {
        return ring.getJson(Ring.APP_API + "mode/location/" + id);
    }

    /** mode: "home", "away" or "disarmed". */
    public JSONObject setLocationMode(String mode) throws Exception {
        return (JSONObject) ring.requestJson("POST", Ring.APP_API + "mode/location/" + id, Ring.json("mode", mode));
    }

    public void disableLocationModes() throws Exception {
        ring.requestJson("DELETE", Ring.APP_API + "mode/location/" + id + "/settings", null);
    }

    public JSONObject enableLocationModes() throws Exception {
        Object r = ring.requestJson("POST", Ring.APP_API + "mode/location/" + id + "/settings/setup", null);
        return r instanceof JSONObject ? (JSONObject) r : new JSONObject();
    }

    public JSONObject locationModeSettings() throws Exception {
        return ring.getJson(Ring.APP_API + "mode/location/" + id + "/settings");
    }

    public JSONObject setLocationModeSettings(JSONObject settings) throws Exception {
        return (JSONObject) ring.requestJson("POST", Ring.APP_API + "mode/location/" + id + "/settings", settings);
    }

    public JSONObject locationModeSharing() throws Exception {
        return ring.getJson(Ring.APP_API + "mode/location/" + id + "/sharing");
    }

    public JSONObject setLocationModeSharing(boolean sharedUsersEnabled) throws Exception {
        return (JSONObject) ring.requestJson("POST", Ring.APP_API + "mode/location/" + id + "/sharing",
                Ring.json("sharedUsersEnabled", sharedUsersEnabled));
    }

    /** True when this location (cameras, no Alarm) can switch modes. */
    public boolean supportsLocationModeSwitching() throws Exception {
        if (hasAlarmBaseStation || cameras.isEmpty()) return false;
        JSONObject m = locationMode();
        String mode = m.optString("mode");
        return !m.optBoolean("readOnly") && !"disabled".equals(mode) && !"unset".equals(mode);
    }

    /** Turns a Smart Lighting group on or off for some seconds. */
    public Object setLightGroup(String groupId, boolean on, int durationSeconds) throws Exception {
        return ring.requestJson("POST", "https://api.ring.com/groups/v1/locations/" + id + "/groups/" + groupId + "/devices",
                Ring.json("lights_on", Ring.json("duration_seconds", durationSeconds, "enabled", on)));
    }

    // ---- alarm ----

    /** Dispatch a burglar alarm to professional monitoring (needs an Alarm base station). */
    public Object triggerBurglarAlarm() throws Exception {
        return triggerAlarm("user-verified-burglar-xa");
    }

    /** Dispatch a fire alarm to professional monitoring (needs an Alarm base station). */
    public Object triggerFireAlarm() throws Exception {
        return triggerAlarm("user-verified-fire-xa");
    }

    private Object triggerAlarm(String signalType) throws Exception {
        if (hubSink == null) connect();
        JSONObject base = null;
        for (JSONObject a : assets) if ("base_station_v1".equals(a.optString("kind"))) base = a;
        if (base == null) throw new IOException("cannot dispatch alarms without an alarm base station");
        long now = System.currentTimeMillis();
        return ring.requestJson("POST", Ring.APP_API + "rs/monitoring/accounts/" + id + "/assets/" + base.optString("uuid")
                + "/userAlarm", Ring.json("alarmSessionUuid", UUID.randomUUID().toString(), "currentTsMs", now,
                "eventOccurredTime", now, "signalType", signalType));
    }

    public RingDevice securityPanel() throws Exception {
        for (RingDevice d : devices()) if ("security-panel".equals(d.deviceType)) return d;
        throw new IOException("no security panel at " + name);
    }

    /** "none" (disarmed), "some" (home) or "all" (away). */
    public String alarmMode() throws Exception {
        return securityPanel().data.optString("mode");
    }

    /**
     * Arms or disarms ("none", "some", "all"), bypassing the given sensor zids, and waits for the panel to confirm.
     * Fails when sensors need bypassing (only possible in the Ring app).
     */
    public void setAlarmMode(String mode, List<String> bypassSensorZids) throws Exception {
        RingDevice panel = securityPanel();
        JSONObject data = Ring.json("mode", mode);
        if (bypassSensorZids != null) Ring.put(data, "bypass", new JSONArray(bypassSensorZids));
        CountDownLatch updated = new CountDownLatch(1);
        HubListener wait = new HubListener() {
            @Override
            public void onDeviceUpdate(RingDevice device) {
                if (device == panel) updated.countDown();
            }
        };
        addHubListener(wait);
        try {
            panel.sendCommand("security-panel.switch-mode", data);
            if (!updated.await(WAIT_MS, TimeUnit.MILLISECONDS) || !mode.equals(panel.data.optString("mode"))) {
                throw new IOException("failed to set the alarm mode to \"" + mode + "\"; sensors may need bypassing in the Ring app");
            }
        } finally {
            hubListeners.remove(wait);
        }
    }

    public void disarm() throws Exception {
        setAlarmMode(MODE_DISARMED, null);
    }

    public void armHome(List<String> bypassSensorZids) throws Exception {
        setAlarmMode(MODE_HOME, bypassSensorZids);
    }

    public void armAway(List<String> bypassSensorZids) throws Exception {
        setAlarmMode(MODE_AWAY, bypassSensorZids);
    }

    public void soundSiren() throws Exception {
        securityPanel().sendCommand("security-panel.sound-siren", null);
    }

    public void silenceSiren() throws Exception {
        securityPanel().sendCommand("security-panel.silence-siren", null);
    }

    // ---- hub connection (Alarm base stations, Smart Lighting bridges) ----

    public void addHubListener(HubListener l) {
        hubListeners.add(l);
    }

    public void removeHubListener(HubListener l) {
        hubListeners.remove(l);
    }

    /** The alarm and lighting devices on this location's hubs (connects first if needed). */
    public List<RingDevice> devices() throws Exception {
        if (!hasHubs) return Collections.emptyList();
        connect();
        if (!allLists.await(WAIT_MS, TimeUnit.MILLISECONDS)) throw new IOException("the hubs at " + name + " did not list their devices");
        synchronized (devices) {
            return new ArrayList<>(devices.values());
        }
    }

    /** Rooms on a hub: {@code RoomGetList}. */
    public JSONObject roomList(String assetId) throws Exception {
        return request("RoomGetList", assetId);
    }

    /** Opens the hub WebSocket (once; reconnects itself). */
    public synchronized void connect() throws Exception {
        if (!hasHubs) throw new IOException("location " + name + " has no hubs");
        if (socket != null && socket.isOpen()) return;
        disconnected = false;
        JSONObject t = ring.getJson(Ring.APP_API + "clap/tickets?locationID=" + id
                + "&enableExtendedEmergencyCellUsage=true&requestedTransport=ws");
        List<JSONObject> supported = new ArrayList<>();
        for (JSONObject a : Ring.list(t.optJSONArray("assets"))) {
            String kind = a.optString("kind");
            if (kind.startsWith("base_station") || kind.startsWith("beams_bridge")) supported.add(a);
        }
        if (supported.isEmpty()) throw new IOException("no alarm hubs or lighting bridges found at " + name);
        assets = supported;
        receivedLists.clear();
        offlineAssets.clear();
        allLists = new CountDownLatch(1);
        socket = WebSocket.connect("wss://" + t.getString("host") + "/ws?authcode=" + t.getString("ticket") + "&ack=false",
                null, new WebSocket.Listener() {
                    @Override
                    public void onOpen(WebSocket ws) {
                        for (HubListener l : hubListeners) l.onConnected(true);
                    }

                    @Override
                    public void onMessage(WebSocket ws, String text) {
                        onHubMessage(text);
                    }

                    @Override
                    public void onClosed(WebSocket ws, int code, String reason, Exception error) {
                        for (HubListener l : hubListeners) l.onConnected(false);
                        reconnectLater();
                    }
                });
        for (JSONObject a : supported) send(DEVICE_LIST, null, a.optString("uuid"), null);
    }

    private void reconnectLater() {
        if (disconnected) return;
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(1000);
                synchronized (this) {
                    socket = null;
                }
                connect();
            } catch (Exception e) {
                if (!disconnected) reconnectLater();
            }
        }, "ring-hub-reconnect");
        t.setDaemon(true);
        t.start();
    }

    void setAssetsForTest(List<JSONObject> assets) {
        this.assets = assets;
    }

    public void disconnect() {
        disconnected = true;
        WebSocket s = socket;
        if (s != null) s.close(1000, "");
    }

    /** Sends {channel: "message", msg: {msg, datatype, dst, body, seq}} to a hub. */
    public void send(String msg, String datatype, String dst, Object body) throws Exception {
        if (hubSink == null) connect();
        JSONObject m = Ring.json("msg", msg, "dst", dst);
        if (datatype != null) Ring.put(m, "datatype", datatype);
        if (body != null) Ring.put(m, "body", body);
        synchronized (this) {
            Ring.put(m, "seq", seq++);
        }
        String text = Ring.json("channel", "message", "msg", m).toString();
        if (hubSink != null) hubSink.accept(text);
        else socket.send(text);
    }

    /** Sends a request and waits for the hub's answer of the same type. */
    private JSONObject request(String type, String assetId) throws Exception {
        CountDownLatch got = new CountDownLatch(1);
        JSONObject[] answer = new JSONObject[1];
        HubListener l = new HubListener() {
            @Override
            public void onMessage(JSONObject message) {
                if (type.equals(message.optString("msg")) && assetId.equals(message.optString("src"))) {
                    answer[0] = message;
                    got.countDown();
                }
            }
        };
        addHubListener(l);
        try {
            send(type, null, assetId, null);
            if (!got.await(WAIT_MS, TimeUnit.MILLISECONDS)) throw new IOException(type + ": no answer from the hub");
            return answer[0];
        } finally {
            hubListeners.remove(l);
        }
    }

    private void onHubMessage(String text) {
        JSONObject outer;
        try {
            outer = new JSONObject(text);
        } catch (Exception e) {
            return;
        }
        JSONObject message = outer.optJSONObject("msg");
        if (message == null) return;
        for (HubListener l : hubListeners) l.onMessage(message);
        if ("HubDisconnectionEventType".equals(message.optString("datatype"))) {
            WebSocket s = socket;
            if (s != null) s.close(1000, ""); // reconnects
            return;
        }
        String msg = message.optString("msg"), src = message.optString("src");
        if (DEVICE_LIST.equals(msg)) {
            JSONArray list = message.optJSONArray("body");
            if (list != null) {
                for (JSONObject raw : Ring.list(list)) mergeDevice(flatten(raw), src, false);
                if (!receivedLists.contains(src)) receivedLists.add(src);
                boolean all = true;
                for (JSONObject a : assets) all &= receivedLists.contains(a.optString("uuid"));
                if (all) allLists.countDown();
            }
        }
        if ("DataUpdate".equals(outer.optString("channel"))) {
            if ("DeviceInfoDocType".equals(message.optString("datatype"))) {
                JSONArray list = message.optJSONArray("body");
                if (list != null) for (JSONObject raw : Ring.list(list)) mergeDevice(flatten(raw), src, true);
            } else if ("SessionInfo".equals(msg)) {
                for (JSONObject s : Ring.list(message.optJSONArray("body"))) sessionInfo(s);
            }
        }
    }

    /** Hub sessions coming back online re-request their device list. */
    private void sessionInfo(JSONObject s) {
        String uuid = s.optString("assetUuid");
        boolean known = false;
        for (JSONObject a : assets) known |= uuid.equals(a.optString("uuid"));
        if (!known) return;
        if ("online".equals(s.optString("connectionStatus"))) {
            if (offlineAssets.remove(uuid)) {
                try {
                    send(DEVICE_LIST, null, uuid, null);
                } catch (Exception ignored) {
                }
            }
        } else if (!offlineAssets.contains(uuid)) {
            offlineAssets.add(uuid);
        }
    }

    /** general.v2 and device.v1 merged into one object, as ring-client-api's flattenDeviceData. */
    static JSONObject flatten(JSONObject raw) {
        JSONObject out = new JSONObject();
        JSONObject general = raw.optJSONObject("general"), device = raw.optJSONObject("device");
        mergeInto(out, general == null ? null : general.optJSONObject("v2"));
        mergeInto(out, device == null ? null : device.optJSONObject("v1"));
        return out;
    }

    static void mergeInto(JSONObject target, JSONObject from) {
        if (from == null) return;
        for (java.util.Iterator<String> it = from.keys(); it.hasNext(); ) {
            String k = it.next();
            Ring.put(target, k, from.opt(k));
        }
    }

    private void mergeDevice(JSONObject flat, String assetId, boolean update) {
        String zid = flat.optString("zid");
        if (zid.isEmpty()) return;
        RingDevice d;
        synchronized (devices) {
            d = devices.get(zid);
            if (d == null) {
                if (update) return; // updates for devices not listed yet
                devices.put(zid, new RingDevice(this, flat, assetId));
                return;
            }
        }
        mergeInto(d.data, flat);
        for (HubListener l : hubListeners) l.onDeviceUpdate(d);
    }

    /** The devices whose parent is the given device (e.g. a keypad's components). */
    public List<RingDevice> componentsOf(RingDevice parent) {
        List<RingDevice> out = new ArrayList<>();
        synchronized (devices) {
            for (RingDevice d : devices.values()) if (parent.zid.equals(d.data.optString("parentZid"))) out.add(d);
        }
        return out;
    }

    @Override
    public String toString() {
        return name + " (" + id + ")";
    }
}
