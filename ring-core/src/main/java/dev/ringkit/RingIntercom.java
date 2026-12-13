package dev.ringkit;

import org.json.JSONObject;

/** A Ring Intercom handset. Dings and unlocks arrive as {@link Ring.Event}s. Ported from ring-intercom.ts. */
public final class RingIntercom {
    public final long id;
    public final String name, kind;
    public final JSONObject data;
    private final Ring ring;

    RingIntercom(Ring ring, JSONObject data) {
        this.ring = ring;
        this.data = data;
        this.id = data.optLong("id");
        this.name = data.optString("description", "Intercom " + id);
        this.kind = data.optString("kind");
    }

    public boolean isOffline() {
        JSONObject a = data.optJSONObject("alerts");
        return a != null && "offline".equals(a.optString("connection"));
    }

    public Double batteryLevel() {
        return RingCamera.batteryLevel(data);
    }

    /** Buzzes the door open. */
    public Object unlock() throws Exception {
        JSONObject request = Ring.json("jsonrpc", "2.0", "method", "unlock_door",
                "params", Ring.json("door_id", 0, "user_id", 0));
        return ring.requestJson("PUT", Ring.COMMANDS_API + "devices/" + id + "/device_rpc",
                Ring.json("command_name", "device_rpc", "request", request));
    }

    public void subscribeToDingEvents() throws Exception {
        ring.requestJson("POST", Ring.CLIENT_API + "doorbots/" + id + "/subscribe", null);
    }

    public void unsubscribeFromDingEvents() throws Exception {
        ring.requestJson("POST", Ring.CLIENT_API + "doorbots/" + id + "/unsubscribe", null);
    }

    @Override
    public String toString() {
        return name + " (" + kind + ", " + id + ")";
    }
}
