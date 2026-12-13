package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * An unofficial client for Ring's cloud API, ported from ring-client-api (MIT, github.com/dgreif/ring): sign-in with
 * two-step verification, locations, cameras and doorbells, chimes, intercoms, alarm and lighting hubs, history,
 * snapshots, live view signalling, and real-time events over push (no Google Play services needed).
 *
 * <p>Persist {@link #state()} whenever {@link Listener#onStateChanged} fires; it holds the refresh token, the hardware
 * id and the push credentials, and is all that is needed to start again without signing in.
 */
public final class Ring {
    public static final String CLIENT_API = "https://api.ring.com/clients_api/";
    public static final String DEVICE_API = "https://api.ring.com/devices/v1/";
    public static final String COMMANDS_API = "https://api.ring.com/commands/v1/";
    public static final String APP_API = "https://prd-api-us.prd.rings.solutions/api/v1/";
    private static final String OAUTH = "https://oauth.ring.com/oauth/token";
    static final String USER_AGENT = "android:com.ringapp";
    static final int API_VERSION = 11;
    /** Ring's Android app's Firebase project (public values, as used by ring-client-api). */
    private static final PushReceiver.FirebaseApp RING_FIREBASE = new PushReceiver.FirebaseApp(
            "AIzaSyCv-hdFBmmdBBJadNy-TFwB-xN_H5m3Bk8", "ring-17770", "1:876313859327:android:e10ec6ddb3c81f39");
    private static final long SESSION_REFRESH_MS = 12 * 60 * 60 * 1000L;
    private static final int[] RETRY_ERROR_CODES = {7050, 7019, 7061, 7062, 7063}; // no asset, offline, cell backup, updating, maintenance

    /** Push categories (android_config.category, or gcmData.action for older v1 pushes). */
    public static final String DING = "com.ring.pn.live-event.ding";
    public static final String MOTION = "com.ring.pn.live-event.motion";
    public static final String INTERCOM_DING = "com.ring.pn.live-event.intercom";
    public static final String INTERCOM_UNLOCK = "com.ring.push.INTERCOM_UNLOCK_FROM_APP";
    public static final String ALARM_MODE_NONE = "com.ring.push.HANDLE_NEW_SECURITY_PANEL_MODE_NONE_NOTICE";
    public static final String ALARM_MODE_SOME = "com.ring.push.HANDLE_NEW_SECURITY_PANEL_MODE_SOME_NOTICE";
    public static final String ALARM_SOUND_SIREN = "com.ring.push.HANDLE_NEW_USER_SOUND_SIREN";
    public static final String ALARM_SILENCE_SIREN = "com.ring.push.HANDLE_NEW_NON_ALARM_SIREN_SILENCED";

    /** Thrown by {@link #signIn} when Ring wants a verification code; ask the user, then call it again with the code. */
    public static final class NeedsCode extends Exception {
        public final String prompt;

        NeedsCode(String prompt) {
            super(prompt);
            this.prompt = prompt;
        }
    }

    /** A request Ring answered with an error status. */
    public static final class RingException extends IOException {
        public final int status;
        public final String body;

        RingException(String what, int status, String body) {
            super(what + ": HTTP " + status + (body == null || body.isEmpty() ? "" : " " + body));
            this.status = status;
            this.body = body;
        }
    }

    /** Sends HTTP requests; replace with {@link #setTransport} to test or record. */
    public interface Transport {
        Http.Response send(String method, String url, Map<String, String> headers, byte[] body) throws IOException;
    }

    /** A push from Ring: doorbell press, motion, intercom ding or unlock, or an alarm notice. */
    public static final class Event {
        public final long deviceId;
        /** Alarm pushes name their device by zid rather than id. */
        public final String deviceZid;
        public final String deviceName, category, subtype, dingId, snapshotUuid;
        public final JSONObject raw;

        Event(JSONObject n) {
            raw = n;
            JSONObject data = n.optJSONObject("data");
            JSONObject device = data == null ? null : data.optJSONObject("device");
            JSONObject event = data == null ? null : data.optJSONObject("event");
            JSONObject ding = event == null ? null : event.optJSONObject("ding");
            JSONObject img = data == null ? null : data.optJSONObject("img");
            JSONObject gcm = data == null ? null : data.optJSONObject("gcmData");
            JSONObject alarm = gcm == null ? null : gcm.optJSONObject("alarm_meta");
            deviceId = device == null ? 0 : device.optLong("id");
            deviceZid = alarm == null ? "" : alarm.optString("device_zid");
            deviceName = device == null ? "" : device.optString("name");
            JSONObject android = n.optJSONObject("android_config");
            category = android != null ? android.optString("category") : gcm != null ? gcm.optString("action") : "";
            subtype = ding == null ? "" : ding.optString("subtype");
            dingId = ding == null ? "" : ding.optString("id");
            snapshotUuid = RingCamera.usableSnapshotUuid(img == null ? null : img.optString("snapshot_uuid", null));
        }

        /** How long ago Ring says this happened (0 when it doesn't say). */
        public long ageMs() {
            try {
                JSONObject data = raw.optJSONObject("data");
                JSONObject event = data == null ? null : data.optJSONObject("event");
                JSONObject ding = event == null ? null : event.optJSONObject("ding");
                String at = ding == null ? "" : ding.optString("created_at");
                if (at.isEmpty() && event != null) at = event.optString("created_at");
                if (at.isEmpty()) return 0;
                return System.currentTimeMillis() - java.time.Instant.parse(at).toEpochMilli();
            } catch (Exception e) {
                return 0;
            }
        }

        public boolean isDoorbell() {
            return DING.equals(category);
        }

        public boolean isMotion() {
            return MOTION.equals(category);
        }

        public boolean isIntercomDing() {
            return INTERCOM_DING.equals(category);
        }

        public boolean isIntercomUnlock() {
            return INTERCOM_UNLOCK.equals(category);
        }
    }

    public interface Listener {
        void onEvent(Event event);

        /** Save {@link Ring#state()}: the refresh token or push credentials changed. */
        void onStateChanged();

        default void onStatus(String status) {
        }
    }

    /** Everything ring_devices lists, sorted into kinds. */
    public static final class Devices {
        public final List<RingCamera> cameras = new ArrayList<>();
        public final List<RingChime> chimes = new ArrayList<>();
        public final List<RingIntercom> intercoms = new ArrayList<>();
        /** Alarm base stations and lighting bridges: their devices are reached through {@link RingLocation}. */
        public final List<JSONObject> baseStations = new ArrayList<>(), beamBridges = new ArrayList<>();
        public final List<JSONObject> thirdPartyGarageDoorOpeners = new ArrayList<>(), unknown = new ArrayList<>();
        public JSONObject raw;
    }

    private final JSONObject state;
    private final String deviceModel;
    private volatile Transport transport = Http::request;
    private volatile String accessToken;
    private volatile long accessExpires;
    private volatile long sessionAt;
    private PushReceiver push;
    private Listener listener;
    private final Map<String, Long> recentDings = new LinkedHashMap<>();

    /**
     * @param state       saved state (or an empty object). A refresh token made by ring-client-api can be imported
     *                    with {@link #importRingClientApiToken}.
     * @param deviceModel how this client shows in Ring's Control Center (Authorized Client Devices).
     */
    public Ring(JSONObject state, String deviceModel) {
        this.state = state;
        this.deviceModel = deviceModel;
        if (!state.has("hardwareId")) put(state, "hardwareId", UUID.randomUUID().toString());
    }

    /** JSONObject.put without the checked JSONException Android's org.json declares. */
    static JSONObject put(JSONObject o, String key, Object value) {
        try {
            return o.put(key, value);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    static JSONObject json(Object... keyValues) {
        JSONObject o = new JSONObject();
        for (int i = 0; i < keyValues.length; i += 2) put(o, (String) keyValues[i], keyValues[i + 1]);
        return o;
    }

    public JSONObject state() {
        return state;
    }

    public String hardwareId() {
        return state.optString("hardwareId");
    }

    public boolean signedIn() {
        return state.has("refreshToken");
    }

    public void setTransport(Transport transport) {
        this.transport = transport;
    }

    /**
     * Takes over a refresh token from ring-client-api (its base64 {rt, hid, pnc} form, or a bare Ring refresh token),
     * keeping its hardware id so Ring sees the same client.
     */
    public static JSONObject importRingClientApiToken(String token) {
        JSONObject state = new JSONObject();
        try {
            JSONObject c = new JSONObject(new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8));
            put(state, "refreshToken", c.getString("rt"));
            if (c.has("hid")) put(state, "hardwareId", c.getString("hid"));
        } catch (Exception bare) {
            put(state, "refreshToken", token);
        }
        return state;
    }

    // ---- sign-in, auth and session ----

    /** Signs in with email and password; throws {@link NeedsCode} when Ring sends a verification code. */
    public void signIn(String email, String password, String code) throws Exception {
        token(json("grant_type", "password", "username", email, "password", password), code);
    }

    private synchronized void token(JSONObject grant, String code) throws Exception {
        put(grant, "client_id", "ring_official_android");
        put(grant, "scope", "client");
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("Accept", "application/json");
        h.put("2fa-support", "true");
        h.put("2fa-code", code == null ? "" : code);
        h.put("hardware_id", hardwareId());
        h.put("User-Agent", USER_AGENT);
        boolean refreshing = "refresh_token".equals(grant.optString("grant_type"));
        Http.Response r = sendWithNetworkRetry("POST", OAUTH, h, grant.toString().getBytes(StandardCharsets.UTF_8), refreshing ? 6 : 0);
        String text = r.text();
        JSONObject body = parseObject(text);
        if (refreshing && !r.ok()) {
            if ((r.status == 400 || r.status == 401) && "invalid_grant".equals(body.optString("error"))) {
                // The refresh token is dead: drop it so the caller signs in again.
                state.remove("refreshToken");
                if (listener != null) listener.onStateChanged();
                throw new RingException("the refresh token was rejected; sign in again", r.status, text);
            }
            throw new RingException("refreshing the access token failed (the refresh token was kept)", r.status, text);
        }
        if (r.status == 412 || (r.status == 400 && body.optString("error").startsWith("Verification Code"))) {
            String prompt;
            if (r.status == 400) prompt = "That code was not accepted. Please try again";
            else if (body.has("tsv_state")) {
                prompt = "totp".equals(body.optString("tsv_state")) ? "Enter the code from your authenticator app"
                        : "Enter the code sent to " + body.optString("phone") + " by " + body.optString("tsv_state");
            } else prompt = "Enter the code sent to your text/email";
            throw new NeedsCode(prompt);
        }
        if ("too many requests from dependency service".equals(body.optString("error_description"))) {
            throw new RingException("too many 2fa codes requested (Ring allows 10 in 10 minutes); wait 10 minutes", r.status, text);
        }
        if (!r.ok()) throw new RingException("sign-in failed; check the email and password", r.status, text);
        if (!body.has("refresh_token") || body.optString("refresh_token").isEmpty()) {
            throw new IOException("Ring answered without a refresh token; the old one was kept");
        }
        accessToken = body.getString("access_token");
        accessExpires = System.currentTimeMillis() + (body.optLong("expires_in", 3600) - 60) * 1000;
        put(state, "refreshToken", body.getString("refresh_token"));
        if (listener != null) listener.onStateChanged();
        sessionAt = 0;
    }

    private static JSONObject parseObject(String text) {
        try {
            return new JSONObject(text);
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private void ensureAuth() throws Exception {
        if (accessToken != null && System.currentTimeMillis() < accessExpires) return;
        if (!signedIn()) throw new IllegalStateException("not signed in");
        token(json("grant_type", "refresh_token", "refresh_token", state.getString("refreshToken")), null);
    }

    /** POST clients_api/session; renewed every 12 hours (Ring drops sessions after about a day). */
    private synchronized void ensureSession() throws Exception {
        ensureAuth();
        if (sessionAt != 0 && System.currentTimeMillis() - sessionAt < SESSION_REFRESH_MS) return;
        for (int attempt = 0; ; attempt++) {
            JSONObject body = json("device", json(
                    "hardware_id", hardwareId(),
                    "metadata", json("api_version", API_VERSION, "device_model", deviceModel),
                    "os", "android"));
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Content-Type", "application/json");
            h.put("Accept", "application/json");
            h.put("authorization", "Bearer " + accessToken);
            Http.Response r = sendWithNetworkRetry("POST", CLIENT_API + "session", h, body.toString().getBytes(StandardCharsets.UTF_8), 6);
            if (r.ok()) {
                sessionAt = System.currentTimeMillis();
                return;
            }
            if (r.status == 401 && attempt < 2) {
                accessToken = null;
                ensureAuth();
                continue;
            }
            if (r.status == 429 && attempt < 3) {
                String retryAfter = r.header("retry-after");
                long wait;
                try {
                    wait = Long.parseLong(retryAfter.trim());
                } catch (Exception e) {
                    wait = 200;
                }
                Thread.sleep((wait + 1) * 1000);
                continue;
            }
            throw new RingException("session", r.status, r.text());
        }
    }

    /** The wait before retry n after no response: 5 s doubling to 60 s, with jitter (as ring-client-api). */
    static long retryDelayMs(int retry) {
        long wait = Math.min(5000L << Math.min(retry, 10), 60_000L);
        double min = wait * 0.8, max = Math.min(wait * 1.2, 60_000);
        return Math.round(min + (max - min) * Math.random());
    }

    private Http.Response sendWithNetworkRetry(String method, String url, Map<String, String> h, byte[] body, int retries)
            throws Exception {
        for (int retry = 0; ; retry++) {
            try {
                return transport.send(method, url, h, body);
            } catch (IOException noResponse) {
                if (retry >= retries) throw noResponse;
                Thread.sleep(retryDelayMs(retry));
            }
        }
    }

    /**
     * An authenticated request to Ring, handling an expired token (401), a lost session (404 naming this hardware id),
     * gateway timeouts (504) and devices that are busy, offline or updating (Ring error codes 7019/7050/7061-7063).
     * Returns the response whatever its status.
     */
    public Http.Response request(String method, String url, JSONObject json, String accept) throws Exception {
        for (int attempt = 0; ; attempt++) {
            ensureSession();
            Map<String, String> h = new LinkedHashMap<>();
            // As ring-client-api: JSON requests carry Content-Type and Accept application/json even without a body.
            if (accept == null) {
                h.put("Content-Type", "application/json");
                h.put("Accept", "application/json");
            } else h.put("Accept", accept);
            byte[] body = json == null ? null : json.toString().getBytes(StandardCharsets.UTF_8);
            h.put("authorization", "Bearer " + accessToken);
            h.put("hardware_id", hardwareId());
            h.put("User-Agent", USER_AGENT);
            Http.Response r = sendWithNetworkRetry(method, url, h, body, "image/jpeg".equals(accept) ? 0 : 6);
            if (attempt >= 3) return r;
            if (r.status == 401) {
                accessToken = null;
                continue;
            }
            if (r.status == 504) {
                Thread.sleep(5000);
                continue;
            }
            if (r.status == 404) {
                JSONObject e = parseObject(r.text());
                JSONArray codes = e.optJSONArray("errors");
                if (codes != null && hasRetryCode(codes)) {
                    Thread.sleep(20_000);
                    continue;
                }
                if (url.startsWith(CLIENT_API) && r.text().contains(hardwareId())) {
                    sessionAt = 0;
                    continue;
                }
            }
            return r;
        }
    }

    private static boolean hasRetryCode(JSONArray codes) {
        for (int i = 0; i < codes.length(); i++) {
            for (int c : RETRY_ERROR_CODES) if (codes.optInt(i) == c) return true;
        }
        return false;
    }

    /** {@link #request} that throws on an error status and parses the JSON answer (JSONObject, JSONArray or null). */
    public Object requestJson(String method, String url, JSONObject json) throws Exception {
        Http.Response r = request(method, url, json, null);
        if (!r.ok()) throw new RingException(method + " " + url, r.status, r.text());
        String text = r.text().trim();
        if (text.isEmpty()) return null;
        if (text.startsWith("{")) return new JSONObject(text);
        if (text.startsWith("[")) return new JSONArray(text);
        return text;
    }

    public JSONObject getJson(String url) throws Exception {
        Object o = requestJson("GET", url, null);
        return o instanceof JSONObject ? (JSONObject) o : new JSONObject();
    }

    /** key=value pairs joined with &, skipping nulls ("olderThanId" is sent as pagination_key, as ring-client-api). */
    static String query(Map<String, ?> options) {
        StringBuilder q = new StringBuilder();
        if (options != null) for (Map.Entry<String, ?> e : options.entrySet()) {
            if (e.getValue() == null) continue;
            String key = "olderThanId".equals(e.getKey()) ? "pagination_key" : e.getKey();
            q.append(q.length() == 0 ? "?" : "&").append(key).append('=').append(e.getValue());
        }
        return q.toString();
    }

    // ---- account, devices and locations ----

    public JSONObject profile() throws Exception {
        return getJson(CLIENT_API + "profile");
    }

    /** Everything on the account, sorted into kinds. */
    public Devices devices() throws Exception {
        JSONObject d = getJson(CLIENT_API + "ring_devices");
        Devices out = new Devices();
        out.raw = d;
        for (JSONObject o : list(d.optJSONArray("doorbots"))) out.cameras.add(new RingCamera(this, o, true));
        for (JSONObject o : list(d.optJSONArray("stickup_cams"))) {
            out.cameras.add(new RingCamera(this, o, o.optString("kind").startsWith("doorbell")));
        }
        for (JSONObject o : list(d.optJSONArray("authorized_doorbots"))) out.cameras.add(new RingCamera(this, o, true));
        for (JSONObject o : list(d.optJSONArray("chimes"))) out.chimes.add(new RingChime(this, o));
        out.baseStations.addAll(list(d.optJSONArray("base_stations")));
        out.beamBridges.addAll(list(d.optJSONArray("beams_bridges")));
        for (JSONObject o : list(d.optJSONArray("other"))) {
            String kind = o.optString("kind");
            if ("onvif_camera".equals(kind)) out.cameras.add(new RingCamera(this, o, false));
            else if ("intercom_handset_audio".equals(kind) || "intercom_handset_video".equals(kind)) {
                out.intercoms.add(new RingIntercom(this, o));
            } else if ("third_party_gdo".equals(kind)) out.thirdPartyGarageDoorOpeners.add(o);
            else out.unknown.add(o);
        }
        return out;
    }

    /** Cameras and doorbells (including shared ones and third-party ONVIF cameras). */
    public List<RingCamera> cameras() throws Exception {
        return devices().cameras;
    }

    /** The account's locations, each with its cameras, chimes and intercoms. */
    public List<RingLocation> locations() throws Exception {
        JSONObject r = getJson(DEVICE_API + "locations");
        JSONArray raw = r.optJSONArray("user_locations");
        if (raw == null) throw new IOException("this Ring account has no locations");
        Devices devices = devices();
        List<RingLocation> out = new ArrayList<>();
        for (JSONObject loc : list(raw)) {
            String id = loc.optString("location_id");
            boolean alarm = false, hubs = false;
            for (JSONObject b : devices.baseStations) if (id.equals(b.optString("location_id"))) alarm = hubs = true;
            for (JSONObject b : devices.beamBridges) if (id.equals(b.optString("location_id"))) hubs = true;
            RingLocation l = new RingLocation(this, loc, hubs, alarm);
            for (RingCamera c : devices.cameras) if (id.equals(c.data.optString("location_id"))) l.cameras.add(c);
            for (RingChime c : devices.chimes) if (id.equals(c.data.optString("location_id"))) l.chimes.add(c);
            for (RingIntercom c : devices.intercoms) if (id.equals(c.data.optString("location_id"))) l.intercoms.add(c);
            out.add(l);
        }
        return out;
    }

    /** Amazon Key lock associations. */
    public Object amazonKeyLocks() throws Exception {
        return requestJson("GET", "https://api.ring.com/integrations/amazonkey/v2/devices/lock_associations", null);
    }

    static List<JSONObject> list(JSONArray a) {
        List<JSONObject> out = new ArrayList<>();
        if (a != null) for (int i = 0; i < a.length(); i++) {
            JSONObject o = a.optJSONObject(i);
            if (o != null) out.add(o);
        }
        return out;
    }

    /** A fresh JPEG from the camera, or the one a push named when given its snapshot uuid. */
    public byte[] snapshot(long cameraId, String uuid) throws Exception {
        String clean = RingCamera.cleanSnapshotUuid(uuid);
        String url = clean != null ? CLIENT_API + "snapshots/uuid?uuid=" + clean
                : "https://app-snaps.ring.com/snapshots/next/" + cameraId + "?extras=force";
        Http.Response r = request("GET", url, null, "image/jpeg");
        if (!r.ok() || r.body.length == 0) throw new RingException("snapshot", r.status, "");
        return r.body;
    }

    /** The signalling WebSocket for a live view; connect with header User-Agent: android:com.ringapp. */
    public static final String LIVE_VIEW_SOCKET = "wss://api.prod.signalling.ring.devices.a2z.com:443/ws?api_version=4.0"
            + "&auth_type=ring_solutions&client_id=ring_site-";

    /** A one-use ticket for the live view WebSocket: LIVE_VIEW_SOCKET + uuid + "&token=" + ticket. */
    public String liveViewTicket() throws Exception {
        Object r = requestJson("POST", APP_API + "clap/ticket/request/signalsocket", null);
        return ((JSONObject) r).getString("ticket");
    }

    // ---- real-time events ----

    /**
     * Registers for push, tells Ring to send doorbell, motion and intercom events to it, and delivers them to the
     * listener. Blocks while connected (reconnecting as needed): run it on its own thread; {@link #stopEvents} ends it.
     *
     * <p>Ring keeps pushing to the first registration made under a hardware id, so the push credentials are saved in
     * the state and reused; a copy of the state on another device takes over that registration.
     */
    public void listen(Listener listener) throws Exception {
        this.listener = listener;
        JSONObject saved = state.optJSONObject("push");
        long startedAt = System.currentTimeMillis();
        push = new PushReceiver(RING_FIREBASE, saved, new PushReceiver.Listener() {
            @Override
            public void onMessage(JSONObject message) {
                // Pushes in the first seconds are usually ones delivered before a restart.
                if (System.currentTimeMillis() - startedAt < 2000) return;
                JSONObject data = message.optJSONObject("data");
                if (data == null) return;
                JSONObject n = new JSONObject();
                // Each field is a JSON string. keys(), not keySet(): Android's org.json has no keySet().
                for (Iterator<String> it = data.keys(); it.hasNext(); ) {
                    String key = it.next();
                    Object v = data.opt(key);
                    if (v instanceof String) {
                        String s = ((String) v).trim();
                        try {
                            v = s.startsWith("{") ? new JSONObject(s) : s.startsWith("[") ? new JSONArray(s) : s;
                        } catch (Exception keep) {
                            // Not JSON after all: keep the text.
                        }
                    }
                    put(n, key, v);
                }
                JSONObject d = n.optJSONObject("data");
                boolean v2 = n.has("android_config");
                boolean v1Alarm = d != null && d.optJSONObject("gcmData") != null;
                if (!v2 && !v1Alarm) {
                    listener.onStatus("push in an unknown format: " + message);
                    return;
                }
                Event event = new Event(n);
                if (event.ageMs() > 90_000) {
                    listener.onStatus("ignored a " + (event.ageMs() / 1000) + " s old event (delivered late)");
                    return;
                }
                // Ring sends the same press more than once: one event per ding id and category.
                if (!event.dingId.isEmpty()) {
                    String key = event.dingId + event.category;
                    long now = System.currentTimeMillis();
                    synchronized (recentDings) {
                        recentDings.values().removeIf(t -> now - t > 120_000);
                        if (recentDings.containsKey(key)) return;
                        recentDings.put(key, now);
                    }
                }
                listener.onEvent(event);
            }

            @Override
            public void onCredentials(JSONObject credentials) {
                put(state, "push", credentials);
                listener.onStateChanged();
            }

            @Override
            public void onState(String s) {
                listener.onStatus("push " + s);
            }
        });
        String token = push.token();
        registerPushToken(token);
        Devices devices = devices();
        for (RingCamera c : devices.cameras) {
            try {
                c.subscribeToDingEvents();
                c.subscribeToMotionEvents();
                listener.onStatus("subscribed to " + c.name + (c.doorbell ? " (doorbell)" : ""));
            } catch (Exception e) {
                listener.onStatus("could not subscribe to " + c.name + ": " + e.getMessage());
            }
        }
        for (RingIntercom i : devices.intercoms) {
            if (!i.data.optBoolean("subscribed", true)) continue;
            try {
                i.subscribeToDingEvents();
            } catch (Exception e) {
                listener.onStatus("could not subscribe to " + i.name + ": " + e.getMessage());
            }
        }
        push.run();
    }

    /** PATCH clients_api/device: where Ring sends this client's pushes. */
    public void registerPushToken(String token) throws Exception {
        JSONObject device = json(
                "metadata", json("api_version", API_VERSION, "device_model", deviceModel,
                        "pn_dict_version", "2.0.0", "pn_service", "fcm"),
                "os", "android",
                "push_notification_token", token);
        requestJson("PATCH", CLIENT_API + "device", json("device", device));
    }

    public void stopEvents() {
        PushReceiver p = push;
        if (p != null) p.stop();
    }
}
