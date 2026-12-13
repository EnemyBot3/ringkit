package dev.ringkit.cli;

import dev.ringkit.Ring;

import org.json.JSONObject;

import java.io.Console;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;

/**
 * Laptop tool for ringkit.
 *   login                 sign in (asks for email, password and the verification code); saves only the refresh token
 *   cameras               list cameras and doorbells
 *   snapshot              save a fresh snapshot of each camera
 *   listen                print doorbell presses and motion as they happen, and save a snapshot of each
 *   token                 print the saved state as JSON (to copy to another device; contains secrets)
 * State: %USERPROFILE%\.ringkit\state.json (override with RINGKIT_STATE).
 */
public final class Main {
    private static Path statePath() {
        String env = System.getenv("RINGKIT_STATE");
        return env != null ? Paths.get(env) : Paths.get(System.getProperty("user.home"), ".ringkit", "state.json");
    }

    private static JSONObject load() throws IOException {
        Path p = statePath();
        return Files.exists(p) ? new JSONObject(new String(Files.readAllBytes(p), StandardCharsets.UTF_8)) : new JSONObject();
    }

    private static synchronized void save(JSONObject state) {
        try {
            Path p = statePath();
            Files.createDirectories(p.getParent());
            Files.write(p, state.toString(2).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            System.err.println("could not save state: " + e);
        }
    }

    private static void log(String s) {
        System.out.println(LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss.SSS")) + "  " + s);
    }

    public static void main(String[] args) throws Exception {
        String cmd = args.length > 0 ? args[0] : "help";
        JSONObject state = load();
        Ring ring = new Ring(state, "ringkit");
        switch (cmd) {
            case "login": {
                Console c = System.console();
                if (c == null) throw new IllegalStateException("run this in a terminal");
                String email = c.readLine("Ring email: ");
                String password = new String(c.readPassword("Ring password (hidden): "));
                String code = null;
                while (true) {
                    try {
                        ring.signIn(email, password, code);
                        break;
                    } catch (Ring.NeedsCode needs) {
                        code = c.readLine(needs.prompt + ": ").trim();
                    }
                }
                save(ring.state());
                log("Signed in. Saved the refresh token to " + statePath() + " (your password was not stored).");
                break;
            }
            case "cameras":
                for (dev.ringkit.RingCamera cam : ring.cameras()) {
                    log(cam.id + "  " + cam.name + "  " + cam.kind + (cam.doorbell ? "  (doorbell)" : ""));
                }
                save(ring.state());
                break;
            case "snapshot":
                for (dev.ringkit.RingCamera cam : ring.cameras()) {
                    byte[] jpg = ring.snapshot(cam.id, null);
                    Path out = Paths.get("snapshot-" + cam.id + ".jpg");
                    Files.write(out, jpg);
                    log(cam.name + ": " + jpg.length + " bytes -> " + out.toAbsolutePath());
                }
                save(ring.state());
                break;
            case "listen":
                ring.listen(new Ring.Listener() {
                    @Override
                    public void onEvent(Ring.Event e) {
                        log((e.isDoorbell() ? "DOORBELL" : e.isMotion() ? "MOTION" : e.category) + "  " + e.deviceName
                                + "  " + e.subtype + "  ding " + e.dingId);
                        try {
                            byte[] jpg = ring.snapshot(e.deviceId, e.snapshotUuid);
                            Path out = Paths.get("event-" + System.currentTimeMillis() + ".jpg");
                            Files.write(out, jpg);
                            log("  snapshot " + jpg.length + " bytes -> " + out.toAbsolutePath());
                        } catch (Exception ex) {
                            log("  snapshot failed: " + ex.getMessage());
                        }
                    }

                    @Override
                    public void onStateChanged() {
                        save(ring.state());
                    }

                    @Override
                    public void onStatus(String status) {
                        log(status);
                    }
                });
                break;
            case "token":
                System.out.println(state.toString(2));
                break;
            default:
                System.out.println("usage: ringkit login | cameras | snapshot | listen | token");
        }
    }
}
