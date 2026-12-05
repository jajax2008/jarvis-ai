package com.jarvis.assistant;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.MediaStore;
import android.provider.Settings;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Executes the device actions the brain asks for.
 *
 * <p>The Worker never touches the phone directly: it answers with a list of
 * structured actions ({@code open_app}, {@code navigate}, {@code tap_text},
 * {@code click_node}, {@code scroll}, {@code type_text}, {@code read_screen})
 * and {@link JarvisService} forwards each one here. The service is deliberately
 * stateless — only the live {@link AccessibilityService} instance is kept — so
 * the manifest registration plus {@code accessibility_service_config.xml} is
 * all the setup the user needs to redo after a reboot.</p>
 */
public class JarvisAccessibilityService extends AccessibilityService {

    private static final String TAG = "JarvisAccess";
    private static final int MAX_SCREEN_CHARS = 2600;

    private static volatile JarvisAccessibilityService instance;

    /** Spoken app names mapped to packages; everything else is label-matched. */
    private static final Map<String, String> KNOWN_APPS = new HashMap<>();

    static {
        KNOWN_APPS.put("youtube", "com.google.android.youtube");
        KNOWN_APPS.put("you tube", "com.google.android.youtube");
        KNOWN_APPS.put("tiktok", "com.zhiliaoapp.musically");
        KNOWN_APPS.put("tik tok", "com.zhiliaoapp.musically");
        KNOWN_APPS.put("settings", "com.android.settings");
        KNOWN_APPS.put("setting", "com.android.settings");
        KNOWN_APPS.put("chrome", "com.android.chrome");
        KNOWN_APPS.put("google", "com.google.android.googlequicksearchbox");
        KNOWN_APPS.put("gmail", "com.google.android.gm");
        KNOWN_APPS.put("maps", "com.google.android.apps.maps");
        KNOWN_APPS.put("whatsapp", "com.whatsapp");
        KNOWN_APPS.put("instagram", "com.instagram.android");
        KNOWN_APPS.put("spotify", "com.spotify.music");
        KNOWN_APPS.put("telegram", "org.telegram.messenger");
        KNOWN_APPS.put("facebook", "com.facebook.katana");
        KNOWN_APPS.put("messages", "com.google.android.apps.messaging");
        KNOWN_APPS.put("clock", "com.google.android.deskclock");
        KNOWN_APPS.put("calculator", "com.google.android.calculator");
        KNOWN_APPS.put("photos", "com.google.android.apps.photos");
        KNOWN_APPS.put("play store", "com.android.vending");
    }

    @Override
    protected void onServiceConnected() {
        super.onServiceConnected();
        instance = this;
        try {
            AccessibilityServiceInfo info = getServiceInfo();
            if (info != null) {
                info.flags |= AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
                        | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
                        | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS;
                setServiceInfo(info);
            }
        } catch (Throwable error) {
            Log.w(TAG, "service info unavailable", error);
        }
        Log.i(TAG, "accessibility connected");
    }

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        /* The service is pull-based: it reads the tree on demand. */
    }

    @Override
    public void onInterrupt() {
    }

    @Override
    public boolean onUnbind(Intent intent) {
        if (instance == this) instance = null;
        return super.onUnbind(intent);
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    static boolean isConnected() {
        return instance != null;
    }

    /** Settings check for the setup screen and MainActivity's prompt. */
    static boolean isEnabled(Context context) {
        try {
            AccessibilityManager manager =
                    (AccessibilityManager) context.getSystemService(Context.ACCESSIBILITY_SERVICE);
            if (manager == null) return false;
            List<AccessibilityServiceInfo> enabled =
                    manager.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK);
            String expected = new ComponentName(context, JarvisAccessibilityService.class).flattenToString();
            for (AccessibilityServiceInfo info : enabled) {
                if (info == null || info.getId() == null) continue;
                if (info.getId().equals(expected)) return true;
                if (info.getId().startsWith(context.getPackageName() + "/")) return true;
            }
        } catch (Throwable error) {
            Log.w(TAG, "cannot read accessibility state", error);
        }
        return false;
    }

    static void openSettings(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "accessibility settings unavailable", error);
        }
    }

    /* ---------------- action router ---------------- */

    /**
     * Runs one action from the brain and returns the observation the model sees.
     * Always returns a JSON object; never throws.
     */
    static JSONObject execute(Context context, JSONObject action) {
        JSONObject observation = new JSONObject();
        String type = action == null ? "" : action.optString("type", "");
        try {
            observation.put("action", type);
        } catch (Throwable ignored) {
            /* JSONObject never fails on a string put */
        }

        try {
            /* Calls, texts, links, settings, media and notifications do not need
               the accessibility tree; they live in their own native helper. */
            if (DeviceControl.handles(type)) {
                return DeviceControl.execute(context, action, observation);
            }
            if ("open_app".equals(type)) {
                return openApp(context, action, observation);
            }
            if ("navigate".equals(type)) {
                return navigate(action, observation);
            }
            if ("tap_text".equals(type) || "click_node".equals(type)) {
                return tapText(action, observation);
            }
            if ("scroll".equals(type)) {
                return scroll(action, observation);
            }
            if ("type_text".equals(type)) {
                return typeText(action, observation);
            }
            if ("read_screen".equals(type)) {
                return readScreen(observation);
            }
            observation.put("ok", false);
            observation.put("result", "unknown action");
        } catch (Throwable error) {
            try {
                observation.put("ok", false);
                observation.put("result", String.valueOf(error.getMessage()));
            } catch (Throwable ignored) {
                /* nothing else to report */
            }
        }
        return observation;
    }

    private static JSONObject openApp(Context context, JSONObject action, JSONObject observation) throws Exception {
        String spoken = action.optString("app", "").trim();
        if (spoken.length() == 0) {
            observation.put("ok", false);
            observation.put("result", "no app name");
            return observation;
        }

        String key = normalise(spoken);
        String pkg = KNOWN_APPS.get(key);

        if ("camera".equals(key) || "camera app".equals(key)) {
            Intent camera = new Intent(MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA);
            camera.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (start(context, camera)) {
                observation.put("ok", true);
                observation.put("result", "camera opened");
                return observation;
            }
        }

        if (pkg == null) pkg = resolvePackage(context, key);

        if (pkg != null) {
            PackageManager pm = context.getPackageManager();
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch == null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                launch = pm.getLeanbackLaunchIntentForPackage(pkg);
            }
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                if (start(context, launch)) {
                    observation.put("ok", true);
                    observation.put("result", "opened " + spoken);
                    return observation;
                }
            }
        }

        /* Last resort: let the system resolve a VIEW intent by name. */
        try {
            Intent search = new Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/search?q=" + Uri.encode(spoken)));
            search.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (start(context, search)) {
                observation.put("ok", false);
                observation.put("result", "no installed app called " + spoken + "; opened a web search instead");
                return observation;
            }
        } catch (Throwable ignored) {
            /* report the failure below */
        }

        observation.put("ok", false);
        observation.put("result", "no installed app called " + spoken);
        return observation;
    }

    private static String resolvePackage(Context context, String key) {
        PackageManager pm = context.getPackageManager();
        Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        List<ResolveInfo> apps;
        try {
            apps = pm.queryIntentActivities(main, 0);
        } catch (Throwable error) {
            return null;
        }

        String best = null;
        int bestScore = 0;
        for (ResolveInfo info : apps) {
            if (info == null || info.activityInfo == null) continue;
            String label = normalise(String.valueOf(info.loadLabel(pm)));
            String pkg = info.activityInfo.packageName;
            int score = 0;
            if (label.equals(key)) score = 100;
            else if (label.startsWith(key)) score = 80;
            else if (label.contains(key)) score = 60;
            else if (key.length() > 3 && normalise(pkg).contains(key)) score = 40;
            if (score > bestScore) {
                bestScore = score;
                best = pkg;
            }
        }
        return best;
    }

    private static JSONObject navigate(JSONObject action, JSONObject observation) throws Exception {
        String direction = action.optString("action", "").trim().toUpperCase(Locale.UK);
        int global;
        if ("BACK".equals(direction)) global = GLOBAL_ACTION_BACK;
        else if ("HOME".equals(direction)) global = GLOBAL_ACTION_HOME;
        else if ("RECENTS".equals(direction)) global = GLOBAL_ACTION_RECENTS;
        else if ("NOTIFICATIONS".equals(direction)) global = GLOBAL_ACTION_NOTIFICATIONS;
        else if ("QUICK_SETTINGS".equals(direction)) global = GLOBAL_ACTION_QUICK_SETTINGS;
        else if ("LOCK_SCREEN".equals(direction)) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                boolean ok = perform(GLOBAL_ACTION_LOCK_SCREEN);
                observation.put("ok", ok);
                observation.put("result", ok ? "screen locked" : "lock screen refused");
                return observation;
            }
            observation.put("ok", false);
            observation.put("result", "locking needs Android 9 or newer");
            return observation;
        } else {
            observation.put("ok", false);
            observation.put("result", "unknown navigation action " + direction);
            return observation;
        }

        boolean ok = perform(global);
        observation.put("ok", ok);
        observation.put("result", ok ? direction.toLowerCase(Locale.UK) + " done" : "navigation refused");
        return observation;
    }

    private static JSONObject tapText(JSONObject action, JSONObject observation) throws Exception {
        String text = action.optString("text", "").trim();
        if (text.length() == 0) {
            observation.put("ok", false);
            observation.put("result", "no text to tap");
            return observation;
        }

        for (int attempt = 0; attempt < 4; attempt++) {
            AccessibilityNodeInfo root = root();
            AccessibilityNodeInfo node = findNode(root, text);
            if (node != null) {
                AccessibilityNodeInfo clickable = clickableAncestor(node);
                boolean ok = clickable != null && clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK);
                if (ok) {
                    observation.put("ok", true);
                    observation.put("result", "tapped " + text);
                    return observation;
                }
            }
            sleep(180);
        }

        observation.put("ok", false);
        observation.put("result", "could not find a control labelled " + text);
        return observation;
    }

    private static JSONObject scroll(JSONObject action, JSONObject observation) throws Exception {
        String direction = action.optString("direction", "DOWN").trim().toUpperCase(Locale.UK);
        AccessibilityNodeInfo root = root();
        AccessibilityNodeInfo target = root == null ? null : findScrollable(root);

        boolean forward = !"UP".equals(direction) && !"LEFT".equals(direction);
        if (target != null) {
            boolean ok = target.performAction(
                    forward ? AccessibilityNodeInfo.ACTION_SCROLL_FORWARD : AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD);
            if (ok) {
                observation.put("ok", true);
                observation.put("result", "scrolled " + direction.toLowerCase(Locale.UK));
                return observation;
            }
        }

        /* Fallback: a real swipe gesture across the middle of the display. */
        boolean ok = swipe(direction);
        observation.put("ok", ok);
        observation.put("result", ok ? "scrolled " + direction.toLowerCase(Locale.UK) : "nothing to scroll");
        return observation;
    }

    private static JSONObject typeText(JSONObject action, JSONObject observation) throws Exception {
        String text = action.optString("text", "");
        if (text.length() == 0) {
            observation.put("ok", false);
            observation.put("result", "no text to type");
            return observation;
        }

        AccessibilityNodeInfo root = root();
        AccessibilityNodeInfo field = root == null ? null : root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
        if (field == null && root != null) field = findEditable(root);

        if (field == null) {
            observation.put("ok", false);
            observation.put("result", "no text field is focused");
            return observation;
        }

        Bundle arguments = new Bundle();
        arguments.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
        boolean ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
        if (!ok && field.isFocusable()) {
            field.performAction(AccessibilityNodeInfo.ACTION_FOCUS);
            ok = field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments);
        }

        observation.put("ok", ok);
        observation.put("result", ok ? "typed into " + label(field) : "the field refused the text");
        return observation;
    }

    private static JSONObject readScreen(JSONObject observation) throws Exception {
        AccessibilityNodeInfo root = root();
        if (root == null) {
            observation.put("ok", false);
            observation.put("result", "no accessible window in front");
            return observation;
        }

        StringBuilder builder = new StringBuilder();
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;

        while (!queue.isEmpty() && builder.length() < MAX_SCREEN_CHARS && visited < 400) {
            AccessibilityNodeInfo node = queue.poll();
            visited++;
            if (node == null) continue;

            CharSequence text = node.getText();
            CharSequence description = node.getContentDescription();
            String line = text != null && text.length() > 0 ? text.toString() : (description != null ? description.toString() : "");
            line = line.replace('\n', ' ').trim();
            if (line.length() > 0 && builder.indexOf(line) < 0) {
                if (builder.length() > 0) builder.append('\n');
                builder.append(line);
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }

        String seen = builder.toString();
        if (seen.length() > MAX_SCREEN_CHARS) seen = seen.substring(0, MAX_SCREEN_CHARS);
        observation.put("ok", true);
        observation.put("result", seen.length() == 0 ? "the screen shows no readable text" : seen);
        return observation;
    }

    /* ---------------- node helpers ---------------- */

    private static AccessibilityNodeInfo root() {
        JarvisAccessibilityService current = instance;
        if (current == null) return null;
        try {
            return current.getRootInActiveWindow();
        } catch (Throwable error) {
            return null;
        }
    }

    private static boolean perform(int action) {
        JarvisAccessibilityService current = instance;
        if (current == null) return false;
        try {
            return current.performGlobalAction(action);
        } catch (Throwable error) {
            return false;
        }
    }

    private static boolean swipe(String direction) {
        JarvisAccessibilityService current = instance;
        if (current == null || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return false;
        try {
            DisplayMetrics metrics = current.getResources().getDisplayMetrics();
            float width = metrics.widthPixels;
            float height = metrics.heightPixels;
            float cx = width / 2f;
            float cy = height / 2f;
            float dx = 0f;
            float dy = 0f;

            if ("DOWN".equals(direction)) dy = -height * 0.32f;
            else if ("UP".equals(direction)) dy = height * 0.32f;
            else if ("LEFT".equals(direction)) dx = -width * 0.32f;
            else if ("RIGHT".equals(direction)) dx = width * 0.32f;

            android.graphics.Path path = new android.graphics.Path();
            path.moveTo(cx, cy);
            path.lineTo(cx + dx, cy + dy);

            android.accessibilityservice.GestureDescription stroke =
                    new android.accessibilityservice.GestureDescription.Builder()
                            .addStroke(new android.accessibilityservice.GestureDescription.StrokeDescription(path, 0, 280))
                            .build();
            return current.dispatchGesture(stroke, null, null);
        } catch (Throwable error) {
            return false;
        }
    }

    private static AccessibilityNodeInfo findNode(AccessibilityNodeInfo root, String text) {
        if (root == null) return null;
        String needle = text.toLowerCase(Locale.UK);

        try {
            List<AccessibilityNodeInfo> direct = root.findAccessibilityNodeInfosByText(text);
            if (direct != null) {
                for (AccessibilityNodeInfo node : direct) {
                    if (node != null && clickableAncestor(node) != null) return node;
                }
                if (!direct.isEmpty() && direct.get(0) != null) return direct.get(0);
            }
        } catch (Throwable ignored) {
            /* fall back to the manual walk */
        }

        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        AccessibilityNodeInfo containsMatch = null;
        int visited = 0;

        while (!queue.isEmpty() && visited < 400) {
            AccessibilityNodeInfo node = queue.poll();
            visited++;
            if (node == null) continue;

            String nodeText = node.getText() == null ? "" : node.getText().toString();
            String description = node.getContentDescription() == null ? "" : node.getContentDescription().toString();
            String haystack = (nodeText + " " + description).toLowerCase(Locale.UK).trim();

            if (haystack.length() > 0) {
                if (haystack.equals(needle)) return node;
                if (containsMatch == null && haystack.contains(needle)) containsMatch = node;
            }

            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }
        return containsMatch;
    }

    private static AccessibilityNodeInfo clickableAncestor(AccessibilityNodeInfo node) {
        AccessibilityNodeInfo current = node;
        for (int depth = 0; current != null && depth < 8; depth++) {
            if (current.isClickable()) return current;
            AccessibilityNodeInfo parent = current.getParent();
            if (parent == null) break;
            current = parent;
        }
        return null;
    }

    private static AccessibilityNodeInfo findScrollable(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 400) {
            AccessibilityNodeInfo node = queue.poll();
            visited++;
            if (node == null) continue;
            if (node.isScrollable()) return node;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }
        return null;
    }

    private static AccessibilityNodeInfo findEditable(AccessibilityNodeInfo root) {
        ArrayDeque<AccessibilityNodeInfo> queue = new ArrayDeque<>();
        queue.add(root);
        int visited = 0;
        while (!queue.isEmpty() && visited < 400) {
            AccessibilityNodeInfo node = queue.poll();
            visited++;
            if (node == null) continue;
            CharSequence className = node.getClassName();
            if (className != null && className.toString().contains("EditText")) return node;
            for (int i = 0; i < node.getChildCount(); i++) {
                AccessibilityNodeInfo child = node.getChild(i);
                if (child != null) queue.add(child);
            }
        }
        return null;
    }

    private static String label(AccessibilityNodeInfo node) {
        if (node == null) return "the field";
        CharSequence description = node.getContentDescription();
        if (description != null && description.length() > 0) return description.toString();
        CharSequence text = node.getText();
        if (text != null && text.length() > 0) return text.toString();
        return "the field";
    }

    private static boolean start(Context context, Intent intent) {
        try {
            context.startActivity(intent);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "cannot start " + intent, error);
            return false;
        }
    }

    private static String normalise(String value) {
        return String.valueOf(value == null ? "" : value)
                .toLowerCase(Locale.UK)
                .replaceAll("[^a-z0-9 ]+", " ")
                .replaceAll("\\s+", " ")
                .trim();
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }
}
