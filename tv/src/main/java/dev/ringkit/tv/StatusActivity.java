package dev.ringkit.tv;

import android.app.Activity;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.widget.TextView;

/** Opening the app starts the listener and shows its status. */
public final class StatusActivity extends Activity {
    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView text;
    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            text.setText("Doorbell\n\n" + DoorbellService.status + "\n\nA doorbell press chimes and shows a picture in the top-right corner.");
            ui.postDelayed(this, 1000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        DoorbellService.start(this);
        text = new TextView(this);
        text.setGravity(Gravity.CENTER);
        text.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        text.setTextColor(0xFFFFFFFF);
        text.setBackgroundColor(0xFF10161C);
        setContentView(text);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(tick);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(tick);
        super.onPause();
    }
}
