package dev.ringkit.tv;

import android.graphics.Rect;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.util.Log;

import org.webrtc.EncodedImage;
import org.webrtc.JavaI420Buffer;
import org.webrtc.VideoCodecInfo;
import org.webrtc.VideoCodecStatus;
import org.webrtc.VideoDecoder;
import org.webrtc.VideoDecoderFactory;
import org.webrtc.VideoFrame;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * H.264 through Android's own software decoder (c2.android.avc.decoder / OMX.google.h264.decoder), handing WebRTC
 * I420 frames. A TV's hardware decoder is usually taken by whatever is playing (and MediaTek's will not run a second
 * stream), while Ring only sends H.264/H.265. WebRTC's own software factory does not offer H.264, hence this class.
 */
final class SoftH264Decoder implements VideoDecoder {
    private static final String[] CODECS = {"c2.android.avc.decoder", "OMX.google.h264.decoder"};

    static VideoDecoderFactory factory() {
        return new VideoDecoderFactory() {
            @Override
            public VideoDecoder createDecoder(VideoCodecInfo info) {
                return "H264".equalsIgnoreCase(info.name) ? new SoftH264Decoder() : null;
            }

            @Override
            public VideoCodecInfo[] getSupportedCodecs() {
                return new VideoCodecInfo[]{h264("640c1f"), h264("42e01f")};
            }
        };
    }

    private static VideoCodecInfo h264(String profile) {
        Map<String, String> p = new HashMap<>();
        p.put("level-asymmetry-allowed", "1");
        p.put("packetization-mode", "1");
        p.put("profile-level-id", profile);
        return new VideoCodecInfo("H264", p, new ArrayList<>());
    }

    private MediaCodec codec;
    private Callback callback;
    private Thread output;
    private volatile boolean running;
    private boolean sawKeyFrame;

    @Override
    public VideoCodecStatus initDecode(Settings settings, Callback callback) {
        this.callback = callback;
        int w = settings.width > 0 ? settings.width : 1920, h = settings.height > 0 ? settings.height : 1080;
        for (String name : CODECS) {
            try {
                MediaFormat f = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h);
                f.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                MediaCodec c = MediaCodec.createByCodecName(name);
                c.configure(f, null, null, 0);
                c.start();
                codec = c;
                running = true;
                output = new Thread(this::drain, "live-decoder-out");
                output.start();
                Log.i(DoorbellService.TAG, "live: decoding with " + name);
                return VideoCodecStatus.OK;
            } catch (Exception e) {
                Log.w(DoorbellService.TAG, "live: " + name + " unavailable: " + e);
            }
        }
        return VideoCodecStatus.ERROR;
    }

    @Override
    public VideoCodecStatus decode(EncodedImage frame, DecodeInfo info) {
        MediaCodec c = codec;
        if (c == null) return VideoCodecStatus.UNINITIALIZED;
        if (!sawKeyFrame) {
            if (frame.frameType != EncodedImage.FrameType.VideoFrameKey) return VideoCodecStatus.NO_OUTPUT;
            sawKeyFrame = true;
        }
        try {
            int i = c.dequeueInputBuffer(500_000);
            if (i < 0) {
                sawKeyFrame = false; // a frame was dropped: wait for the next key frame
                return VideoCodecStatus.ERROR;
            }
            ByteBuffer in = c.getInputBuffer(i);
            ByteBuffer data = frame.buffer.duplicate();
            data.rewind();
            int size = data.remaining();
            in.clear();
            in.put(data);
            c.queueInputBuffer(i, 0, size, frame.captureTimeNs / 1000, 0);
            return VideoCodecStatus.OK;
        } catch (Exception e) {
            Log.w(DoorbellService.TAG, "live: decode: " + e);
            return VideoCodecStatus.ERROR;
        }
    }

    private void drain() {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (running) {
            try {
                int i = codec.dequeueOutputBuffer(info, 20_000);
                if (i < 0) continue;
                try (Image img = codec.getOutputImage(i)) {
                    if (img != null) {
                        VideoFrame f = new VideoFrame(toI420(img), 0, info.presentationTimeUs * 1000);
                        callback.onDecodedFrame(f, null, null);
                        f.release();
                    }
                }
                codec.releaseOutputBuffer(i, false);
            } catch (Exception e) {
                if (running) Log.w(DoorbellService.TAG, "live: decoder output: " + e);
                return;
            }
        }
    }

    private static JavaI420Buffer toI420(Image img) {
        Rect crop = img.getCropRect();
        int w = crop.width() & ~1, h = crop.height() & ~1;
        JavaI420Buffer out = JavaI420Buffer.allocate(w, h);
        Image.Plane[] p = img.getPlanes();
        copy(p[0], crop.left, crop.top, w, h, out.getDataY(), out.getStrideY());
        copy(p[1], crop.left / 2, crop.top / 2, w / 2, h / 2, out.getDataU(), out.getStrideU());
        copy(p[2], crop.left / 2, crop.top / 2, w / 2, h / 2, out.getDataV(), out.getStrideV());
        return out;
    }

    private static void copy(Image.Plane plane, int x, int y, int w, int h, ByteBuffer dst, int dstStride) {
        ByteBuffer src = plane.getBuffer();
        int rowStride = plane.getRowStride(), pixelStride = plane.getPixelStride();
        byte[] row = new byte[w];
        for (int r = 0; r < h; r++) {
            int base = (y + r) * rowStride + x * pixelStride;
            if (pixelStride == 1) {
                src.position(base);
                src.get(row, 0, w);
            } else {
                for (int c = 0; c < w; c++) row[c] = src.get(base + c * pixelStride);
            }
            dst.position(r * dstStride);
            dst.put(row, 0, w);
        }
        dst.rewind();
    }

    @Override
    public VideoCodecStatus release() {
        running = false;
        try {
            if (output != null) output.join(500);
        } catch (InterruptedException ignored) {
        }
        if (codec != null) {
            try {
                codec.stop();
            } catch (Exception ignored) {
            }
            codec.release();
            codec = null;
        }
        return VideoCodecStatus.OK;
    }

    @Override
    public String getImplementationName() {
        return "SoftH264Decoder";
    }
}
