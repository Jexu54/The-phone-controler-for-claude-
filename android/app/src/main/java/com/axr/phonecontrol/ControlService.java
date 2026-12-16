package com.axr.phonecontrol;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.GestureDescription;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Point;
import android.graphics.Rect;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.util.Base64;
import android.view.Display;
import android.view.Gravity;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import android.widget.Button;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class ControlService extends AccessibilityService {
    static volatile ControlService instance;

    private static final int MAX_WIDTH = 720;
    private final Handler main = new Handler(Looper.getMainLooper());
    private volatile Thread worker;
    private Button stopButton;
    private PowerManager.WakeLock keepAlive;

    // Recent actions, shown in the app so you can see what Claude did.
    private static final ArrayDeque<String> LOG = new ArrayDeque<>();

    static synchronized void log(String line) {
        LOG.addFirst(java.text.DateFormat.getTimeInstance().format(new java.util.Date()) + "  " + line);
        while (LOG.size() > 40) LOG.removeLast();
    }

    static synchronized String logText() {
        return LOG.isEmpty() ? "No actions yet." : String.join("\n", LOG);
    }

    @Override
    protected void onServiceConnected() {
        instance = this;
        if (prefs().getBoolean("on", false)) start();
    }

    @Override
    public void onDestroy() {
        stop();
        instance = null;
        super.onDestroy();
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) { }

    @Override
    public void onInterrupt() { }

    private SharedPreferences prefs() {
        return getSharedPreferences("control", MODE_PRIVATE);
    }

    /** Called on the main thread. */
    void start() {
        stop();
        showStopButton();
        // Keeps the CPU awake so the connection survives the screen turning off.
        keepAlive = getSystemService(PowerManager.class).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "phonecontrol:poll");
        keepAlive.acquire();
        log("Remote control ON");
        worker = new Thread(this::pollLoop);
        worker.start();
    }

    /** Called on the main thread. */
    void stop() {
        Thread old = worker;
        worker = null;
        if (old != null) old.interrupt();
        if (keepAlive != null && keepAlive.isHeld()) keepAlive.release();
        keepAlive = null;
        if (stopButton != null) {
            getSystemService(WindowManager.class).removeView(stopButton);
            stopButton = null;
        }
    }

    private void showStopButton() {
        stopButton = new Button(this);
        stopButton.setText("STOP");
        stopButton.setTextColor(Color.WHITE);
        stopButton.setBackgroundColor(Color.RED);
        stopButton.setOnClickListener(v -> {
            prefs().edit().putBoolean("on", false).putLong("until", 0).apply();
            log("STOP pressed");
            stop();
        });
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE, PixelFormat.TRANSLUCENT);
        params.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
        getSystemService(WindowManager.class).addView(stopButton, params);
    }

    // ---- server connection ----

    private boolean active() {
        return worker == Thread.currentThread();
    }

    private void pollLoop() {
        String base = prefs().getString("url", "");
        String token = prefs().getString("token", "");
        while (active()) {
            long until = prefs().getLong("until", 0);
            if (until > 0 && System.currentTimeMillis() > until) {
                prefs().edit().putBoolean("on", false).putLong("until", 0).apply();
                log("Timer ended, remote control OFF");
                main.post(this::stop);
                return;
            }
            try {
                String body = http(base + "/phone/poll", token, null);
                if (body.isEmpty() || !active()) continue;
                JSONObject command = new JSONObject(body);
                JSONObject result;
                try {
                    result = run(command.getString("action"), command.getJSONObject("args"));
                } catch (Exception e) {
                    result = new JSONObject().put("error", String.valueOf(e.getMessage()));
                }
                if (!active()) return;   // STOP was pressed while working
                http(base + "/phone/result", token,
                        new JSONObject().put("id", command.getString("id")).put("result", result).toString());
            } catch (Exception e) {
                try {
                    Thread.sleep(3000);
                } catch (InterruptedException stopped) {
                    return;
                }
            }
        }
    }

    private static String http(String address, String token, String body) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(address).openConnection();
        try {
            c.setConnectTimeout(10000);
            c.setReadTimeout(35000);
            c.setInstanceFollowRedirects(false);
            c.setRequestProperty("Authorization", "Bearer " + token);
            if (body != null) {
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body.getBytes(StandardCharsets.UTF_8));
                }
            }
            int status = c.getResponseCode();
            if (status == 204) return "";
            if (status != 200) throw new IOException("HTTP " + status);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream bytes = new ByteArrayOutputStream();
                byte[] chunk = new byte[4096];
                for (int n; (n = in.read(chunk)) != -1; ) bytes.write(chunk, 0, n);
                return new String(bytes.toByteArray(), StandardCharsets.UTF_8);
            }
        } finally {
            c.disconnect();
        }
    }

    // ---- actions ----

    private JSONObject run(String action, JSONObject args) throws Exception {
        log(action + (action.equals("type_text") ? "" : " " + args));
        // These are safe even while a blocked app is open, so Claude can leave it.
        switch (action) {
            case "press": return press(args.getString("button"));
            case "list_apps": return listApps();
            case "open_app": return openApp(args.getString("app"));
            case "wake_screen": return wakeScreen();
            case "wait":
                Thread.sleep(Math.max(0, Math.min(args.optInt("ms", 1000), 10000)));
                return text("done");
        }
        String blocked = blockedOnScreen();
        if (blocked != null) {
            return error("Blocked app on screen (" + blocked + "). Press home or open another app.");
        }
        switch (action) {
            case "phone_info": return phoneInfo();
            case "screenshot": return screenshot();
            case "read_screen": return readScreen();
            case "tap": {
                int ms = args.optBoolean("long_press") ? 800 : 60;
                return gesture(args.getInt("x"), args.getInt("y"), args.getInt("x"), args.getInt("y"), ms, false);
            }
            case "swipe":
                return gesture(args.getInt("x1"), args.getInt("y1"), args.getInt("x2"), args.getInt("y2"),
                        Math.max(50, Math.min(args.optInt("duration_ms", 300), 5000)),
                        args.optInt("fingers", 1) == 2);
            case "type_text": return typeText(args.getString("text"));
            case "tap_text": return tapText(args.getString("text"));
            case "scroll": return scroll(args.getString("direction"));
            case "press_enter": return pressEnter();
            default: return error("Unknown action. Update the app.");
        }
    }

    private static JSONObject text(String value) throws Exception {
        return new JSONObject().put("text", value);
    }

    private static JSONObject error(String value) throws Exception {
        return new JSONObject().put("error", value);
    }

    /** Name of a blocked app that is visible, "unknown" if the screen can't be checked, else null. */
    private String blockedOnScreen() {
        boolean checked = false;
        for (AccessibilityWindowInfo window : getWindows()) {
            if (window.getType() == AccessibilityWindowInfo.TYPE_ACCESSIBILITY_OVERLAY) continue;
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null || root.getPackageName() == null) {
                if (window.getType() == AccessibilityWindowInfo.TYPE_APPLICATION) return "unknown";
                continue;
            }
            checked = true;
            String name = root.getPackageName().toString();
            if (name.equals(getPackageName()) || Blocklist.blocks(name, label(name))) return label(name);
        }
        return checked ? null : "unknown";
    }

    private String label(String packageName) {
        try {
            PackageManager pm = getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString();
        } catch (PackageManager.NameNotFoundException e) {
            return packageName;
        }
    }

    @SuppressWarnings("deprecation")
    private Point screenSize() {
        Point size = new Point();
        getSystemService(WindowManager.class).getDefaultDisplay().getRealSize(size);
        return size;
    }

    /** Screen pixels to screenshot pixels. */
    private float scale() {
        return Math.min(1f, (float) MAX_WIDTH / screenSize().x);
    }

    private JSONObject phoneInfo() throws Exception {
        Point size = screenSize();
        AccessibilityNodeInfo root = getRootInActiveWindow();
        return text("Android " + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), "
                + Build.MANUFACTURER + " " + Build.MODEL
                + ", screen " + Math.round(size.x * scale()) + "x" + Math.round(size.y * scale())
                + ", current app " + (root == null ? "unknown" : root.getPackageName())
                + (Build.VERSION.SDK_INT < 30 ? ". Screenshots unsupported, use read_screen." : ""));
    }

    private JSONObject screenshot() throws Exception {
        if (Build.VERSION.SDK_INT < 30) return error("Screenshots need Android 11+. Use read_screen.");
        CompletableFuture<Bitmap> shot = new CompletableFuture<>();
        takeScreenshot(Display.DEFAULT_DISPLAY, getMainExecutor(), new TakeScreenshotCallback() {
            @Override
            public void onSuccess(ScreenshotResult result) {
                Bitmap hardware = Bitmap.wrapHardwareBuffer(result.getHardwareBuffer(), result.getColorSpace());
                shot.complete(hardware.copy(Bitmap.Config.ARGB_8888, false));
                result.getHardwareBuffer().close();
            }

            @Override
            public void onFailure(int code) {
                shot.completeExceptionally(new IOException("Screenshot failed (code " + code + "), wait a second and retry"));
            }
        });
        Bitmap full = shot.get(10, TimeUnit.SECONDS);
        // The screen may have changed while the picture was being taken.
        if (blockedOnScreen() != null) return error("Blocked app on screen.");
        Bitmap small = Bitmap.createScaledBitmap(full,
                Math.round(full.getWidth() * scale()), Math.round(full.getHeight() * scale()), true);
        ByteArrayOutputStream jpeg = new ByteArrayOutputStream();
        small.compress(Bitmap.CompressFormat.JPEG, 70, jpeg);
        return new JSONObject().put("image", Base64.encodeToString(jpeg.toByteArray(), Base64.NO_WRAP))
                .put("width", small.getWidth()).put("height", small.getHeight());
    }

    private JSONObject readScreen() throws Exception {
        StringBuilder out = new StringBuilder();
        describe(getRootInActiveWindow(), out, scale());
        return text(out.length() == 0 ? "Nothing readable on screen." : out.toString());
    }

    private void describe(AccessibilityNodeInfo node, StringBuilder out, float scale) {
        if (node == null || out.length() > 20000) return;
        if (node.isVisibleToUser()) {
            CharSequence label = node.getText() != null ? node.getText() : node.getContentDescription();
            if (node.isPassword()) label = "(password field)";
            if (label != null || node.isClickable() || node.isEditable()) {
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                out.append(node.isEditable() ? "input " : node.isClickable() ? "button " : "text ")
                        .append('"').append(label == null ? "" : label).append("\" at ")
                        .append(Math.round(r.centerX() * scale)).append(',')
                        .append(Math.round(r.centerY() * scale)).append('\n');
            }
        }
        for (int i = 0; i < node.getChildCount(); i++) describe(node.getChild(i), out, scale);
    }

    private JSONObject gesture(int x1, int y1, int x2, int y2, int ms, boolean twoFingers) throws Exception {
        float s = scale();
        GestureDescription.Builder builder = new GestureDescription.Builder();
        builder.addStroke(stroke(x1 / s, y1 / s, x2 / s, y2 / s, ms));
        if (twoFingers) builder.addStroke(stroke(x1 / s + 80, y1 / s, x2 / s + 80, y2 / s, ms));
        GestureDescription gesture = builder.build();
        CompletableFuture<Boolean> done = new CompletableFuture<>();
        boolean sent = dispatchGesture(gesture, new GestureResultCallback() {
            @Override
            public void onCompleted(GestureDescription g) {
                done.complete(true);
            }

            @Override
            public void onCancelled(GestureDescription g) {
                done.complete(false);
            }
        }, main);
        return sent && done.get(10, TimeUnit.SECONDS) ? text("done") : error("Gesture failed.");
    }

    private static GestureDescription.StrokeDescription stroke(float x1, float y1, float x2, float y2, int ms) {
        Path path = new Path();
        path.moveTo(x1, y1);
        if (x1 != x2 || y1 != y2) path.lineTo(x2, y2);
        return new GestureDescription.StrokeDescription(path, 0, ms);
    }

    private JSONObject wakeScreen() throws Exception {
        @SuppressWarnings("deprecation")
        PowerManager.WakeLock wake = getSystemService(PowerManager.class).newWakeLock(
                PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "phonecontrol:wake");
        wake.acquire(3000);
        return text("screen on");
    }

    private JSONObject tapText(String wanted) throws Exception {
        for (AccessibilityWindowInfo window : getWindows()) {
            AccessibilityNodeInfo root = window.getRoot();
            if (root == null) continue;
            List<AccessibilityNodeInfo> found = root.findAccessibilityNodeInfosByText(wanted);
            for (AccessibilityNodeInfo node : found) {
                if (!node.isVisibleToUser()) continue;
                for (AccessibilityNodeInfo n = node; n != null; n = n.getParent()) {
                    if (n.isClickable() && n.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return text("tapped");
                }
                Rect r = new Rect();
                node.getBoundsInScreen(r);
                float s = scale();
                return gesture(Math.round(r.centerX() * s), Math.round(r.centerY() * s),
                        Math.round(r.centerX() * s), Math.round(r.centerY() * s), 60, false);
            }
        }
        return error("No visible element with text \"" + wanted + "\". Use read_screen.");
    }

    private JSONObject scroll(String direction) throws Exception {
        Point size = screenSize();
        float s = scale();
        int x = Math.round(size.x * s / 2), top = Math.round(size.y * s * 0.3f), bottom = Math.round(size.y * s * 0.7f);
        switch (direction) {
            case "down": return gesture(x, bottom, x, top, 400, false);   // finger moves up, content moves up
            case "up": return gesture(x, top, x, bottom, 400, false);
            default: return error("direction must be up or down");
        }
    }

    private JSONObject pressEnter() throws Exception {
        AccessibilityNodeInfo input = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (input == null) return error("No input box is focused.");
        if (Build.VERSION.SDK_INT < 30) return error("Enter key needs Android 11+.");
        return input.performAction(AccessibilityNodeInfo.AccessibilityAction.ACTION_IME_ENTER.getId())
                ? text("done") : error("Enter not accepted.");
    }

    private JSONObject typeText(String value) throws Exception {
        AccessibilityNodeInfo input = findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (input == null) return error("No input box is focused. Tap one first.");
        if (input.isPassword()) return error("Typing into password fields is blocked.");
        Bundle args = new Bundle();
        args.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value);
        return input.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                ? text("typed") : error("This box does not accept typing.");
    }

    private JSONObject press(String button) throws Exception {
        int action;
        switch (button) {
            case "back": action = GLOBAL_ACTION_BACK; break;
            case "home": action = GLOBAL_ACTION_HOME; break;
            case "recents": action = GLOBAL_ACTION_RECENTS; break;
            case "notifications": action = GLOBAL_ACTION_NOTIFICATIONS; break;
            default: return error("Unknown button.");
        }
        return performGlobalAction(action) ? text("done") : error("Could not press " + button);
    }

    private List<ResolveInfo> launchable() {
        Intent intent = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        return getPackageManager().queryIntentActivities(intent, 0);
    }

    private JSONObject listApps() throws Exception {
        StringBuilder out = new StringBuilder();
        PackageManager pm = getPackageManager();
        for (ResolveInfo app : launchable()) {
            String name = app.activityInfo.packageName;
            String label = String.valueOf(app.loadLabel(pm));
            if (!Blocklist.blocks(name, label)) out.append(label).append(" = ").append(name).append('\n');
        }
        return text(out.toString());
    }

    private JSONObject openApp(String wanted) throws Exception {
        String found = null;
        for (ResolveInfo app : launchable()) {
            String name = app.activityInfo.packageName;
            if (name.equalsIgnoreCase(wanted) || label(name).equalsIgnoreCase(wanted)) {
                found = name;
                break;
            }
        }
        if (found == null) return error("App not found. Use list_apps.");
        if (found.equals(getPackageName()) || Blocklist.blocks(found, label(found))) return error("That app is blocked.");
        Intent intent = getPackageManager().getLaunchIntentForPackage(found);
        if (intent == null) return error("That app cannot be opened.");
        startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return text("opened " + label(found));
    }
}
