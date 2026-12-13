package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The same calls as node-calls.mjs, against a recording fake transport, printing each request as JSON lines
 * ({name, method, url, body}) so the two can be compared. No network.
 */
public class ParityTest {
    static String current = "setup";
    static final JSONArray out = new JSONArray();

    interface Call {
        void run() throws Exception;
    }

    static void call(String name, Call c) {
        current = name;
        try {
            c.run();
        } catch (Exception e) {
            out.put(new JSONObject().put("name", name).put("error", String.valueOf(e.getMessage())));
        }
    }

    static Object canned(String url) {
        if (url.contains("ring_devices")) return new JSONObject("{\"doorbots\":[],\"chimes\":[],\"authorized_doorbots\":[],\"stickup_cams\":[],\"base_stations\":[],\"beams_bridges\":[],\"other\":[]}");
        if (url.contains("devices/v1/locations")) return new JSONObject("{\"user_locations\":[{\"location_id\":\"loc1\",\"name\":\"Home\"}]}");
        if (url.contains("/health")) return new JSONObject("{\"device_health\":{}}");
        if (url.contains("disable_redirect")) return new JSONObject("{\"url\":\"u\"}");
        if (url.contains("liveview/start")) return new JSONObject("{\"sdp\":\"answer\"}");
        if (url.contains("clap/tickets")) return new JSONObject("{\"assets\":[],\"host\":\"h\",\"ticket\":\"t\"}");
        if (url.contains("ringtones")) return new JSONObject("{\"audios\":[]}");
        if (url.contains("mode/location")) return new JSONObject("{\"mode\":\"home\"}");
        return new JSONObject();
    }

    public static void main(String[] a) throws Exception {
        Ring ring = new Ring(new JSONObject().put("refreshToken", "x"), "ring-client-api");
        ring.setTransport((method, url, headers, body) -> {
            Map<String, String> h = new LinkedHashMap<>();
            if (url.startsWith("https://oauth.ring.com")) {
                return new Http.Response(200, "{\"access_token\":\"a\",\"refresh_token\":\"r\",\"expires_in\":3600}".getBytes(StandardCharsets.UTF_8), h);
            }
            if (url.endsWith("clients_api/session")) return new Http.Response(200, "{}".getBytes(StandardCharsets.UTF_8), h);
            Object b = body == null ? null : new JSONObject(new String(body, StandardCharsets.UTF_8));
            out.put(new JSONObject().put("name", current).put("method", method).put("url", url).put("body", b == null ? JSONObject.NULL : b));
            if ("image/jpeg".equals(headers.get("Accept"))) {
                h.put("x-time-millis", "1");
                return new Http.Response(200, new byte[]{'x'}, h);
            }
            return new Http.Response(200, canned(url).toString().getBytes(StandardCharsets.UTF_8), h);
        });

        RingCamera cam = new RingCamera(ring, new JSONObject("{\"id\":111,\"kind\":\"doorbell_v3\",\"description\":\"Cam\",\"location_id\":\"loc1\",\"led_status\":\"off\",\"siren_status\":{\"seconds_remaining\":0},\"settings\":{\"chime_settings\":{\"enable\":true,\"type\":1},\"sheila_settings\":{},\"motion_detection_enabled\":true},\"alerts\":{\"connection\":\"online\"},\"health\":{}}"), true);
        // ring-client-api subscribes each camera to dings and motion on creation; ringkit does it in listen().
        call("setup", () -> {
            cam.subscribeToDingEvents();
            cam.subscribeToMotionEvents();
        });
        call("cam.setLight", () -> cam.setLight(true));
        call("cam.setSiren", () -> cam.setSiren(false));
        call("cam.setSettings", () -> cam.setSettings(new JSONObject().put("motion_detection_enabled", false)));
        call("cam.setDeviceSettings", () -> cam.setDeviceSettings(new JSONObject("{\"motion_settings\":{\"x\":1}}")));
        call("cam.getDeviceSettings", cam::deviceSettings);
        call("cam.setInHomeDoorbell", () -> cam.setInHomeDoorbell(false));
        call("cam.getHealth", cam::health);
        call("cam.getEvents", () -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("limit", 10);
            o.put("kind", "ding");
            o.put("olderThanId", "abc");
            cam.events(o);
        });
        call("cam.videoSearch", () -> cam.videoSearch(1000, 2000, "desc"));
        call("cam.getPeriodicalFootage", () -> cam.periodicalFootage(1000, 2000));
        call("cam.getRecordingUrl", () -> cam.recordingUrl("999", false));
        call("cam.getRecordingUrlTranscoded", () -> cam.recordingUrl("999", true));
        call("cam.getNextSnapshot", () -> cam.nextSnapshot(5L, 6L, true, "abc:1"));
        call("cam.getSnapshotByUuid", () -> cam.snapshotByUuid("abc:2"));
        call("cam.subscribeToDingEvents", cam::subscribeToDingEvents);
        call("cam.unsubscribeFromDingEvents", cam::unsubscribeFromDingEvents);
        call("cam.subscribeToMotionEvents", cam::subscribeToMotionEvents);
        call("cam.unsubscribeFromMotionEvents", cam::unsubscribeFromMotionEvents);
        SimpleWebRtcSession simple = cam.simpleWebRtcSession();
        call("simple.start", () -> simple.start("offer"));
        call("simple.activateCameraSpeaker", simple::activateCameraSpeaker);
        call("simple.end", simple::end);

        RingChime chime = new RingChime(ring, new JSONObject("{\"id\":222,\"kind\":\"chime_pro\",\"description\":\"Chime\",\"location_id\":\"loc1\",\"settings\":{\"volume\":5}}"));
        call("chime.getRingtones", chime::ringtones);
        call("chime.playSound", () -> chime.playSound("ding"));
        call("chime.snooze", () -> chime.snooze(30));
        call("chime.clearSnooze", chime::clearSnooze);
        call("chime.updateChime", () -> chime.updateChime(new JSONObject("{\"settings\":{\"volume\":3,\"ding_audio_id\":\"a\"}}")));
        call("chime.setVolume", () -> chime.setVolume(4));
        call("chime.getHealth", chime::health);
        call("chime.setNightlightEnabled", () -> chime.setNightlightEnabled(true));

        RingIntercom ic = new RingIntercom(ring, new JSONObject("{\"id\":333,\"kind\":\"intercom_handset_audio\",\"description\":\"Ic\",\"location_id\":\"loc1\",\"subscribed\":true,\"alerts\":{}}"));
        call("intercom.unlock", ic::unlock);
        call("intercom.subscribeToDingEvents", ic::subscribeToDingEvents);
        call("intercom.unsubscribeFromDingEvents", ic::unsubscribeFromDingEvents);

        RingLocation loc = new RingLocation(ring, new JSONObject("{\"location_id\":\"loc1\",\"name\":\"Home\"}"), true, true);
        call("loc.getHistory", () -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("limit", 5);
            loc.history(o);
        });
        call("loc.getCameraEvents", () -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("limit", 3);
            loc.cameraEvents(o);
        });
        call("loc.getAccountMonitoringStatus", loc::accountMonitoringStatus);
        call("loc.getLocationMode", loc::locationMode);
        call("loc.setLocationMode", () -> loc.setLocationMode("away"));
        call("loc.disableLocationModes", loc::disableLocationModes);
        call("loc.enableLocationModes", () -> {
            loc.enableLocationModes();
            loc.locationMode(); // ring-client-api re-reads the mode after enabling
        });
        call("loc.getLocationModeSettings", loc::locationModeSettings);
        call("loc.setLocationModeSettings", () -> loc.setLocationModeSettings(new JSONObject().put("a", 1)));
        call("loc.getLocationModeSharing", loc::locationModeSharing);
        call("loc.setLocationModeSharing", () -> loc.setLocationModeSharing(true));
        call("loc.setLightGroup", () -> loc.setLightGroup("g1", true, 30));
        call("loc.createConnection", loc::connect);
        List<JSONObject> assets = new ArrayList<>();
        assets.add(new JSONObject().put("kind", "base_station_v1").put("uuid", "asset1"));
        loc.setAssetsForTest(assets);
        loc.hubSink = text -> out.put(new JSONObject().put("name", current).put("method", "WS").put("url", "hub")
                .put("body", new JSONObject(text)));
        call("loc.triggerBurglarAlarm", loc::triggerBurglarAlarm);
        call("loc.triggerFireAlarm", loc::triggerFireAlarm);
        RingDevice dev = new RingDevice(loc, new JSONObject("{\"zid\":\"z1\",\"deviceType\":\"security-keypad\",\"volume\":0.5,\"categoryId\":1}"), "asset1");
        call("device.setVolume", () -> dev.setVolume(0.3));
        call("device.sendCommand", () -> dev.sendCommand("security-panel.sound-siren", null));
        call("device.setInfo", () -> dev.setInfo(new JSONObject("{\"device\":{\"v1\":{\"on\":true,\"level\":0.5}}}")));

        call("api.getProfile", ring::profile);
        call("api.fetchRingDevices", ring::devices);
        call("api.fetchRawLocations", () -> ring.getJson(Ring.DEVICE_API + "locations"));
        call("api.fetchAmazonKeyLocks", ring::amazonKeyLocks);
        System.out.println(out.toString());
    }
}
