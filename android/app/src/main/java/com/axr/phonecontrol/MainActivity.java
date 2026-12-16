package com.axr.phonecontrol;

import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

public class MainActivity extends Activity {
    private TextView status;
    private EditText url, token, minutes;
    private TextView log;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            log.setText(ControlService.logText());
            ui.postDelayed(this, 2000);
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        SharedPreferences prefs = getSharedPreferences("control", MODE_PRIVATE);

        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(48, 48, 48, 48);

        TextView info = new TextView(this);
        info.setText("Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), " + Build.MODEL
                + (Build.VERSION.SDK_INT < 30 ? "\nScreenshots need Android 11+. Everything else works." : ""));
        box.addView(info);

        url = field(box, "Server URL (https://...)", prefs.getString("url", ""), InputType.TYPE_TEXT_VARIATION_URI);
        token = field(box, "Phone token", prefs.getString("token", ""), InputType.TYPE_TEXT_VARIATION_PASSWORD);

        minutes = field(box, "Auto-stop after minutes (empty = never)", "", InputType.TYPE_CLASS_NUMBER);

        button(box, "1. Enable accessibility", () ->
                startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)));
        button(box, "2. START", () -> {
            String address = url.getText().toString().trim().replaceAll("/+$", "");
            if (!address.startsWith("https://")) {
                status.setText("The URL must start with https://");
                return;
            }
            String m = minutes.getText().toString().trim();
            long until = m.isEmpty() ? 0 : System.currentTimeMillis() + Math.min(Long.parseLong(m), 1440) * 60000;
            prefs.edit().putString("url", address).putString("token", token.getText().toString().trim())
                    .putBoolean("on", true).putLong("until", until).apply();
            ControlService service = ControlService.instance;
            if (service == null) status.setText("Enable accessibility first, then press START again.");
            else {
                service.start();
                status.setText("Remote control is ON. Press the red STOP button to end it.");
            }
        });
        button(box, "STOP", () -> {
            prefs.edit().putBoolean("on", false).putLong("until", 0).apply();
            if (ControlService.instance != null) ControlService.instance.stop();
            status.setText("Remote control is OFF.");
        });

        status = new TextView(this);
        status.setText(prefs.getBoolean("on", false) ? "Remote control is ON." : "Remote control is OFF.");
        box.addView(status);

        log = new TextView(this);
        log.setTextSize(12);
        log.setPadding(0, 32, 0, 0);
        box.addView(log);

        ScrollView scroll = new ScrollView(this);
        scroll.setFitsSystemWindows(true);
        scroll.addView(box);
        setContentView(scroll);
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        ui.removeCallbacks(refresh);
        super.onPause();
    }

    private EditText field(LinearLayout box, String hint, String value, int type) {
        EditText input = new EditText(this);
        input.setHint(hint);
        input.setInputType((type == InputType.TYPE_CLASS_NUMBER ? 0 : InputType.TYPE_CLASS_TEXT) | type);
        input.setText(value);
        box.addView(input);
        return input;
    }

    private void button(LinearLayout box, String text, Runnable action) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(v -> action.run());
        box.addView(button);
    }
}
