package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.IOException;
import java.util.Iterator;

/** A Ring Chime or Chime Pro. Ported from ring-chime.ts. */
public final class RingChime {
    /** Changing these makes the chime reboot. */
    private static final String[] REBOOT_SETTINGS = {"ding_audio_id", "ding_audio_user_id", "motion_audio_id", "motion_audio_user_id"};

    public final long id;
    public final String name, kind;
    public final JSONObject data;
    private final Ring ring;

    RingChime(Ring ring, JSONObject data) {
        this.ring = ring;
        this.data = data;
        this.id = data.optLong("id");
        this.name = data.optString("description", "Chime " + id);
        this.kind = data.optString("kind");
    }

    public int volume() {
        JSONObject s = data.optJSONObject("settings");
        return s == null ? 0 : s.optInt("volume");
    }

    private String chimeUrl(String path) {
        return Ring.CLIENT_API + "chimes/" + id + "/" + path;
    }

    /** All ringtones: {audios: [{id, description, kind, available, ...}]}. */
    public JSONObject ringtones() throws Exception {
        return ring.getJson(Ring.CLIENT_API + "ringtones");
    }

    /** An available ringtone by its name; kind is "ding" or "motion". */
    public JSONObject ringtoneByDescription(String description, String kind) throws Exception {
        JSONArray audios = ringtones().optJSONArray("audios");
        for (JSONObject a : Ring.list(audios)) {
            if (a.optBoolean("available") && description.equals(a.optString("description")) && kind.equals(a.optString("kind"))) {
                return a;
            }
        }
        throw new IOException("ringtone not found: " + description);
    }

    /** Plays the "ding" or "motion" sound. */
    public void playSound(String kind) throws Exception {
        ring.requestJson("POST", chimeUrl("play_sound"), Ring.json("kind", kind));
    }

    /** Do not disturb for some minutes (up to 1440). */
    public void snooze(int minutes) throws Exception {
        ring.requestJson("POST", chimeUrl("do_not_disturb"), Ring.json("time", minutes));
    }

    public void clearSnooze() throws Exception {
        ring.requestJson("POST", chimeUrl("do_not_disturb"), null);
    }

    /**
     * PUT chimes/{id} with {chime: update} (description, settings: volume, ding_audio_id ...). Returns true when the
     * change makes the chime reboot.
     */
    public boolean updateChime(JSONObject update) throws Exception {
        ring.requestJson("PUT", chimeUrl(""), Ring.json("chime", update));
        JSONObject settings = update.optJSONObject("settings");
        if (settings != null) for (Iterator<String> it = settings.keys(); it.hasNext(); ) {
            String k = it.next();
            for (String r : REBOOT_SETTINGS) if (r.equals(k)) return true;
        }
        return false;
    }

    /** Volume 0-11. */
    public boolean setVolume(int volume) throws Exception {
        if (volume < 0 || volume > 11) throw new IllegalArgumentException("volume must be 0-11, got " + volume);
        return updateChime(Ring.json("settings", Ring.json("volume", volume)));
    }

    public JSONObject health() throws Exception {
        JSONObject r = ring.getJson(Ring.CLIENT_API + "chimes/" + id + "/health");
        JSONObject h = r.optJSONObject("device_health");
        return h == null ? r : h;
    }

    /** Chime Pro night light follows the light sensor (true) or stays off. */
    public void setNightlightEnabled(boolean enabled) throws Exception {
        ring.requestJson("PATCH", Ring.DEVICE_API + "devices/" + id + "/settings",
                Ring.json("night_light_settings", Ring.json("light_sensor_enabled", enabled)));
    }

    @Override
    public String toString() {
        return name + " (" + kind + ", " + id + ")";
    }
}
