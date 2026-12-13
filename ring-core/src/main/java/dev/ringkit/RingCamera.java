package dev.ringkit;

import org.json.JSONObject;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * A Ring camera or doorbell (also shared doorbells and third-party ONVIF cameras). {@link #data} is the device's
 * record from ring_devices; call {@link Ring#devices()} again for fresh values. Ported from ring-camera.ts.
 */
public final class RingCamera {
    private static final Pattern ZERO_UUID = Pattern.compile("^[0-]+$");

    public final long id, locationId;
    public final String name, kind;
    public final boolean doorbell;
    public final JSONObject data;
    private final Ring ring;

    RingCamera(Ring ring, JSONObject data, boolean doorbell) {
        this.ring = ring;
        this.data = data;
        this.id = data.optLong("id");
        this.locationId = data.optLong("location_id");
        this.name = data.optString("description", "Camera " + id);
        this.kind = data.optString("kind");
        this.doorbell = doorbell;
    }

    private JSONObject settings() {
        JSONObject s = data.optJSONObject("settings");
        return s == null ? new JSONObject() : s;
    }

    private JSONObject alerts() {
        JSONObject a = data.optJSONObject("alerts");
        return a == null ? new JSONObject() : a;
    }

    // ---- state ----

    public boolean hasLight() {
        return data.has("led_status");
    }

    public boolean hasSiren() {
        return data.has("siren_status");
    }

    public boolean isOffline() {
        return "offline".equals(alerts().optString("connection"));
    }

    public boolean hasLowBattery() {
        return "low".equals(alerts().optString("battery"));
    }

    public boolean isCharging() {
        return data.optBoolean("external_connection", false);
    }

    /** The lowest battery level (0-100), or null for wired cameras without a battery. */
    public Double batteryLevel() {
        return batteryLevel(data);
    }

    static Double batteryLevel(JSONObject data) {
        Double a = parseBattery(data.opt("battery_life")), b = parseBattery(data.opt("battery_life_2"));
        JSONObject health = data.optJSONObject("health");
        if (a == null && b == null) return null;
        if (health != null && !truthy(health.opt("battery_percentage")) && !truthy(health.opt("battery_present"))
                && !truthy(health.opt("second_battery_percentage"))) {
            return null;
        }
        return a == null ? b : b == null ? a : Math.min(a, b);
    }

    private static boolean truthy(Object o) {
        if (o == null || o == JSONObject.NULL) return false;
        if (o instanceof Boolean) return (Boolean) o;
        if (o instanceof Number) return ((Number) o).doubleValue() != 0;
        return !o.toString().isEmpty();
    }

    private static Double parseBattery(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        if (v instanceof Number) return ((Number) v).doubleValue();
        try {
            return Double.parseDouble(v.toString().trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }

    public boolean hasBattery() {
        return batteryLevel() != null;
    }

    public boolean operatingOnBattery() {
        return hasBattery() && !"wired".equals(settings().optString("power_mode"));
    }

    /** False for battery cameras and the wired doorbell (doorbell_graham_cracker), which can't snapshot while streaming. */
    public boolean canTakeSnapshotWhileRecording() {
        return !operatingOnBattery() && !"doorbell_graham_cracker".equals(kind);
    }

    public boolean isRingEdgeEnabled() {
        JSONObject sheila = settings().optJSONObject("sheila_settings");
        return sheila != null && sheila.optBoolean("local_storage_enabled", false);
    }

    /** A wired doorbell connected to a mechanical or digital chime in the house. */
    public boolean hasInHomeDoorbell() {
        JSONObject chime = settings().optJSONObject("chime_settings");
        if (!doorbell || chime == null) return false;
        int type = chime.optInt("type", -1);
        return type == 0 || type == 1; // DoorbellType.Mechanical, DoorbellType.Digital
    }

    public boolean inHomeDoorbellEnabled() {
        JSONObject chime = settings().optJSONObject("chime_settings");
        return chime != null && chime.optBoolean("enable", false);
    }

    /** Modes or the "record motion" setting can turn motion off, which also blocks snapshots. */
    public boolean snapshotsAreBlocked() {
        return settings().has("motion_detection_enabled") && !settings().optBoolean("motion_detection_enabled", true);
    }

    public boolean liveViewDisabled() {
        return settings().optBoolean("live_view_disabled", false);
    }

    String doorbotUrl(String path) {
        return Ring.CLIENT_API + "doorbots/" + id + "/" + path;
    }

    private String deviceUrl(String path) {
        return Ring.DEVICE_API + "devices/" + id + "/" + path;
    }

    // ---- controls ----

    /** Floodlight or spotlight on/off; false when this camera has no light. */
    public boolean setLight(boolean on) throws Exception {
        if (!hasLight()) return false;
        String state = on ? "on" : "off";
        ring.requestJson("PUT", doorbotUrl("floodlight_light_" + state), null);
        Ring.put(data, "led_status", state);
        return true;
    }

    /** Siren on/off; false when this camera has no siren. */
    public boolean setSiren(boolean on) throws Exception {
        if (!hasSiren()) return false;
        ring.requestJson("PUT", doorbotUrl("siren_" + (on ? "on" : "off")), null);
        Ring.put(data, "siren_status", Ring.json("seconds_remaining", on ? 1 : 0));
        return true;
    }

    /** PUT doorbots/{id} with {doorbot: {settings}}: a partial update of the settings in {@link #data}. */
    public void setSettings(JSONObject settings) throws Exception {
        ring.requestJson("PUT", doorbotUrl(""), Ring.json("doorbot", Ring.json("settings", settings)));
    }

    /** The newer per-device settings (motion zones, motion and video settings and more). */
    public JSONObject deviceSettings() throws Exception {
        return ring.getJson(deviceUrl("settings"));
    }

    /** PATCH a partial update of {@link #deviceSettings()}; returns the result. */
    public JSONObject setDeviceSettings(JSONObject settings) throws Exception {
        Object r = ring.requestJson("PATCH", deviceUrl("settings"), settings);
        return r instanceof JSONObject ? (JSONObject) r : new JSONObject();
    }

    /** Turns the in-house mechanical/digital chime for this doorbell on or off; false when there is none. */
    public boolean setInHomeDoorbell(boolean enable) throws Exception {
        if (!hasInHomeDoorbell()) return false;
        setSettings(Ring.json("chime_settings", Ring.json("enable", enable)));
        return true;
    }

    /** Wi-Fi signal, firmware, battery and more. */
    public JSONObject health() throws Exception {
        JSONObject r = ring.getJson(doorbotUrl("health"));
        JSONObject h = r.optJSONObject("device_health");
        return h == null ? r : h;
    }

    public void subscribeToDingEvents() throws Exception {
        ring.requestJson("POST", doorbotUrl("subscribe"), null);
    }

    public void unsubscribeFromDingEvents() throws Exception {
        ring.requestJson("POST", doorbotUrl("unsubscribe"), null);
    }

    public void subscribeToMotionEvents() throws Exception {
        ring.requestJson("POST", doorbotUrl("motions_subscribe"), null);
    }

    public void unsubscribeFromMotionEvents() throws Exception {
        ring.requestJson("POST", doorbotUrl("motions_unsubscribe"), null);
    }

    // ---- history and recordings ----

    /**
     * Event history: options such as limit, kind (ding, motion, on_demand), state, olderThanId (paging) and
     * favorites. Returns {events: [...], meta: {pagination_key}}.
     */
    public JSONObject events(Map<String, ?> options) throws Exception {
        return ring.getJson(Ring.CLIENT_API + "locations/" + data.optString("location_id") + "/devices/" + id + "/events"
                + Ring.query(options));
    }

    /** Recordings between two times (ms since 1970); order "asc" or "desc". Needs a Ring Protect plan. */
    public JSONObject videoSearch(long dateFrom, long dateTo, String order) throws Exception {
        return ring.getJson(Ring.CLIENT_API + "video_search/history?doorbot_id=" + id + "&date_from=" + dateFrom
                + "&date_to=" + dateTo + "&order=" + (order == null ? "asc" : order) + "&api_version=11&includes%5B%5D=pva");
    }

    /** Clips made from periodic snapshots between two times (ms since 1970). */
    public JSONObject periodicalFootage(long startAtMs, long endAtMs) throws Exception {
        return ring.getJson("https://api.ring.com/recordings/public/footages/" + id + "?start_at_ms=" + startAtMs
                + "&end_at_ms=" + endAtMs + "&kinds=online_periodical&kinds=offline_periodical");
    }

    /** A download URL for an event's recording (transcoded: Ring's re-encoded mp4 rather than the shared one). */
    public String recordingUrl(String dingId, boolean transcoded) throws Exception {
        String path = transcoded ? "recording" : "share/play";
        return ring.getJson(Ring.CLIENT_API + "dings/" + dingId + "/" + path + "?disable_redirect=true").optString("url");
    }

    /** Start and end of today in local time, for {@link #videoSearch} and {@link #periodicalFootage}. */
    public static long[] today() {
        java.util.Calendar c = java.util.Calendar.getInstance();
        c.set(java.util.Calendar.HOUR_OF_DAY, 0);
        c.set(java.util.Calendar.MINUTE, 0);
        c.set(java.util.Calendar.SECOND, 0);
        c.set(java.util.Calendar.MILLISECOND, 0);
        long start = c.getTimeInMillis();
        return new long[]{start, start + 24 * 60 * 60 * 1000L - 1};
    }

    // ---- snapshots ----

    /** Strips a ":suffix" from a snapshot uuid. */
    static String cleanSnapshotUuid(String uuid) {
        return uuid == null ? null : uuid.replaceAll(":.*$", "");
    }

    /** Ring sometimes sends an all-zero uuid, which the API rejects: treat it as missing. */
    static String usableSnapshotUuid(String uuid) {
        String clean = cleanSnapshotUuid(uuid);
        return clean == null || clean.isEmpty() || ZERO_UUID.matcher(clean).matches() ? null : uuid;
    }

    /** The last snapshot's time per Ring (x-time-millis), for {@link #nextSnapshot}'s afterMs. */
    private volatile long lastSnapshotTimeMillis;

    /** A fresh snapshot (forced), as ring-client-api's getSnapshot without caching. */
    public byte[] snapshot() throws Exception {
        if (snapshotsAreBlocked()) {
            throw new IOException("Motion detection is off for " + name + ", which prevents snapshots (Modes or Record Motion)");
        }
        if (isOffline()) throw new IOException(name + " is offline");
        return nextSnapshot(lastSnapshotTimeMillis, null, true, null);
    }

    /**
     * GET app-snaps.ring.com/snapshots/next: the first snapshot newer than afterMs, waiting up to maxWaitMs; force asks
     * the camera for a new one now. A uuid (from a push) asks for that event's snapshot.
     */
    public byte[] nextSnapshot(Long afterMs, Long maxWaitMs, boolean force, String uuid) throws Exception {
        Map<String, Object> q = new LinkedHashMap<>();
        q.put("after-ms", afterMs != null && afterMs > 0 ? afterMs : null);
        q.put("max-wait-ms", maxWaitMs);
        q.put("extras", force ? "force" : null);
        q.put("uuid", cleanSnapshotUuid(uuid));
        String search = Ring.query(q);
        Http.Response r = ring.request("GET", "https://app-snaps.ring.com/snapshots/next/" + id + (search.isEmpty() ? "?" : search),
                null, "image/jpeg");
        if (!r.ok() || r.body.length == 0) throw new Ring.RingException("snapshot of " + name, r.status, "");
        String t = r.header("x-time-millis");
        if (t != null) {
            try {
                lastSnapshotTimeMillis = Long.parseLong(t.trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return r.body;
    }

    /** An event's snapshot by its uuid (from a push or the event history). */
    public byte[] snapshotByUuid(String uuid) throws Exception {
        Http.Response r = ring.request("GET", Ring.CLIENT_API + "snapshots/uuid?uuid=" + cleanSnapshotUuid(uuid), null, "image/jpeg");
        if (!r.ok()) throw new Ring.RingException("snapshot " + uuid, r.status, "");
        return r.body;
    }

    // ---- live view ----

    /** Starts a live view over WebRTC with your peer connection (see {@link LiveCall}). */
    public LiveCall startLiveCall(LiveCall.PeerConnection pc, LiveCall.Listener listener) throws Exception {
        if (liveViewDisabled()) {
            throw new IOException("Live view is disabled for " + name + " by its Modes settings in the Ring app");
        }
        LiveCall call = new LiveCall(ring.liveViewTicket(), id, pc, listener);
        call.start();
        return call;
    }

    /** A live view negotiated with a single offer/answer over HTTPS (no trickle ICE), suited to browsers. */
    public SimpleWebRtcSession simpleWebRtcSession() {
        return new SimpleWebRtcSession(ring, this);
    }

    @Override
    public String toString() {
        return name + " (" + kind + ", " + id + ")";
    }
}
