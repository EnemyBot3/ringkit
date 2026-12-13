package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * Receives Firebase Cloud Messaging pushes without Google Play services: registers like a desktop Chrome browser
 * (GCM check-in, a web-push FCM registration) and keeps the MCS connection to mtalk.google.com open.
 * A Java port of the parts of @eneris/push-receiver (MIT) that Ring needs.
 */
public final class PushReceiver {
    /** The Firebase project a push sender uses (for Ring: Ring's Android app). */
    public static final class FirebaseApp {
        final String apiKey, projectId, appId;

        public FirebaseApp(String apiKey, String projectId, String appId) {
            this.apiKey = apiKey;
            this.projectId = projectId;
            this.appId = appId;
        }
    }

    public interface Listener {
        /** A decrypted push: the FCM message as JSON ({"data": {...}, "from": ...}). */
        void onMessage(JSONObject message);

        /** The credentials changed and should be saved (their JSON). */
        default void onCredentials(JSONObject credentials) {
        }

        default void onState(String state) {
        }
    }

    private static final String CHECKIN = "https://android.clients.google.com/checkin";
    private static final String REGISTER = "https://android.clients.google.com/c2dm/register3";
    private static final String INSTALLATIONS = "https://firebaseinstallations.googleapis.com/v1/";
    private static final String REGISTRATIONS = "https://fcmregistrations.googleapis.com/v1/";
    private static final String DEFAULT_VAPID =
            "BDOU99-h67HcA6JeFXHbSNMu7e2yNNu3RzoMj8TM4W88jITfq7ZmPvIM1Iv-4_l2LxQcYwhqby2xGpWwzjfAnG4";
    private static final String CHROME_VERSION = "94.0.4606.51";
    private static final int MCS_VERSION = 41;
    private static final int TAG_PING = 0, TAG_ACK = 1, TAG_LOGIN_REQUEST = 2, TAG_LOGIN_RESPONSE = 3, TAG_CLOSE = 4,
            TAG_DATA = 8;
    private static final long HEARTBEAT_MS = 5 * 60 * 1000;

    private final FirebaseApp app;
    private final Listener listener;
    private JSONObject credentials;
    private WebPush.Keys keys;
    private final List<String> persistentIds = new ArrayList<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private volatile SSLSocket socket;
    private int streamId, lastStreamIdReported = -1;

    /** @param credentials saved credentials from an earlier run, or null to register afresh. */
    public PushReceiver(FirebaseApp app, JSONObject credentials, Listener listener) {
        this.app = app;
        this.credentials = credentials;
        this.listener = listener;
    }

    /** The FCM token to hand to the push sender (registers first if needed). */
    public synchronized String token() throws Exception {
        registerIfNeeded();
        return credentials.getJSONObject("fcm").getString("token");
    }

    public JSONObject credentials() {
        return credentials;
    }

    // ---- registration ----

    private synchronized void registerIfNeeded() throws Exception {
        if (credentials != null && credentials.has("fcm") && credentials.has("gcm") && credentials.has("keys")
                && app.projectId.equals(credentials.optString("projectId"))) {
            if (keys == null) {
                JSONObject k = credentials.getJSONObject("keys");
                keys = WebPush.Keys.restore(k.getString("private"), k.getString("public"), k.getString("auth"));
            }
            checkIn(credentials.getJSONObject("gcm"));
            refreshInstallationIfNeeded();
            return;
        }
        listener.onState("registering");
        keys = WebPush.createKeys();
        JSONObject gcm = checkIn(null);
        gcm.put("token", registerGcm(gcm));
        JSONObject installation = installFirebase();
        String fcmToken = registerFcm(gcm.getString("token"), installation);
        JSONObject c = new JSONObject();
        c.put("projectId", app.projectId);
        c.put("keys", new JSONObject()
                .put("private", keys.privateKeyPkcs8())
                .put("public", Base64.getEncoder().encodeToString(keys.publicKey))
                .put("auth", Base64.getEncoder().encodeToString(keys.authSecret)));
        c.put("gcm", gcm);
        c.put("fcm", new JSONObject().put("token", fcmToken).put("installation", installation));
        credentials = c;
        listener.onCredentials(credentials);
    }

    /** Android check-in as a Chrome browser; returns androidId and securityToken (as unsigned decimal strings). */
    private JSONObject checkIn(JSONObject existing) throws Exception {
        Proto.Writer chromeBuild = new Proto.Writer()
                .varint(1, 2)                       // platform: MAC
                .string(2, "63.0.3234.0")
                .varint(3, 1);                      // channel: STABLE
        Proto.Writer checkin = new Proto.Writer()
                .varint(2, 0)                       // last_checkin_msec
                .string(6, "")
                .string(7, "")
                .string(8, "")
                .varint(9, 0)
                .varint(12, 3)                      // type: DEVICE_CHROME_BROWSER
                .message(13, chromeBuild);
        Proto.Writer req = new Proto.Writer();
        if (existing != null) req.varint(2, Long.parseUnsignedLong(existing.getString("androidId")));
        req.string(3, "").message(4, checkin).string(5, "").string(6, "").varint(7, 0).string(8, "")
                .string(12, "Europe/London");
        if (existing != null) req.fixed64(13, Long.parseUnsignedLong(existing.getString("securityToken")));
        req.varint(14, 3).varint(20, 0).string(21, "").varint(22, 0);

        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/x-protobuf");
        Http.Response r = Http.request("POST", CHECKIN, h, req.toByteArray());
        if (!r.ok()) throw new IOException("check-in failed: HTTP " + r.status);
        List<Proto.Field> f = Proto.parse(r.body);
        Proto.Field id = Proto.first(f, 7), token = Proto.first(f, 8);
        if (id == null || token == null) throw new IOException("check-in response without an id");
        return new JSONObject()
                .put("androidId", Long.toUnsignedString(id.number64))
                .put("securityToken", Long.toUnsignedString(token.number64));
    }

    private String registerGcm(JSONObject gcm) throws Exception {
        String appId = "wp:receiver.push.com#" + UUID.randomUUID();
        String body = "app=org.chromium.linux"
                + "&X-subtype=" + URLEncoder.encode(appId, "UTF-8")
                + "&device=" + gcm.getString("androidId")
                + "&sender=" + DEFAULT_VAPID;
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Authorization", "AidLogin " + gcm.getString("androidId") + ":" + gcm.getString("securityToken"));
        h.put("Content-Type", "application/x-www-form-urlencoded");
        for (int attempt = 0; attempt < 6; attempt++) {
            Http.Response r = Http.request("POST", REGISTER, h, body.getBytes(StandardCharsets.UTF_8));
            String text = r.text();
            if (r.ok() && text.startsWith("token=")) {
                gcm.put("appId", appId);
                return text.substring("token=".length()).trim();
            }
            Thread.sleep(1000);
        }
        throw new IOException("GCM register failed");
    }

    private static String heartbeatHeader() {
        return Base64.getEncoder().encodeToString("{\"heartbeats\":[],\"version\":2}".getBytes(StandardCharsets.UTF_8));
    }

    private JSONObject installFirebase() throws Exception {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("x-firebase-client", heartbeatHeader());
        h.put("x-goog-api-key", app.apiKey);
        JSONObject body = new JSONObject().put("appId", app.appId).put("authVersion", "FIS_v2")
                .put("fid", newFid()).put("sdkVersion", "w:0.6.6");
        Http.Response r = Http.request("POST", INSTALLATIONS + "projects/" + app.projectId + "/installations", h,
                body.toString().getBytes(StandardCharsets.UTF_8));
        if (!r.ok()) throw new IOException("Firebase installation failed: HTTP " + r.status + " " + r.text());
        JSONObject d = new JSONObject(r.text());
        JSONObject auth = d.getJSONObject("authToken");
        return new JSONObject()
                .put("fid", d.getString("fid"))
                .put("refreshToken", d.getString("refreshToken"))
                .put("token", auth.getString("token"))
                .put("createdAt", System.currentTimeMillis())
                .put("expiresIn", Long.parseLong(auth.getString("expiresIn").replace("s", "")) * 1000);
    }

    private void refreshInstallationIfNeeded() {
        try {
            JSONObject inst = credentials.getJSONObject("fcm").getJSONObject("installation");
            long expires = inst.getLong("createdAt") + inst.getLong("expiresIn") - 60 * 60 * 1000;
            if (System.currentTimeMillis() < expires) return;
            Map<String, String> h = new LinkedHashMap<>();
            h.put("Content-Type", "application/json");
            h.put("Authorization", "FIS_v2 " + inst.getString("refreshToken"));
            h.put("x-firebase-client", heartbeatHeader());
            h.put("x-goog-api-key", app.apiKey);
            JSONObject body = new JSONObject().put("installation",
                    new JSONObject().put("sdkVersion", "w:0.6.6").put("appId", app.appId));
            Http.Response r = Http.request("POST", INSTALLATIONS + "projects/" + app.projectId + "/installations/"
                    + URLEncoder.encode(inst.getString("fid"), "UTF-8") + "/authTokens:generate", h,
                    body.toString().getBytes(StandardCharsets.UTF_8));
            if (!r.ok()) return;
            JSONObject d = new JSONObject(r.text());
            inst.put("token", d.getString("token"));
            inst.put("createdAt", System.currentTimeMillis());
            inst.put("expiresIn", Long.parseLong(d.getString("expiresIn").replace("s", "")) * 1000);
            listener.onCredentials(credentials);
        } catch (Exception ignored) {
            // Keep the old token; FCM keeps delivering to an existing registration.
        }
    }

    private String registerFcm(String gcmToken, JSONObject installation) throws Exception {
        Map<String, String> h = new LinkedHashMap<>();
        h.put("Content-Type", "application/json");
        h.put("x-goog-api-key", app.apiKey);
        h.put("x-goog-firebase-installations-auth", installation.getString("token"));
        JSONObject web = new JSONObject()
                .put("auth", WebPush.base64Url(keys.authSecret))
                .put("endpoint", "https://fcm.googleapis.com/fcm/send/" + gcmToken)
                .put("p256dh", WebPush.base64Url(keys.publicKey));
        Http.Response r = Http.request("POST", REGISTRATIONS + "projects/" + app.projectId + "/registrations", h,
                new JSONObject().put("web", web).toString().getBytes(StandardCharsets.UTF_8));
        JSONObject d = new JSONObject(r.text());
        if (!r.ok() || !d.has("token")) throw new IOException("FCM registration failed: HTTP " + r.status + " " + r.text());
        return d.getString("token");
    }

    private static String newFid() {
        byte[] fid = new byte[17];
        new SecureRandom().nextBytes(fid);
        fid[0] = (byte) (0b01110000 + ((fid[0] & 0xFF) % 0b00010000));
        return WebPush.base64Url(fid).substring(0, 22);
    }

    // ---- the MCS connection ----

    /** Connects and delivers messages until {@link #stop()}; reconnects with back-off. Blocks: run on a thread. */
    public void run() {
        running.set(true);
        int retry = 0;
        while (running.get()) {
            try {
                registerIfNeeded();
                connectOnce();
                retry = 0;
            } catch (Exception e) {
                listener.onState("disconnected: " + e.getMessage());
            }
            if (!running.get()) break;
            try {
                Thread.sleep(Math.min(15, ++retry) * 1000L);
            } catch (InterruptedException e) {
                break;
            }
        }
    }

    public void stop() {
        running.set(false);
        SSLSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (IOException ignored) {
            }
        }
    }

    private void connectOnce() throws Exception {
        JSONObject gcm = credentials.getJSONObject("gcm");
        try (SSLSocket s = (SSLSocket) SSLSocketFactory.getDefault().createSocket("mtalk.google.com", 5228)) {
            socket = s;
            s.setKeepAlive(true);
            s.setSoTimeout((int) (HEARTBEAT_MS * 2));
            OutputStream out = s.getOutputStream();
            streamId = 0;
            lastStreamIdReported = -1;
            sendLogin(out, gcm);
            InputStream in = new BufferedInputStream(s.getInputStream());
            int version = in.read();
            if (version < 0) throw new IOException("closed before the version byte");
            listener.onState("connected");
            long lastPing = System.currentTimeMillis();
            s.setSoTimeout(30_000);
            while (running.get()) {
                int tag;
                try {
                    tag = in.read();
                } catch (java.net.SocketTimeoutException idle) {
                    if (System.currentTimeMillis() - lastPing > HEARTBEAT_MS) {
                        send(out, TAG_PING, heartbeat());
                        lastPing = System.currentTimeMillis();
                    }
                    continue;
                }
                if (tag < 0) throw new IOException("connection closed");
                long size = Proto.readVarint(in);
                byte[] body = new byte[(int) size];
                int got = 0;
                while (got < size) {
                    int n = in.read(body, got, (int) size - got);
                    if (n < 0) throw new IOException("connection closed mid-message");
                    got += n;
                }
                if (tag != TAG_PING && tag != TAG_ACK) listener.onState("mcs tag " + tag + " (" + size + " bytes)");
                handle(out, tag, body);
                if (tag == TAG_CLOSE) throw new IOException("server closed the connection");
                streamId++;
            }
        } finally {
            socket = null;
        }
    }

    private void sendLogin(OutputStream out, JSONObject gcm) throws IOException {
        String androidId = gcm.optString("androidId");
        Proto.Writer login = new Proto.Writer()
                .string(1, "chrome-" + CHROME_VERSION)
                .string(2, "mcs.android.com")
                .string(3, androidId)
                .string(4, androidId)
                .string(5, gcm.optString("securityToken"))
                .string(6, "android-" + Long.toHexString(Long.parseUnsignedLong(androidId)))
                .message(8, new Proto.Writer().string(1, "new_vc").string(2, "1"));
        for (String id : persistentIds) login.string(10, id);
        login.bool(12, false)
                .message(13, new Proto.Writer().string(1, "").bool(2, true).varint(3, HEARTBEAT_MS))
                .bool(14, true)
                .varint(16, 2)
                .varint(17, 1);
        byte[] body = login.toByteArray();
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(MCS_VERSION);
        packet.write(TAG_LOGIN_REQUEST);
        Proto.writeVarint(packet, body.length);
        packet.write(body, 0, body.length);
        out.write(packet.toByteArray());
        out.flush();
    }

    private byte[] heartbeat() {
        Proto.Writer w = new Proto.Writer();
        if (lastStreamIdReported != streamId) {
            lastStreamIdReported = streamId;
            w.varint(2, streamId);
        }
        return w.toByteArray();
    }

    private static void send(OutputStream out, int tag, byte[] body) throws IOException {
        ByteArrayOutputStream packet = new ByteArrayOutputStream();
        packet.write(tag);
        Proto.writeVarint(packet, body.length);
        packet.write(body, 0, body.length);
        synchronized (out) {
            out.write(packet.toByteArray());
            out.flush();
        }
    }

    private void handle(OutputStream out, int tag, byte[] body) throws IOException {
        switch (tag) {
            case TAG_LOGIN_RESPONSE:
                persistentIds.clear();
                listener.onState("ready");
                break;
            case TAG_PING:
                send(out, TAG_ACK, heartbeat());
                break;
            case TAG_DATA:
                onData(body);
                break;
            default:
                break;
        }
    }

    private void onData(byte[] body) {
        List<Proto.Field> f = Proto.parse(body);
        String persistentId = null, cryptoKey = null, encryption = null;
        byte[] raw = null;
        for (Proto.Field field : f) {
            if (field.number == 9) persistentId = field.string();
            else if (field.number == 21) raw = field.data;
            else if (field.number == 7) {
                List<Proto.Field> kv = Proto.parse(field.data);
                Proto.Field k = Proto.first(kv, 1), v = Proto.first(kv, 2);
                if (k == null || v == null) continue;
                if ("crypto-key".equals(k.string())) cryptoKey = v.string();
                if ("encryption".equals(k.string())) encryption = v.string();
            }
        }
        if (persistentId != null) {
            if (persistentIds.contains(persistentId)) return;
            persistentIds.add(persistentId);
        }
        if (raw == null || cryptoKey == null || encryption == null) {
            listener.onState("data message without an encrypted payload (raw " + (raw != null) + ", crypto-key "
                    + (cryptoKey != null) + ", encryption " + (encryption != null) + ")");
            return;
        }
        try {
            byte[] plain = WebPush.decrypt(raw, cryptoKey, encryption, keys);
            listener.onMessage(new JSONObject(new String(plain, StandardCharsets.UTF_8)));
        } catch (Exception e) {
            listener.onState("dropped a message that would not decrypt: " + e);
        }
    }

    /** For tests: the persistent ids seen on this connection. */
    JSONArray seenIds() {
        return new JSONArray(persistentIds);
    }
}
