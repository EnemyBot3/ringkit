package dev.ringkit;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * A live view: Ring's signalling WebSocket (ported from webrtc-connection.ts) driving a WebRTC peer connection that
 * you provide, so any WebRTC stack works (Google's on Android, a Java one on the desktop).
 *
 * <p>Your peer connection should offer one audio transceiver (send/receive, opus and PCMU) and one receive-only
 * video transceiver; Ring only accepts H.264 or H.265 video. Ring's ICE servers are in {@link #ICE_SERVERS}.
 */
public final class LiveCall {
    public static final String[] ICE_SERVERS = {
            "stun:stun.kinesisvideo.us-east-1.amazonaws.com:443",
            "stun:stun.kinesisvideo.us-east-2.amazonaws.com:443",
            "stun:stun.kinesisvideo.us-west-2.amazonaws.com:443",
            "stun:stun.l.google.com:19302",
            "stun:stun1.l.google.com:19302",
            "stun:stun2.l.google.com:19302",
            "stun:stun3.l.google.com:19302",
            "stun:stun4.l.google.com:19302",
    };

    /** The WebRTC side, implemented with your WebRTC library. Callbacks may come on any thread. */
    public interface PeerConnection {
        /** Create the offer, set it as the local description, and return its SDP. */
        String createOffer() throws Exception;

        /** Set Ring's answer as the remote description. */
        void acceptAnswer(String sdp) throws Exception;

        void addIceCandidate(String candidate, int sdpMLineIndex) throws Exception;

        /** Your connection calls this for each local ICE candidate (set by LiveCall before createOffer). */
        void setIceCandidateSink(IceSink sink);

        void close();
    }

    public interface IceSink {
        void onIceCandidate(String candidate, int sdpMLineIndex);
    }

    public interface Listener {
        default void onCameraConnected() {
        }

        default void onAnswered() {
        }

        /** The call ended (closed by Ring, by {@link #stop()}, or failed; reason says which). Called once. */
        default void onEnded(String reason) {
        }

        default void onMessage(JSONObject message) {
        }
    }

    private final String ticket;
    private final long doorbotId;
    private final PeerConnection pc;
    private final Listener listener;
    private final String dialogId = UUID.randomUUID().toString();
    private final ScheduledExecutorService pings = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "live-call-ping");
        t.setDaemon(true);
        return t;
    });
    private final List<Object[]> pendingIce = new ArrayList<>();
    private final List<Runnable> afterSession = new ArrayList<>();
    private volatile WebSocket ws;
    private volatile String sessionId;
    private volatile boolean offerSent, ended, cameraConnected, speakerRequested;

    LiveCall(String ticket, long doorbotId, PeerConnection pc, Listener listener) {
        this.ticket = ticket;
        this.doorbotId = doorbotId;
        this.pc = pc;
        this.listener = listener == null ? new Listener() {
        } : listener;
    }

    void start() throws Exception {
        pc.setIceCandidateSink((candidate, line) -> {
            synchronized (pendingIce) {
                if (!offerSent) {
                    pendingIce.add(new Object[]{candidate, line});
                    return;
                }
            }
            sendIce(candidate, line);
        });
        Map<String, String> headers = new LinkedHashMap<>();
        // Ring closes the socket at once without a User-Agent (its content does not matter).
        headers.put("User-Agent", Ring.USER_AGENT);
        ws = WebSocket.connect(Ring.LIVE_VIEW_SOCKET + UUID.randomUUID() + "&token=" + ticket, headers, new WebSocket.Listener() {
            @Override
            public void onMessage(WebSocket socket, String text) {
                try {
                    handle(new JSONObject(text));
                } catch (Exception e) {
                    end("bad signalling message: " + e);
                }
            }

            @Override
            public void onClosed(WebSocket socket, int code, String reason, Exception error) {
                end(error != null ? "signalling failed: " + error.getMessage() : "signalling closed");
            }
        });
        // Ring Edge sessions need a ping every 5 seconds.
        pings.scheduleWithFixedDelay(() -> {
            if (sessionId != null) sessionMessage("ping", new JSONObject());
        }, 5, 5, TimeUnit.SECONDS);
        String sdp = pc.createOffer();
        send(Ring.json("method", "live_view", "dialog_id", dialogId, "body", Ring.json(
                "doorbot_id", doorbotId,
                "stream_options", Ring.json("audio_enabled", true, "video_enabled", true),
                "sdp", sdp)));
        List<Object[]> queued;
        synchronized (pendingIce) {
            offerSent = true;
            queued = new ArrayList<>(pendingIce);
            pendingIce.clear();
        }
        for (Object[] c : queued) sendIce((String) c[0], (Integer) c[1]);
    }

    private void sendIce(String candidate, int line) {
        send(Ring.json("method", "ice", "dialog_id", dialogId,
                "body", Ring.json("doorbot_id", doorbotId, "ice", candidate, "mlineindex", line)));
    }

    private void handle(JSONObject m) throws Exception {
        listener.onMessage(m);
        String method = m.optString("method");
        JSONObject body = m.optJSONObject("body");
        if (body == null || body.optLong("doorbot_id") != doorbotId) return;
        String sid = body.has("session_id") ? body.optString("session_id") : null;
        if (("session_created".equals(method) || "session_started".equals(method)) && sessionId == null && sid != null) {
            List<Runnable> run;
            synchronized (afterSession) {
                sessionId = sid;
                run = new ArrayList<>(afterSession);
                afterSession.clear();
            }
            for (Runnable r : run) r.run();
        }
        if (sid != null && sessionId != null && !sid.equals(sessionId)) return;
        switch (method) {
            case "sdp":
                pc.acceptAnswer(body.getString("sdp"));
                listener.onAnswered();
                // activate_session keeps the stream alive beyond 70 seconds.
                sessionMessage("activate_session", new JSONObject());
                sessionMessage("stream_options", Ring.json("audio_enabled", true, "video_enabled", true));
                break;
            case "ice":
                pc.addIceCandidate(body.getString("ice"), body.optInt("mlineindex"));
                break;
            case "ping":
                sessionMessage("pong", new JSONObject());
                break;
            case "notification":
                if ("camera_connected".equals(body.optString("text"))) {
                    cameraConnected = true;
                    listener.onCameraConnected();
                    if (speakerRequested) sessionMessage("camera_options", Ring.json("stealth_mode", false));
                }
                break;
            case "close":
                JSONObject reason = body.optJSONObject("reason");
                end("closed by Ring" + (reason == null ? "" : ": " + reason));
                break;
            default:
                break;
        }
    }

    /** Sends a message carrying the session id, now or as soon as Ring has given one. */
    private void sessionMessage(String method, JSONObject body) {
        Runnable send = () -> {
            Ring.put(body, "doorbot_id", doorbotId);
            Ring.put(body, "session_id", sessionId);
            send(Ring.json("method", method, "dialog_id", dialogId, "body", body));
        };
        synchronized (afterSession) {
            if (sessionId == null) {
                afterSession.add(send);
                return;
            }
        }
        send.run();
    }

    /** Lets audio you send through the peer connection play on the camera's speaker (two-way talk). */
    public void activateCameraSpeaker() {
        speakerRequested = true;
        if (cameraConnected) sessionMessage("camera_options", Ring.json("stealth_mode", false));
    }

    public String sessionId() {
        return sessionId;
    }

    private void send(JSONObject m) {
        WebSocket s = ws;
        if (s != null && !ended) s.send(m.toString());
    }

    public void stop() {
        end("stopped");
    }

    private void end(String reason) {
        synchronized (this) {
            if (ended) return;
            send(Ring.json("method", "close", "reason", Ring.json("code", 0, "text", "")));
            ended = true;
        }
        pings.shutdownNow();
        WebSocket s = ws;
        if (s != null) s.close(1000, "");
        try {
            pc.close();
        } catch (Exception ignored) {
        }
        listener.onEnded(reason);
    }
}
