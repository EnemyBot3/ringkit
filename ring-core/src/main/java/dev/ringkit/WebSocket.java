package dev.ringkit;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Map;

import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;

/**
 * A small RFC 6455 WebSocket client (text messages, ping/pong, close) so the library needs no dependencies: Ring's
 * live view signalling and the alarm/lighting hub connection both use it. Messages arrive on a reader thread.
 */
public final class WebSocket {
    public interface Listener {
        default void onOpen(WebSocket ws) {
        }

        void onMessage(WebSocket ws, String text);

        /** The connection ended (closed by either side, or failed: error is then non-null). Called once. */
        default void onClosed(WebSocket ws, int code, String reason, Exception error) {
        }
    }

    private static final SecureRandom RANDOM = new SecureRandom();

    private final SSLSocket socket;
    private final OutputStream out;
    private final Listener listener;
    private volatile boolean closed;

    private WebSocket(SSLSocket socket, Listener listener) throws IOException {
        this.socket = socket;
        this.out = socket.getOutputStream();
        this.listener = listener;
    }

    /** Connects (wss:// only) and starts reading; returns once the handshake is done. */
    public static WebSocket connect(String url, Map<String, String> headers, Listener listener) throws IOException {
        URI uri = URI.create(url);
        if (!"wss".equals(uri.getScheme())) throw new IOException("only wss:// is supported");
        int port = uri.getPort() > 0 ? uri.getPort() : 443;
        SSLSocket s = (SSLSocket) SSLSocketFactory.getDefault().createSocket(uri.getHost(), port);
        s.setSoTimeout(30_000);
        s.startHandshake();
        String path = (uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath())
                + (uri.getRawQuery() != null ? "?" + uri.getRawQuery() : "");
        byte[] nonce = new byte[16];
        RANDOM.nextBytes(nonce);
        String key = Base64.getEncoder().encodeToString(nonce);
        StringBuilder req = new StringBuilder()
                .append("GET ").append(path).append(" HTTP/1.1\r\n")
                .append("Host: ").append(uri.getHost()).append(port == 443 ? "" : ":" + port).append("\r\n")
                .append("Upgrade: websocket\r\nConnection: Upgrade\r\n")
                .append("Sec-WebSocket-Key: ").append(key).append("\r\n")
                .append("Sec-WebSocket-Version: 13\r\n");
        if (headers != null) for (Map.Entry<String, String> h : headers.entrySet()) {
            req.append(h.getKey()).append(": ").append(h.getValue()).append("\r\n");
        }
        req.append("\r\n");
        s.getOutputStream().write(req.toString().getBytes(StandardCharsets.UTF_8));
        s.getOutputStream().flush();

        InputStream in = new BufferedInputStream(s.getInputStream());
        String status = readLine(in);
        if (status == null || !status.contains(" 101")) {
            s.close();
            throw new IOException("WebSocket handshake refused: " + status);
        }
        String accept = null;
        for (String line; (line = readLine(in)) != null && !line.isEmpty(); ) {
            int c = line.indexOf(':');
            if (c > 0 && line.substring(0, c).trim().equalsIgnoreCase("Sec-WebSocket-Accept")) {
                accept = line.substring(c + 1).trim();
            }
        }
        try {
            String expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
                    .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").getBytes(StandardCharsets.UTF_8)));
            if (!expected.equals(accept)) {
                s.close();
                throw new IOException("WebSocket handshake: bad Sec-WebSocket-Accept");
            }
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        s.setSoTimeout(0);
        WebSocket ws = new WebSocket(s, listener);
        listener.onOpen(ws);
        Thread reader = new Thread(() -> ws.readLoop(in), "websocket-read");
        reader.setDaemon(true);
        reader.start();
        return ws;
    }

    private static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        for (int c; (c = in.read()) != -1; ) {
            if (c == '\n') {
                String s = b.toString("UTF-8");
                return s.endsWith("\r") ? s.substring(0, s.length() - 1) : s;
            }
            b.write(c);
        }
        return b.size() == 0 ? null : b.toString("UTF-8");
    }

    public boolean isOpen() {
        return !closed;
    }

    public void send(String text) {
        try {
            sendFrame(0x1, text.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            fail(e);
        }
    }

    /** Sends a close frame and shuts the socket. */
    public void close(int code, String reason) {
        if (closed) return;
        try {
            byte[] r = reason == null ? new byte[0] : reason.getBytes(StandardCharsets.UTF_8);
            byte[] body = new byte[2 + r.length];
            body[0] = (byte) (code >> 8);
            body[1] = (byte) code;
            System.arraycopy(r, 0, body, 2, r.length);
            sendFrame(0x8, body);
        } catch (IOException ignored) {
        }
        finish(code, reason, null);
    }

    private void sendFrame(int opcode, byte[] payload) throws IOException {
        if (closed) return;
        ByteArrayOutputStream f = new ByteArrayOutputStream(payload.length + 14);
        f.write(0x80 | opcode);
        int n = payload.length;
        if (n < 126) {
            f.write(0x80 | n);
        } else if (n < 65536) {
            f.write(0x80 | 126);
            f.write(n >> 8);
            f.write(n);
        } else {
            f.write(0x80 | 127);
            for (int i = 7; i >= 0; i--) f.write((int) ((long) n >> (8 * i)));
        }
        byte[] mask = new byte[4];
        RANDOM.nextBytes(mask);
        f.write(mask, 0, 4);
        for (int i = 0; i < n; i++) f.write(payload[i] ^ mask[i & 3]);
        synchronized (out) {
            out.write(f.toByteArray());
            out.flush();
        }
    }

    private void readLoop(InputStream in) {
        ByteArrayOutputStream message = new ByteArrayOutputStream();
        int messageOpcode = 0;
        try {
            while (!closed) {
                int b0 = in.read(), b1 = in.read();
                if (b0 < 0 || b1 < 0) throw new IOException("connection closed");
                boolean fin = (b0 & 0x80) != 0;
                int opcode = b0 & 0x0F;
                long len = b1 & 0x7F;
                if (len == 126) len = (in.read() << 8) | in.read();
                else if (len == 127) {
                    len = 0;
                    for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
                }
                byte[] mask = null;
                if ((b1 & 0x80) != 0) {
                    mask = new byte[4];
                    readFully(in, mask);
                }
                byte[] payload = new byte[(int) len];
                readFully(in, payload);
                if (mask != null) for (int i = 0; i < payload.length; i++) payload[i] ^= mask[i & 3];

                if (opcode == 0x9) {
                    sendFrame(0xA, payload);
                } else if (opcode == 0x8) {
                    int code = payload.length >= 2 ? ((payload[0] & 0xFF) << 8) | (payload[1] & 0xFF) : 1005;
                    String reason = payload.length > 2 ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_8) : "";
                    if (!closed) {
                        try {
                            sendFrame(0x8, payload.length >= 2 ? new byte[]{payload[0], payload[1]} : new byte[0]);
                        } catch (IOException ignored) {
                        }
                    }
                    finish(code, reason, null);
                    return;
                } else if (opcode == 0x1 || opcode == 0x2 || opcode == 0x0) {
                    if (opcode != 0x0) messageOpcode = opcode;
                    message.write(payload, 0, payload.length);
                    if (fin) {
                        if (messageOpcode == 0x1) listener.onMessage(this, message.toString("UTF-8"));
                        message.reset();
                    }
                }
            }
        } catch (IOException e) {
            fail(e);
        }
    }

    private static void readFully(InputStream in, byte[] b) throws IOException {
        int got = 0;
        while (got < b.length) {
            int n = in.read(b, got, b.length - got);
            if (n < 0) throw new IOException("connection closed");
            got += n;
        }
    }

    private void fail(Exception e) {
        finish(1006, e.getMessage(), e);
    }

    private synchronized void finish(int code, String reason, Exception error) {
        if (closed) return;
        closed = true;
        try {
            socket.close();
        } catch (IOException ignored) {
        }
        listener.onClosed(this, code, reason, error);
    }
}
