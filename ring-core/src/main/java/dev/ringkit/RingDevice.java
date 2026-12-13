package dev.ringkit;

import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A device on an Alarm base station or Smart Lighting bridge: sensors, keypads, the security panel, lights,
 * switches, smoke/CO listeners and more ({@link #deviceType} is e.g. "sensor.contact", "security-panel",
 * "switch.multilevel.beams"). {@link #data} updates live while the location's hub connection is open. Ported from
 * ring-device.ts, without hardware to test on.
 */
public final class RingDevice {
    public final String zid, deviceType, assetId;
    public final int categoryId;
    /** Flattened general.v2 + device.v1 data: name, faulted, mode, batteryLevel, on, level, volume ... */
    public final JSONObject data;
    public final RingLocation location;

    RingDevice(RingLocation location, JSONObject data, String assetId) {
        this.location = location;
        this.data = data;
        this.assetId = assetId;
        this.zid = data.optString("zid");
        this.deviceType = data.optString("deviceType");
        this.categoryId = data.optInt("categoryId");
    }

    public String name() {
        return data.optString("name");
    }

    /** Base stations and keypads with a volume value. */
    public boolean supportsVolume() {
        return ("hub.redsky".equals(deviceType) || "security-keypad".equals(deviceType)) && data.has("volume");
    }

    /** Volume 0-1 on a base station or keypad. */
    public void setVolume(double volume) throws Exception {
        if (Double.isNaN(volume) || volume < 0 || volume > 1) throw new IllegalArgumentException("volume must be 0-1");
        if (!supportsVolume()) throw new IllegalStateException("volume can only be set on base stations and keypads");
        setInfo(Ring.json("device", Ring.json("v1", Ring.json("volume", volume))));
    }

    /** Lights and switches: {device: {v1: {on: true, level: 0.5}}} and the like. */
    public void setInfo(JSONObject body) throws Exception {
        JSONObject item = Ring.json("zid", zid);
        RingLocation.mergeInto(item, body);
        location.send("DeviceInfoSet", "DeviceInfoSetType", assetId, new JSONArray().put(item));
    }

    /** e.g. "security-panel.switch-mode" with {mode}, "security-panel.sound-siren", "lock.lock". */
    public void sendCommand(String commandType, JSONObject data) throws Exception {
        JSONObject command = Ring.json("commandType", commandType, "data", data == null ? new JSONObject() : data);
        setInfo(Ring.json("command", Ring.json("v1", new JSONArray().put(command))));
    }

    @Override
    public String toString() {
        return data.toString();
    }
}
