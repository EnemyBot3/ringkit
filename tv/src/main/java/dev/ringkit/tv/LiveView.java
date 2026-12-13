package dev.ringkit.tv;

import android.content.Context;
import android.util.Log;

import org.webrtc.DataChannel;
import org.webrtc.DefaultVideoEncoderFactory;
import org.webrtc.EglBase;
import org.webrtc.IceCandidate;
import org.webrtc.MediaConstraints;
import org.webrtc.MediaStream;
import org.webrtc.MediaStreamTrack;
import org.webrtc.PeerConnection;
import org.webrtc.PeerConnectionFactory;
import org.webrtc.RtpReceiver;
import org.webrtc.RtpTransceiver;
import org.webrtc.SdpObserver;
import org.webrtc.SessionDescription;
import org.webrtc.VideoSink;
import org.webrtc.VideoTrack;
import org.webrtc.audio.JavaAudioDeviceModule;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import dev.ringkit.LiveCall;
import dev.ringkit.Ring;
import dev.ringkit.RingCamera;

/**
 * A Ring live view on Android: the library's {@link LiveCall} signalling with Google's WebRTC as the peer connection.
 * Video goes to the given sink; the door's audio is received but muted.
 */
final class LiveView implements LiveCall.PeerConnection {
    private static PeerConnectionFactory factory;
    private static EglBase egl;

    static synchronized EglBase egl() {
        if (egl == null) egl = EglBase.create();
        return egl;
    }

    private static synchronized PeerConnectionFactory factory(Context context) {
        if (factory == null) {
            PeerConnectionFactory.initialize(PeerConnectionFactory.InitializationOptions.builder(context.getApplicationContext())
                    .createInitializationOptions());
            EglBase.Context ctx = egl().getEglBaseContext();
            factory = PeerConnectionFactory.builder()
                    .setAudioDeviceModule(JavaAudioDeviceModule.builder(context.getApplicationContext()).createAudioDeviceModule())
                    // Android's own software H.264 decoder (c2.android.avc / OMX.google.h264): the TV's hardware
                    // decoder is usually taken by whatever is playing, and MediaTek's refuses a second stream.
                    .setVideoDecoderFactory(SoftH264Decoder.factory())
                    .setVideoEncoderFactory(new DefaultVideoEncoderFactory(ctx, false, false))
                    .createPeerConnectionFactory();
        }
        return factory;
    }

    private final Context context;
    private final Ring ring;
    private final long doorbotId;
    private final VideoSink sink;
    private volatile PeerConnection pc;
    private volatile LiveCall call;
    private volatile LiveCall.IceSink iceSink;
    private volatile boolean stopped;

    LiveView(Context context, Ring ring, long doorbotId, VideoSink sink) {
        this.context = context;
        this.ring = ring;
        this.doorbotId = doorbotId;
        this.sink = sink;
    }

    /** Starts in the background; failures are logged and end the view. */
    void start() {
        new Thread(() -> {
            try {
                RingCamera camera = null;
                for (RingCamera c : ring.cameras()) if (c.id == doorbotId) camera = c;
                if (camera == null) throw new IllegalStateException("camera " + doorbotId + " not found");
                createPeerConnection();
                call = camera.startLiveCall(this, new LiveCall.Listener() {
                    @Override
                    public void onCameraConnected() {
                        log("camera connected");
                    }

                    @Override
                    public void onAnswered() {
                        log("answer accepted");
                    }

                    @Override
                    public void onEnded(String reason) {
                        log("ended: " + reason);
                    }
                });
                if (stopped) call.stop();
            } catch (Exception e) {
                log("could not start: " + e);
                stop();
            }
        }, "live-view").start();
    }

    void stop() {
        stopped = true;
        LiveCall c = call;
        if (c != null) c.stop(); // closes the peer connection through close()
        else close();
    }

    private void createPeerConnection() {
        List<PeerConnection.IceServer> servers = new ArrayList<>();
        for (String url : LiveCall.ICE_SERVERS) servers.add(PeerConnection.IceServer.builder(url).createIceServer());
        PeerConnection.RTCConfiguration cfg = new PeerConnection.RTCConfiguration(servers);
        cfg.sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN;
        pc = factory(context).createPeerConnection(cfg, new PeerConnection.Observer() {
            @Override
            public void onIceCandidate(IceCandidate c) {
                LiveCall.IceSink s = iceSink;
                if (s != null) s.onIceCandidate(c.sdp, c.sdpMLineIndex);
            }

            @Override
            public void onTrack(RtpTransceiver t) {
                MediaStreamTrack track = t.getReceiver().track();
                if (track instanceof VideoTrack) {
                    ((VideoTrack) track).addSink(sink);
                } else if (track != null) {
                    track.setEnabled(false); // mute the door's audio
                }
            }

            @Override
            public void onConnectionChange(PeerConnection.PeerConnectionState s) {
                log("connection " + s);
                if (s == PeerConnection.PeerConnectionState.FAILED) new Thread(LiveView.this::stop).start();
            }

            @Override public void onSignalingChange(PeerConnection.SignalingState s) { }
            @Override public void onIceConnectionChange(PeerConnection.IceConnectionState s) { }
            @Override public void onIceConnectionReceivingChange(boolean b) { }
            @Override public void onIceGatheringChange(PeerConnection.IceGatheringState s) { }
            @Override public void onIceCandidatesRemoved(IceCandidate[] c) { }
            @Override public void onAddStream(MediaStream s) { }
            @Override public void onRemoveStream(MediaStream s) { }
            @Override public void onDataChannel(DataChannel d) { }
            @Override public void onRenegotiationNeeded() { }
            @Override public void onAddTrack(RtpReceiver r, MediaStream[] s) { }
        });
        pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_AUDIO,
                new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_RECV));
        pc.addTransceiver(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO,
                new RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.RECV_ONLY));
    }

    // ---- LiveCall.PeerConnection ----

    @Override
    public String createOffer() throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        String[] sdp = new String[1];
        String[] error = new String[1];
        pc.createOffer(new Sdp() {
            @Override
            public void onCreateSuccess(SessionDescription offer) {
                pc.setLocalDescription(new Sdp() {
                    @Override
                    public void onSetSuccess() {
                        sdp[0] = offer.description;
                        done.countDown();
                    }

                    @Override
                    public void onSetFailure(String e) {
                        error[0] = e;
                        done.countDown();
                    }
                }, offer);
            }

            @Override
            public void onCreateFailure(String e) {
                error[0] = e;
                done.countDown();
            }
        }, new MediaConstraints());
        if (!done.await(10, TimeUnit.SECONDS) || sdp[0] == null) throw new IllegalStateException("offer failed: " + error[0]);
        return sdp[0];
    }

    @Override
    public void acceptAnswer(String answer) {
        pc.setRemoteDescription(new Sdp(), new SessionDescription(SessionDescription.Type.ANSWER, answer));
    }

    @Override
    public void addIceCandidate(String candidate, int line) {
        PeerConnection p = pc;
        if (p != null) p.addIceCandidate(new IceCandidate(String.valueOf(line), line, candidate));
    }

    @Override
    public void setIceCandidateSink(LiveCall.IceSink sink) {
        iceSink = sink;
    }

    @Override
    public void close() {
        PeerConnection p = pc;
        pc = null;
        // Never dispose from a WebRTC callback thread (it deadlocks): hand it to a thread of its own.
        if (p != null) new Thread(() -> {
            try {
                p.dispose();
            } catch (Exception ignored) {
            }
        }, "live-view-dispose").start();
    }

    private static void log(String s) {
        Log.i(DoorbellService.TAG, "live: " + s);
    }

    /** SdpObserver with empty defaults. */
    private static class Sdp implements SdpObserver {
        @Override public void onCreateSuccess(SessionDescription d) { }
        @Override public void onSetSuccess() { }
        @Override public void onCreateFailure(String e) { log("sdp create failed: " + e); }
        @Override public void onSetFailure(String e) { log("sdp set failed: " + e); }
    }
}
