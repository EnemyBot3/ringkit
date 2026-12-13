package dev.ringkit.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Outline;
import android.graphics.PixelFormat;
import android.graphics.drawable.GradientDrawable;
import android.os.Handler;
import android.os.Looper;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import org.webrtc.RendererCommon;
import org.webrtc.SurfaceViewRenderer;
import org.webrtc.VideoSink;

import java.text.DateFormat;
import java.util.Date;

/** The corner toast, top right over whatever is on screen: the door's video (snapshot until live) and a caption. */
final class DoorbellToast {
    private static final long SHOW_MS = 45_000;

    private final Context context;
    private final WindowManager wm;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private FrameLayout root;
    private ImageView picture;
    private View cover;
    private SurfaceViewRenderer video;
    private boolean live;
    /** Called when the toast goes away (to end the live view). */
    Runnable onHidden;
    private TextView waiting, status, liveBadge;
    private String clock = "";
    private final Runnable autoHide = this::hide;

    DoorbellToast(Context context) {
        this.context = context;
        this.wm = context.getSystemService(WindowManager.class);
    }

    void show(String name, Bitmap image) {
        ui.removeCallbacks(autoHide);
        if (root == null) build(name);
        if (image != null) setPicture(image);
        ui.postDelayed(autoHide, SHOW_MS);
    }

    /** Where live frames go; the snapshot gives way to the video at its first frame. */
    VideoSink videoSink() {
        return frame -> {
            SurfaceViewRenderer v = video;
            if (v != null) v.onFrame(frame);
        };
    }

    void setPicture(Bitmap image) {
        if (root == null || live) return;
        picture.setImageBitmap(image);
        picture.animate().alpha(1f).setDuration(250).start();
        waiting.setVisibility(View.GONE);
    }

    void hide() {
        ui.removeCallbacks(autoHide);
        if (root == null) return;
        View gone = root;
        root = null;
        live = false;
        SurfaceViewRenderer v = video;
        video = null;
        if (onHidden != null) onHidden.run();
        if (v != null) ui.postDelayed(v::release, 400);
        gone.animate().translationX(gone.getWidth() + dp(40)).setInterpolator(null).alpha(0f).setDuration(260)
                .withEndAction(() -> {
                    try {
                        wm.removeView(gone);
                    } catch (Exception ignored) {
                    }
                }).start();
    }

    private void build(String name) {
        DisplayMetrics m = new DisplayMetrics();
        wm.getDefaultDisplay().getRealMetrics(m);
        // Sized from the screen, not dp: about 22% of the width, the video 16:9, a slim caption under it.
        float u = m.widthPixels / 1920f;
        int pad = px(6, u), cardW = px(420, u), videoW = cardW - 2 * pad, videoH = videoW * 9 / 16;

        LinearLayout card = new LinearLayout(context);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(pad, pad, pad, 0);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xF2121418);
        bg.setCornerRadius(px(16, u));
        bg.setStroke(Math.max(1, px(1, u)), 0x26FFFFFF);
        card.setBackground(bg);
        root = new FrameLayout(context);
        root.addView(card);

        // The video, with nothing drawn over it once it is live. Until then a cover and the snapshot sit on top.
        FrameLayout screen = new FrameLayout(context);
        screen.setClipToOutline(true);
        int inner = px(11, u);
        screen.setOutlineProvider(new ViewOutlineProvider() {
            @Override
            public void getOutline(View view, Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), inner);
            }
        });
        card.addView(screen, new LinearLayout.LayoutParams(videoW, videoH));

        video = new SurfaceViewRenderer(context);
        video.init(LiveView.egl().getEglBaseContext(), new RendererCommon.RendererEvents() {
            @Override
            public void onFirstFrameRendered() {
                ui.post(() -> {
                    if (root == null) return;
                    live = true;
                    cover.setVisibility(View.GONE);
                    picture.setVisibility(View.GONE);
                    waiting.setVisibility(View.GONE);
                    liveBadge.setVisibility(View.VISIBLE);
                });
            }

            @Override
            public void onFrameResolutionChanged(int w, int h, int rotation) {
            }
        });
        video.setScalingType(RendererCommon.ScalingType.SCALE_ASPECT_FILL);
        screen.addView(video, new FrameLayout.LayoutParams(-1, -1));
        cover = new View(context);
        cover.setBackgroundColor(0xFF0B0D10);
        screen.addView(cover, new FrameLayout.LayoutParams(-1, -1));
        picture = new ImageView(context);
        picture.setScaleType(ImageView.ScaleType.CENTER_CROP);
        picture.setAlpha(0f);
        screen.addView(picture, new FrameLayout.LayoutParams(-1, -1));
        waiting = text("Connecting…", 18 * u, 0x80FFFFFF);
        screen.addView(waiting, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));

        // Caption: a pulsing dot, the camera's name and the time, and a LIVE badge once the video runs.
        LinearLayout caption = new LinearLayout(context);
        caption.setGravity(Gravity.CENTER_VERTICAL);
        caption.setPadding(px(10, u), px(12, u), px(8, u), px(14, u));
        View dot = new View(context);
        GradientDrawable dotBg = new GradientDrawable();
        dotBg.setShape(GradientDrawable.OVAL);
        dotBg.setColor(0xFF3FA9F5);
        dot.setBackground(dotBg);
        LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(px(13, u), px(13, u));
        dotLp.rightMargin = px(14, u);
        caption.addView(dot, dotLp);
        pulse(dot);

        LinearLayout words = new LinearLayout(context);
        words.setOrientation(LinearLayout.VERTICAL);
        TextView title = text(name, 26 * u, Color.WHITE);
        title.setTypeface(android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL));
        words.addView(title);
        clock = DateFormat.getTimeInstance(DateFormat.SHORT).format(new Date());
        status = text(clock + "  ·  Doorbell", 19 * u, 0x8CFFFFFF);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(-2, -2);
        statusLp.topMargin = px(4, u);
        words.addView(status, statusLp);
        caption.addView(words, new LinearLayout.LayoutParams(0, -2, 1f));

        liveBadge = text("LIVE", 16 * u, Color.WHITE);
        liveBadge.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        liveBadge.setLetterSpacing(0.12f);
        liveBadge.setPadding(px(11, u), px(5, u), px(11, u), px(5, u));
        GradientDrawable badgeBg = new GradientDrawable();
        badgeBg.setColor(0xFFE5484D);
        badgeBg.setCornerRadius(px(6, u));
        liveBadge.setBackground(badgeBg);
        liveBadge.setVisibility(View.GONE);
        caption.addView(liveBadge);
        card.addView(caption, new LinearLayout.LayoutParams(-1, -2));

        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(cardW, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.END;
        lp.x = px(40, u);
        lp.y = px(40, u);
        try {
            wm.addView(root, lp);
            root.setTranslationX(cardW + px(60, u));
            root.animate().translationX(0).setDuration(320)
                    .setInterpolator(new android.view.animation.DecelerateInterpolator(2f)).start();
        } catch (Exception e) {
            // No overlay permission: appops set dev.ringkit.tv SYSTEM_ALERT_WINDOW allow
            Log.w(DoorbellService.TAG, "cannot show the toast: " + e);
            root = null;
        }
    }

    private void pulse(View dot) {
        dot.animate().alpha(0.25f).setDuration(700).withEndAction(() ->
                dot.animate().alpha(1f).setDuration(700).withEndAction(() -> {
                    if (root != null && dot.isAttachedToWindow()) pulse(dot);
                }).start()).start();
    }

    private static int px(int v, float u) {
        return Math.round(v * u);
    }

    private TextView text(String s, float px, int color) {
        TextView t = new TextView(context);
        t.setText(s);
        t.setTextColor(color);
        t.setTextSize(TypedValue.COMPLEX_UNIT_PX, px);
        t.setIncludeFontPadding(false);
        t.setSingleLine(true);
        return t;
    }

    private int dp(int v) {
        return Math.round(v * context.getResources().getDisplayMetrics().density);
    }
}
