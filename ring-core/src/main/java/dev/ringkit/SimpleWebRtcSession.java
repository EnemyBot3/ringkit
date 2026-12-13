package dev.ringkit;

import org.json.JSONObject;

import java.io.IOException;
import java.util.UUID;

/**
 * A live view negotiated with one offer and one answer over HTTPS: no signalling socket and no trickle ICE, which
 * suits browsers (gather all candidates before calling {@link #start}). Ported from simple-webrtc-session.ts.
 */
public final class SimpleWebRtcSession {
    public final String sessionId = UUID.randomUUID().toString();
    private final Ring ring;
    private final RingCamera camera;

    SimpleWebRtcSession(Ring ring, RingCamera camera) {
        this.ring = ring;
        this.camera = camera;
    }

    private static String url(String path) {
        return "https://api.ring.com/integrations/v1/liveview/" + path;
    }

    /** Sends the offer, returns Ring's answer SDP. */
    public String start(String offerSdp) throws Exception {
        if (camera.liveViewDisabled()) throw new IOException("Live view is disabled for " + camera.name + " by its Modes settings");
        Object r = ring.requestJson("POST", url("start"),
                Ring.json("session_id", sessionId, "device_id", camera.id, "sdp", offerSdp, "protocol", "webrtc"));
        return ((JSONObject) r).getString("sdp");
    }

    public Object end() throws Exception {
        return ring.requestJson("POST", url("end"), Ring.json("session_id", sessionId));
    }

    /** Lets your audio play on the camera's speaker. */
    public void activateCameraSpeaker() throws Exception {
        ring.requestJson("PATCH", url("options"), Ring.json("session_id", sessionId,
                "actions", new org.json.JSONArray().put("turn_off_stealth_mode")));
    }
}
