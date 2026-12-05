package com.jarvis.assistant;

import android.Manifest;
import android.app.NotificationManager;
import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.media.AudioManager;
import android.net.Uri;
import android.os.Build;
import android.provider.ContactsContract;
import android.provider.Settings;
import android.telephony.SmsManager;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The phone-control actions that do not need the accessibility tree: calls,
 * texts, web links, device settings, media keys and notifications.
 *
 * <p>Every method reports what actually happened in the observation the model
 * reads, and never throws. Permission failures name the missing switch instead
 * of pretending the action worked.</p>
 */
final class DeviceControl {

    private static final String TAG = "JarvisDevice";
    private static final int MAX_NOTIFICATIONS = 12;

    private static final String[] TYPES = {
            "open_url",
            "call_contact",
            "send_sms",
            "set_setting",
            "media_control",
            "read_notifications",
            "dismiss_notifications",
            "flashlight"
    };

    private DeviceControl() {
    }

    static boolean handles(String type) {
        if (type == null) return false;
        for (String candidate : TYPES) {
            if (candidate.equals(type)) return true;
        }
        return false;
    }

    /** Runs one action; always returns the populated observation. */
    static JSONObject execute(Context context, JSONObject action, JSONObject observation) {
        String type = action == null ? "" : action.optString("type", "");
        try {
            if ("open_url".equals(type)) return openUrl(context, action, observation);
            if ("call_contact".equals(type)) return call(context, action, observation);
            if ("send_sms".equals(type)) return sendSms(context, action, observation);
            if ("set_setting".equals(type)) return setSetting(context, action, observation);
            if ("media_control".equals(type)) return media(context, action, observation);
            if ("read_notifications".equals(type)) return readNotifications(context, observation);
            if ("dismiss_notifications".equals(type)) return dismissNotifications(context, observation);
            if ("flashlight".equals(type)) return torch(context, action.optString("value", "on"), observation);

            observation.put("ok", false);
            observation.put("result", "unknown action");
            return observation;
        } catch (Throwable error) {
            try {
                observation.put("ok", false);
                observation.put("result", String.valueOf(error.getMessage()));
            } catch (Throwable ignored) {
                /* nothing else to report */
            }
            return observation;
        }
    }

    /* ---------------- links ---------------- */

    private static JSONObject openUrl(Context context, JSONObject action, JSONObject observation) throws Exception {
        String raw = action.optString("url", action.optString("link", "")).trim();
        if (raw.length() == 0) {
            observation.put("ok", false);
            observation.put("result", "no address to open");
            return observation;
        }

        String lower = raw.toLowerCase(Locale.UK);
        if (!lower.startsWith("http://") && !lower.startsWith("https://")
                && !lower.startsWith("geo:") && !lower.startsWith("tel:")
                && !lower.startsWith("mailto:") && !lower.contains("://")) {
            raw = "https://" + raw;
        }

        Intent intent = new Intent(Intent.ACTION_VIEW, Uri.parse(raw));
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        if (launch(context, intent)) {
            observation.put("ok", true);
            observation.put("result", "opened " + raw);
        } else {
            observation.put("ok", false);
            observation.put("result", "no app can open " + raw);
        }
        return observation;
    }

    /* ---------------- phone & messages ---------------- */

    private static JSONObject call(Context context, JSONObject action, JSONObject observation) throws Exception {
        String number = action.optString("number", "").trim();
        String name = action.optString("name", action.optString("contact", "")).trim();
        boolean fromContact = false;

        if (number.length() == 0) {
            if (name.length() == 0) {
                observation.put("ok", false);
                observation.put("result", "no name or number to call");
                return observation;
            }
            number = lookupNumber(context, name);
            fromContact = number != null;
        }

        if (number == null || number.trim().length() == 0) {
            observation.put("ok", false);
            observation.put("result", "no contact called " + name + " with a phone number");
            return observation;
        }

        /* Strip separators the dialer dislikes; keep a leading + and digits. */
        String dialable = normaliseNumber(number);
        boolean canCall = has(context, Manifest.permission.CALL_PHONE);
        Uri uri = Uri.parse("tel:" + Uri.encode(dialable));

        Intent intent = new Intent(canCall ? Intent.ACTION_CALL : Intent.ACTION_DIAL, uri);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean launched = launch(context, intent);

        if (!launched) {
            observation.put("ok", false);
            observation.put("result", "the dialer is unavailable");
            return observation;
        }

        String label = name.length() > 0 ? name : dialable;
        observation.put("ok", true);
        observation.put(
                "result",
                canCall
                        ? "calling " + label + (fromContact ? " (" + dialable + ")" : "")
                        : "opened the dialer for " + label + "; the CALL_PHONE permission is missing so it was not placed");
        return observation;
    }

    private static JSONObject sendSms(Context context, JSONObject action, JSONObject observation) throws Exception {
        String to = action.optString("to", action.optString("number", action.optString("name", ""))).trim();
        String message = action.optString("message", action.optString("text", "")).trim();

        if (to.length() == 0 || message.length() == 0) {
            observation.put("ok", false);
            observation.put("result", "a recipient and a message are required");
            return observation;
        }

        String number = normaliseNumber(to);
        if (!looksLikeNumber(number)) {
            String looked = lookupNumber(context, to);
            if (looked == null) {
                observation.put("ok", false);
                observation.put("result", "no contact called " + to + " with a phone number");
                return observation;
            }
            number = normaliseNumber(looked);
        }

        if (!has(context, Manifest.permission.SEND_SMS)) {
            /* No permission: hand the message to the user's own messaging app. */
            Intent compose = new Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:" + Uri.encode(number)));
            compose.putExtra("sms_body", message);
            compose.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            boolean opened = launch(context, compose);
            observation.put("ok", false);
            observation.put(
                    "result",
                    opened
                            ? "the SMS permission is missing, so the message was composed in the messaging app for Sir to send"
                            : "the SMS permission is missing and no messaging app could be opened");
            return observation;
        }

        try {
            SmsManager manager = smsManager(context);
            ArrayList<String> parts = manager.divideMessage(message);
            if (parts.size() > 1) {
                manager.sendMultipartTextMessage(number, null, parts, null, null);
            } else {
                manager.sendTextMessage(number, null, message, null, null);
            }
            observation.put("ok", true);
            observation.put("result", "text sent to " + to + " (" + number + ")");
        } catch (SecurityException error) {
            observation.put("ok", false);
            observation.put("result", "the system refused the message: " + error.getMessage());
        }
        return observation;
    }

    private static SmsManager smsManager(Context context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            SmsManager manager = context.getSystemService(SmsManager.class);
            if (manager != null) return manager;
        }
        return SmsManager.getDefault();
    }

    /**
     * Look up the first phone number for a contact name. Prefers an exact display
     * name match, then a prefix, then a contains match.
     */
    private static String lookupNumber(Context context, String name) {
        if (!has(context, Manifest.permission.READ_CONTACTS)) return null;
        String wanted = name.trim();
        if (wanted.length() == 0) return null;

        String[] projection = {
                ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                ContactsContract.CommonDataKinds.Phone.NUMBER
        };
        String selection = ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " LIKE ?";
        String[] args = { "%" + wanted + "%" };

        Cursor cursor = null;
        try {
            ContentResolver resolver = context.getContentResolver();
            cursor = resolver.query(
                    ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                    projection,
                    selection,
                    args,
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME + " ASC");

            if (cursor == null) return null;
            String best = null;
            int bestScore = 0;
            int nameIndex = cursor.getColumnIndex(projection[0]);
            int numberIndex = cursor.getColumnIndex(projection[1]);
            while (cursor.moveToNext() && bestScore < 100) {
                String display = nameIndex >= 0 ? safe(cursor.getString(nameIndex)) : "";
                String number = numberIndex >= 0 ? safe(cursor.getString(numberIndex)) : "";
                if (number.length() == 0) continue;

                String lowerDisplay = display.toLowerCase(Locale.UK);
                String lowerWanted = wanted.toLowerCase(Locale.UK);
                int score = 0;
                if (lowerDisplay.equals(lowerWanted)) score = 100;
                else if (lowerDisplay.startsWith(lowerWanted)) score = 80;
                else if (lowerDisplay.contains(lowerWanted)) score = 60;
                if (score > bestScore) {
                    bestScore = score;
                    best = number;
                }
            }
            return best;
        } catch (Throwable error) {
            Log.d(TAG, "contact lookup failed: " + error.getMessage());
            return null;
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Throwable ignored) {
                    /* already closed */
                }
            }
        }
    }

    /* ---------------- settings ---------------- */

    private static JSONObject setSetting(Context context, JSONObject action, JSONObject observation) throws Exception {
        String setting = action.optString("setting", "").trim().toLowerCase(Locale.UK);
        String value = action.optString("value", action.optString("state", "")).trim();
        if (setting.length() == 0) {
            observation.put("ok", false);
            observation.put("result", "no setting named");
            return observation;
        }

        if ("flashlight".equals(setting) || "torch".equals(setting)) {
            return torch(context, value, observation);
        }

        if ("brightness".equals(setting) || "screen_brightness".equals(setting)) {
            if (!canWriteSettings(context)) {
                openWriteSettings(context);
                observation.put("ok", false);
                observation.put("result", "the WRITE_SETTINGS switch is off; the settings screen was opened for Sir");
                return observation;
            }
            int percent = percent(value, 60);
            int brightness = Math.round(percent * 255f / 100f);
            Settings.System.putInt(context.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, brightness);
            Settings.System.putInt(
                    context.getContentResolver(),
                    Settings.System.SCREEN_BRIGHTNESS_MODE,
                    Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL);
            observation.put("ok", true);
            observation.put("result", "brightness set to " + percent + "%");
            return observation;
        }

        if ("screen_timeout".equals(setting) || "timeout".equals(setting)) {
            if (!canWriteSettings(context)) {
                openWriteSettings(context);
                observation.put("ok", false);
                observation.put("result", "the WRITE_SETTINGS switch is off; the settings screen was opened for Sir");
                return observation;
            }
            int seconds = Math.max(15, parseInt(value, 30));
            Settings.System.putInt(
                    context.getContentResolver(),
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    seconds * 1000);
            observation.put("ok", true);
            observation.put("result", "screen timeout set to " + seconds + " seconds");
            return observation;
        }

        if ("volume".equals(setting) || "media_volume".equals(setting)) {
            AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (audio == null) {
                observation.put("ok", false);
                observation.put("result", "no audio service");
                return observation;
            }
            int maximum = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
            int target;
            String lower = value.toLowerCase(Locale.UK);
            if (lower.equals("max") || lower.equals("maximum")) target = maximum;
            else if (lower.equals("mute") || lower.equals("off")) target = 0;
            else target = Math.round(percent(value, 50) * maximum / 100f);
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, Math.max(0, Math.min(maximum, target)), 0);
            observation.put("ok", true);
            observation.put("result", "media volume set to " + Math.round(target * 100f / maximum) + "%");
            return observation;
        }

        if ("ringer".equals(setting) || "silent".equals(setting) || "vibrate".equals(setting)) {
            AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
            if (audio == null) {
                observation.put("ok", false);
                observation.put("result", "no audio service");
                return observation;
            }
            String mode = value.length() == 0 ? setting : value;
            String lower = mode.toLowerCase(Locale.UK);
            int target;
            if (lower.contains("silent") || lower.equals("off") || lower.equals("mute")) {
                target = AudioManager.RINGER_MODE_SILENT;
            } else if (lower.contains("vibrate")) {
                target = AudioManager.RINGER_MODE_VIBRATE;
            } else {
                target = AudioManager.RINGER_MODE_NORMAL;
            }
            try {
                audio.setRingerMode(target);
            } catch (SecurityException error) {
                openDndSettings(context);
                observation.put("ok", false);
                observation.put("result", "silent mode needs the Do Not Disturb access switch; it was opened for Sir");
                return observation;
            }
            observation.put("ok", true);
            observation.put(
                    "result",
                    target == AudioManager.RINGER_MODE_SILENT
                            ? "phone is silent"
                            : target == AudioManager.RINGER_MODE_VIBRATE ? "phone is on vibrate" : "ringer is on");
            return observation;
        }

        if ("dnd".equals(setting) || "do_not_disturb".equals(setting)) {
            NotificationManager manager =
                    (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) {
                observation.put("ok", false);
                observation.put("result", "no notification service");
                return observation;
            }
            boolean on = truthy(value);
            try {
                manager.setInterruptionFilter(
                        on
                                ? NotificationManager.INTERRUPTION_FILTER_PRIORITY
                                : NotificationManager.INTERRUPTION_FILTER_ALL);
            } catch (SecurityException error) {
                openDndSettings(context);
                observation.put("ok", false);
                observation.put("result", "Do Not Disturb access is off; the switch was opened for Sir");
                return observation;
            }
            observation.put("ok", true);
            observation.put("result", on ? "Do Not Disturb is on" : "Do Not Disturb is off");
            return observation;
        }

        if ("wifi".equals(setting) || "bluetooth".equals(setting) || "airplane".equals(setting)
                || "location".equals(setting)) {
            return openPanel(context, setting, observation);
        }

        observation.put("ok", false);
        observation.put("result", "I cannot change " + setting + " on this Android version");
        return observation;
    }

    private static JSONObject openPanel(Context context, String setting, JSONObject observation) throws Exception {
        Intent intent = null;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if ("wifi".equals(setting)) intent = new Intent(Settings.Panel.ACTION_WIFI);
            else if ("bluetooth".equals(setting)) intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            else if ("airplane".equals(setting)) intent = new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS);
            else if ("location".equals(setting)) intent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        }
        if (intent == null) {
            if ("wifi".equals(setting)) intent = new Intent(Settings.ACTION_WIFI_SETTINGS);
            else if ("bluetooth".equals(setting)) intent = new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            else if ("airplane".equals(setting)) intent = new Intent(Settings.ACTION_AIRPLANE_MODE_SETTINGS);
            else intent = new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS);
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean opened = launch(context, intent);
        observation.put("ok", opened);
        observation.put(
                "result",
                opened
                        ? "opened the " + setting + " panel; Android does not allow apps to toggle it silently"
                        : "the " + setting + " panel could not be opened");
        return observation;
    }

    private static JSONObject torch(Context context, String value, JSONObject observation) throws Exception {
        boolean on = truthy(value);
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            observation.put("ok", false);
            observation.put("result", "the torch needs Android 6 or newer");
            return observation;
        }
        CameraManager manager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
        if (manager == null) {
            observation.put("ok", false);
            observation.put("result", "no camera service");
            return observation;
        }
        String cameraId = null;
        try {
            for (String id : manager.getCameraIdList()) {
                CameraCharacteristics characteristics = manager.getCameraCharacteristics(id);
                Boolean flash = characteristics.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer facing = characteristics.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(flash)) {
                    if (facing != null && facing == CameraCharacteristics.LENS_FACING_BACK) {
                        cameraId = id;
                        break;
                    }
                    if (cameraId == null) cameraId = id;
                }
            }
        } catch (Throwable error) {
            observation.put("ok", false);
            observation.put("result", "cannot read the camera list: " + error.getMessage());
            return observation;
        }
        if (cameraId == null) {
            observation.put("ok", false);
            observation.put("result", "this phone has no flash");
            return observation;
        }
        try {
            manager.setTorchMode(cameraId, on);
            observation.put("ok", true);
            observation.put("result", on ? "torch on" : "torch off");
        } catch (Throwable error) {
            observation.put("ok", false);
            observation.put("result", "the torch was refused: " + error.getMessage());
        }
        return observation;
    }

    /* ---------------- media ---------------- */

    private static JSONObject media(Context context, JSONObject action, JSONObject observation) throws Exception {
        String command = action.optString("action", "toggle").trim().toLowerCase(Locale.UK);
        AudioManager audio = (AudioManager) context.getSystemService(Context.AUDIO_SERVICE);
        if (audio == null) {
            observation.put("ok", false);
            observation.put("result", "no audio service");
            return observation;
        }

        int keyCode;
        if ("play".equals(command)) keyCode = KeyEvent.KEYCODE_MEDIA_PLAY;
        else if ("pause".equals(command)) keyCode = KeyEvent.KEYCODE_MEDIA_PAUSE;
        else if ("next".equals(command)) keyCode = KeyEvent.KEYCODE_MEDIA_NEXT;
        else if ("previous".equals(command) || "prev".equals(command)) keyCode = KeyEvent.KEYCODE_MEDIA_PREVIOUS;
        else if ("stop".equals(command)) keyCode = KeyEvent.KEYCODE_MEDIA_STOP;
        else keyCode = KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE;

        try {
            long now = android.os.SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0));
            observation.put("ok", true);
            observation.put("result", "media " + command + " sent");
        } catch (Throwable error) {
            observation.put("ok", false);
            observation.put("result", "the media key was refused: " + error.getMessage());
        }
        return observation;
    }

    /* ---------------- notifications ---------------- */

    private static JSONObject readNotifications(Context context, JSONObject observation) throws Exception {
        if (!JarvisNotificationService.isEnabled(context)) {
            JarvisNotificationService.openSettings(context);
            observation.put("ok", false);
            observation.put("result", "notification access is off; the switch was opened for Sir");
            return observation;
        }

        String text = JarvisNotificationService.read(MAX_NOTIFICATIONS);
        if ("__not-enabled__".equals(text)) {
            observation.put("ok", false);
            observation.put("result", "notification access is off");
            return observation;
        }
        observation.put("ok", true);
        observation.put("result", text.length() == 0 ? "there are no notifications on the phone" : text);
        return observation;
    }

    private static JSONObject dismissNotifications(Context context, JSONObject observation) throws Exception {
        if (!JarvisNotificationService.isEnabled(context)) {
            JarvisNotificationService.openSettings(context);
            observation.put("ok", false);
            observation.put("result", "notification access is off; the switch was opened for Sir");
            return observation;
        }
        boolean cleared = JarvisNotificationService.dismissAll();
        observation.put("ok", cleared);
        observation.put("result", cleared ? "notifications cleared" : "the phone refused to clear notifications");
        return observation;
    }

    /* ---------------- helpers ---------------- */

    private static boolean launch(Context context, Intent intent) {
        try {
            context.startActivity(intent);
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "cannot start " + intent, error);
            return false;
        }
    }

    private static boolean has(Context context, String permission) {
        return androidx.core.content.ContextCompat.checkSelfPermission(context, permission)
                == PackageManager.PERMISSION_GRANTED;
    }

    private static boolean canWriteSettings(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        try {
            return Settings.System.canWrite(context);
        } catch (Throwable error) {
            return false;
        }
    }

    static void openWriteSettings(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,
                    Uri.parse("package:" + context.getPackageName()));
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "write settings screen unavailable", error);
        }
    }

    private static void openDndSettings(Context context) {
        try {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "DND settings unavailable", error);
        }
    }

    private static String normaliseNumber(String value) {
        String raw = value == null ? "" : value.trim();
        StringBuilder out = new StringBuilder();
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (Character.isDigit(c)) out.append(c);
            else if (c == '+' && out.length() == 0) out.append(c);
            else if (c == '*' || c == '#') out.append(c);
        }
        return out.length() == 0 ? raw : out.toString();
    }

    private static boolean looksLikeNumber(String value) {
        String digits = normaliseNumber(value).replace("+", "");
        return digits.length() >= 3 && digits.matches("[0-9*#]+");
    }

    private static boolean truthy(String value) {
        String lower = value == null ? "" : value.trim().toLowerCase(Locale.UK);
        return !("off".equals(lower) || "false".equals(lower) || "0".equals(lower) || "no".equals(lower) || "disable".equals(lower));
    }

    private static int percent(String value, int fallback) {
        String digits = String.valueOf(value == null ? "" : value).replaceAll("[^0-9]", "");
        if (digits.length() == 0) return fallback;
        try {
            return Math.max(0, Math.min(100, Integer.parseInt(digits)));
        } catch (Throwable error) {
            return fallback;
        }
    }

    private static int parseInt(String value, int fallback) {
        try {
            return Integer.parseInt(String.valueOf(value == null ? "" : value).replaceAll("[^0-9]", ""));
        } catch (Throwable error) {
            return fallback;
        }
    }

    private static String safe(String value) {
        return value == null ? "" : value;
    }

    /** Kept for symmetry with the accessibility service's action router. */
    static List<String> types() {
        List<String> list = new ArrayList<>();
        for (String type : TYPES) list.add(type);
        return list;
    }
}
