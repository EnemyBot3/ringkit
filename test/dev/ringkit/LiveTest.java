package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.Map;

/** Read-only checks against the real account (plus one write of an unchanged value). Prints shapes, not contents. */
public class LiveTest {
    interface Check {
        Object run() throws Exception;
    }

    static int pass, fail;

    static Object check(String name, Check c) {
        try {
            Object r = c.run();
            pass++;
            System.out.println("PASS " + name + "  " + shape(r));
            return r;
        } catch (Exception e) {
            fail++;
            System.out.println("FAIL " + name + "  " + e);
            return null;
        }
    }

    static String shape(Object r) {
        if (r instanceof JSONObject) {
            JSONObject o = (JSONObject) r;
            StringBuilder k = new StringBuilder("{");
            int n = 0;
            for (java.util.Iterator<String> it = o.keys(); it.hasNext() && n < 8; n++) k.append(it.next()).append(it.hasNext() && n < 7 ? "," : "");
            return k + (o.length() > 8 ? ",...}" : "}");
        }
        if (r instanceof JSONArray) return "[" + ((JSONArray) r).length() + " items]";
        if (r instanceof byte[]) return ((byte[]) r).length + " bytes";
        if (r instanceof java.util.List) return ((java.util.List<?>) r).size() + " items";
        if (r instanceof String) return ((String) r).isEmpty() ? "\"\"" : "string(" + ((String) r).length() + ")";
        return String.valueOf(r);
    }

    public static void main(String[] a) throws Exception {
        Path statePath = Paths.get(System.getProperty("user.home"), ".ringkit", "state.json");
        JSONObject state = new JSONObject(new String(Files.readAllBytes(statePath), "UTF-8"));
        Ring ring = new Ring(state, "ringkit");
        Runnable save = () -> {
            try {
                Files.write(statePath, state.toString(2).getBytes("UTF-8"));
            } catch (Exception ignored) {
            }
        };

        check("profile", ring::profile);
        Ring.Devices d = (Ring.Devices) check("devices", ring::devices);
        save.run();
        check("locations", ring::locations);
        RingLocation loc = ring.locations().get(0);
        RingCamera cam = d.cameras.get(0);
        System.out.println("     camera: kind " + cam.kind + ", doorbell " + cam.doorbell + ", light " + cam.hasLight()
                + ", siren " + cam.hasSiren() + ", battery " + cam.batteryLevel() + ", offline " + cam.isOffline()
                + ", in-home chime " + cam.hasInHomeDoorbell() + ", snapshot while recording " + cam.canTakeSnapshotWhileRecording());
        check("camera.health", cam::health);
        JSONObject ds = (JSONObject) check("camera.deviceSettings", cam::deviceSettings);
        Map<String, Object> opts = new LinkedHashMap<>();
        opts.put("limit", 5);
        JSONObject ev = (JSONObject) check("camera.events(limit 5)", () -> cam.events(opts));
        long[] today = RingCamera.today();
        long weekAgo = today[0] - 7L * 24 * 3600 * 1000;
        check("camera.videoSearch(7 days)", () -> cam.videoSearch(weekAgo, today[1], "desc"));
        check("camera.periodicalFootage(today)", () -> cam.periodicalFootage(today[0], today[1]));
        if (ev != null && ev.optJSONArray("events") != null && ev.getJSONArray("events").length() > 0) {
            JSONObject first = ev.getJSONArray("events").getJSONObject(0);
            String dingId = first.optString("ding_id_str", first.optString("ding_id"));
            System.out.println("     latest event: kind " + first.optString("kind") + ", has recording " + first.optJSONObject("recording"));
            check("camera.recordingUrl", () -> cam.recordingUrl(dingId, false));
            String snap = first.optString("snapshot_uuid", null);
            if (snap != null && RingCamera.usableSnapshotUuid(snap) != null) check("camera.snapshotByUuid", () -> cam.snapshotByUuid(snap));
            Map<String, Object> older = new LinkedHashMap<>();
            older.put("limit", 2);
            older.put("olderThanId", ev.optJSONObject("meta") == null ? null : ev.getJSONObject("meta").optString("pagination_key", null));
            check("camera.events(next page)", () -> cam.events(older));
        }
        check("camera.snapshot", cam::snapshot);
        check("camera.nextSnapshot(after last, wait 3 s)", () -> cam.nextSnapshot(null, 3000L, false, null));
        check("location.locationMode", loc::locationMode);
        check("location.supportsLocationModeSwitching", loc::supportsLocationModeSwitching);
        check("location.locationModeSettings", loc::locationModeSettings);
        check("location.locationModeSharing", loc::locationModeSharing);
        check("location.cameraEvents(limit 3)", () -> {
            Map<String, Object> o = new LinkedHashMap<>();
            o.put("limit", 3);
            return loc.cameraEvents(o);
        });
        check("location.history (alarm; none here)", () -> loc.history(null));
        check("location.hub devices (none here)", loc::devices);
        check("subscribe to dings and motion again", () -> {
            cam.subscribeToDingEvents();
            cam.subscribeToMotionEvents();
            return "ok";
        });
        // One write: set a device setting to the value it already has.
        if (ds != null && ds.optJSONObject("motion_settings") != null && ds.getJSONObject("motion_settings").has("motion_detection_enabled")) {
            boolean v = ds.getJSONObject("motion_settings").getBoolean("motion_detection_enabled");
            check("camera.setDeviceSettings(unchanged motion_detection_enabled=" + v + ")",
                    () -> cam.setDeviceSettings(Ring.json("motion_settings", Ring.json("motion_detection_enabled", v))));
        } else {
            System.out.println("     (no motion_settings.motion_detection_enabled to rewrite; device settings keys: " + shape(ds) + ")");
        }
        check("live view ticket", ring::liveViewTicket);
        save.run();
        System.out.println(pass + " passed, " + fail + " failed");
    }
}
