package dev.ringkit.tv;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.AudioAttributes;
import android.media.SoundPool;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

import dev.ringkit.Ring;

/**
 * Keeps a Ring push connection open while the TV is on. A doorbell press plays a chime and slides a toast with the
 * snapshot into the top-right corner, over whatever is on screen.
 *
 * Shell-only extras (the service needs android.permission.DUMP, which only ADB has):
 *   import64  a ringkit state JSON, base64-encoded, from the laptop tool; only its refresh token and hardware id are kept
 *   test    show the toast and play the chime with a fresh snapshot
 */
public final class DoorbellService extends Service {
    static final String TAG = "Doorbell";
    static volatile String status = "starting";
    private static final String CHANNEL = "doorbell";

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SoundPool sounds;
    private int chime;
    private DoorbellToast toast;
    private volatile Ring ring;
    private Thread worker;
    private volatile boolean stopped;
    private LiveView liveView;

    static void start(Context context) {
        context.startForegroundService(new Intent(context, DoorbellService.class));
    }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "Doorbell", NotificationManager.IMPORTANCE_MIN));
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Doorbell")
                .setContentText("Listening for the Ring doorbell")
                .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
                .build();
        startForeground(1, n);
        sounds = new SoundPool.Builder().setMaxStreams(2).setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_NOTIFICATION_EVENT)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()).build();
        chime = sounds.load(this, R.raw.chime, 1);
        toast = new DoorbellToast(this);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.hasExtra("import64")) {
            try {
                // Base64 so the JSON survives the shell's quoting on the way in.
                JSONObject from = new JSONObject(new String(android.util.Base64.decode(
                        intent.getStringExtra("import64"), android.util.Base64.DEFAULT), StandardCharsets.UTF_8));
                JSONObject state = new JSONObject()
                        .put("refreshToken", from.getString("refreshToken"))
                        .put("hardwareId", from.getString("hardwareId"));
                // Ring keeps sending to the push registration first made under this hardware id, so take it over.
                if (from.has("push")) state.put("push", from.getJSONObject("push"));
                save(state);
                Log.i(TAG, "imported a sign-in");
                restart();
            } catch (Exception e) {
                Log.w(TAG, "import failed", e);
            }
        } else if (intent != null && intent.getBooleanExtra("test", false)) {
            new Thread(() -> showPress("Front Door", 0, null), "doorbell-test").start();
        }
        if (worker == null) restart();
        return START_STICKY;
    }

    private synchronized void restart() {
        Ring old = ring;
        if (old != null) old.stopEvents();
        if (worker != null) worker.interrupt();
        worker = new Thread(this::listenLoop, "doorbell-listen");
        worker.start();
    }

    private void listenLoop() {
        Thread me = Thread.currentThread();
        while (!stopped && worker == me) {
            try {
                JSONObject state = load();
                if (!state.has("refreshToken")) {
                    status = "not signed in";
                    Log.i(TAG, status);
                    return;
                }
                Ring r = new Ring(state, "TV doorbell");
                ring = r;
                r.listen(new Ring.Listener() {
                    @Override
                    public void onEvent(Ring.Event e) {
                        Log.i(TAG, "event " + e.category + " " + e.deviceName + " " + e.subtype);
                        if (e.isDoorbell()) showPress(e.deviceName, e.deviceId, e.snapshotUuid);
                    }

                    @Override
                    public void onStateChanged() {
                        save(r.state());
                    }

                    @Override
                    public void onStatus(String s) {
                        status = s;
                        Log.i(TAG, s);
                    }
                });
            } catch (Exception e) {
                status = "error: " + e.getMessage();
                Log.w(TAG, "listen failed", e);
            }
            try {
                Thread.sleep(30_000);
            } catch (InterruptedException e) {
                return;
            }
        }
    }

    /** Chime now; toast as soon as the snapshot arrives (or straight away without one). */
    private void showPress(String name, long deviceId, String uuid) {
        ui.post(() -> {
            sounds.play(chime, 1f, 1f, 1, 0, 1f);
            toast.show(name, null);
        });
        Ring live = ring;
        long liveId = deviceId;
        try {
            if (live != null && liveId == 0) {
                for (dev.ringkit.RingCamera c : live.cameras()) if (c.doorbell) liveId = c.id;
            }
        } catch (Exception ignored) {
        }
        if (live != null && liveId != 0) {
            long id = liveId;
            ui.post(() -> {
                if (liveView != null) return; // already watching
                liveView = new LiveView(this, live, id, toast.videoSink());
                toast.onHidden = () -> {
                    LiveView v = liveView;
                    liveView = null;
                    if (v != null) new Thread(v::stop).start();
                };
                liveView.start();
            });
        }
        Bitmap picture = null;
        try {
            Ring r = ring;
            long id = deviceId;
            if (r != null && id == 0) {
                for (dev.ringkit.RingCamera c : r.cameras()) if (c.doorbell) id = c.id;
            }
            if (r != null && id != 0) {
                byte[] jpg = r.snapshot(id, uuid);
                picture = BitmapFactory.decodeByteArray(jpg, 0, jpg.length);
            }
        } catch (Exception e) {
            Log.w(TAG, "snapshot failed: " + e.getMessage());
        }
        Bitmap shown = picture;
        if (shown != null) ui.post(() -> toast.setPicture(shown));
    }

    private File stateFile() {
        return new File(getFilesDir(), "ring-state.json");
    }

    private JSONObject load() {
        try {
            File f = stateFile();
            return f.exists() ? new JSONObject(new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8))
                    : new JSONObject();
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    private synchronized void save(JSONObject state) {
        try {
            File tmp = new File(getFilesDir(), "ring-state.json.tmp");
            Files.write(tmp.toPath(), state.toString().getBytes(StandardCharsets.UTF_8));
            if (!tmp.renameTo(stateFile())) Log.w(TAG, "could not save state");
        } catch (Exception e) {
            Log.w(TAG, "could not save state", e);
        }
    }

    @Override
    public void onDestroy() {
        stopped = true;
        Ring r = ring;
        if (r != null) r.stopEvents();
        if (worker != null) worker.interrupt();
        toast.hide();
        sounds.release();
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
