package com.jarvis.assistant;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.service.notification.StatusBarNotification;
import android.util.Log;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * Reads the phone's notifications so Jarvis can answer "any messages?" and
 * clear the shade on request.
 *
 * <p>Android only binds a listener the user has explicitly enabled — the
 * manifest entry alone does nothing. {@link #isEnabled(Context)} and
 * {@link #openSettings(Context)} let the setup screen guide the user there.</p>
 */
public class JarvisNotificationService extends NotificationListenerService {

    private static final String TAG = "JarvisNotify";
    private static final int MAX_KEPT = 25;
    private static final int MAX_TEXT = 300;

    private static volatile JarvisNotificationService instance;
    private static volatile Context appContext;

    /** Newest first, refreshed by the system as notifications arrive. */
    private static final ArrayDeque<Entry> RECENT = new ArrayDeque<>();

    private static final class Entry {
        final String key;
        final String app;
        final String title;
        final String text;
        final long postedAt;

        Entry(String key, String app, String title, String text, long postedAt) {
            this.key = key;
            this.app = app;
            this.title = title;
            this.text = text;
            this.postedAt = postedAt;
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        appContext = getApplicationContext();
    }

    @Override
    public void onListenerConnected() {
        super.onListenerConnected();
        instance = this;
        refresh();
    }

    @Override
    public void onListenerDisconnected() {
        if (instance == this) instance = null;
        super.onListenerDisconnected();
    }

    @Override
    public void onDestroy() {
        if (instance == this) instance = null;
        super.onDestroy();
    }

    @Override
    public void onNotificationPosted(StatusBarNotification notification) {
        if (notification == null) return;
        remember(notification);
    }

    @Override
    public void onNotificationRemoved(StatusBarNotification notification) {
        if (notification == null) return;
        remove(notification.getKey());
    }

    /* ---------------- public surface used by DeviceControl ---------------- */

    static boolean isEnabled(Context context) {
        if (context == null) return false;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                NotificationManager manager =
                        (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
                if (manager != null) {
                    return manager.isNotificationListenerAccessGranted(
                            new ComponentName(context, JarvisNotificationService.class));
                }
            }
            String enabled = Settings.Secure.getString(
                    context.getContentResolver(), "enabled_notification_listeners");
            if (enabled == null) return false;
            String expected = new ComponentName(context, JarvisNotificationService.class)
                    .flattenToString().toLowerCase();
            String loose = new ComponentName(context, JarvisNotificationService.class)
                    .flattenToShortString().toLowerCase();
            String lower = enabled.toLowerCase();
            return lower.contains(expected) || lower.contains(loose) || lower.contains(context.getPackageName());
        } catch (Throwable error) {
            Log.w(TAG, "cannot read listener state", error);
            return false;
        }
    }

    static void openSettings(Context context) {
        if (context == null) return;
        try {
            Intent intent = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (Throwable error) {
            try {
                Intent fallback = new Intent(Settings.ACTION_SETTINGS);
                fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                context.startActivity(fallback);
            } catch (Throwable ignored) {
                Log.w(TAG, "notification settings unavailable", error);
            }
        }
    }

    /** Readable summary, newest first. Empty when the listener is not enabled. */
    static String read(int limit) {
        JarvisNotificationService current = instance;
        if (current != null) current.refresh();

        List<String> lines = new ArrayList<>();
        synchronized (RECENT) {
            Iterator<Entry> iterator = RECENT.iterator();
            while (iterator.hasNext() && lines.size() < Math.max(1, Math.min(limit, MAX_KEPT))) {
                Entry entry = iterator.next();
                StringBuilder line = new StringBuilder();
                line.append(entry.app).append(": ");
                if (entry.title.length() > 0) line.append(entry.title);
                if (entry.text.length() > 0) {
                    if (entry.title.length() > 0) line.append(" — ");
                    line.append(entry.text);
                }
                lines.add(line.toString().trim());
            }
        }

        if (lines.isEmpty()) {
            Context context = appContext;
            return context != null && isEnabled(context) ? "" : "__not-enabled__";
        }
        return join(lines);
    }

    static int count() {
        synchronized (RECENT) {
            return RECENT.size();
        }
    }

    static boolean dismissAll() {
        JarvisNotificationService current = instance;
        if (current == null) return false;
        try {
            current.cancelAllNotifications();
            synchronized (RECENT) {
                RECENT.clear();
            }
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "cannot clear notifications", error);
            return false;
        }
    }

    /* ---------------- bookkeeping ---------------- */

    private void refresh() {
        try {
            StatusBarNotification[] active = getActiveNotifications();
            if (active == null) return;
            for (StatusBarNotification notification : active) {
                remember(notification);
            }
        } catch (Throwable error) {
            Log.d(TAG, "active notifications unavailable: " + error.getMessage());
        }
    }

    private void remember(StatusBarNotification notification) {
        try {
            Notification posted = notification.getNotification();
            if (posted == null) return;
            Bundle extras = posted.extras;
            if (extras == null) return;

            CharSequence title = extras.getCharSequence(Notification.EXTRA_TITLE);
            CharSequence text = extras.getCharSequence(Notification.EXTRA_TEXT);
            if (text == null) text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT);
            if (text == null) text = extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT);

            String app = String.valueOf(notification.getPackageName());
            try {
                CharSequence label = getPackageManager()
                        .getApplicationLabel(getPackageManager().getApplicationInfo(app, 0));
                if (label != null && label.length() > 0) app = label.toString();
            } catch (Throwable ignored) {
                /* keep the package name */
            }

            Entry entry = new Entry(
                    String.valueOf(notification.getKey()),
                    trim(app, 60),
                    trim(title == null ? "" : title.toString(), MAX_TEXT),
                    trim(text == null ? "" : text.toString(), MAX_TEXT),
                    notification.getPostTime());

            synchronized (RECENT) {
                removeLocked(entry.key);
                RECENT.addFirst(entry);
                while (RECENT.size() > MAX_KEPT) RECENT.removeLast();
            }
        } catch (Throwable error) {
            Log.d(TAG, "cannot read a notification: " + error.getMessage());
        }
    }

    private static void remove(String key) {
        synchronized (RECENT) {
            removeLocked(key);
        }
    }

    private static void removeLocked(String key) {
        Iterator<Entry> iterator = RECENT.iterator();
        while (iterator.hasNext()) {
            if (iterator.next().key.equals(key)) {
                iterator.remove();
                return;
            }
        }
    }

    private static String trim(String value, int max) {
        String clean = value == null ? "" : value.replace('\n', ' ').replace('\r', ' ').trim();
        return clean.length() > max ? clean.substring(0, max) : clean;
    }

    private static String join(List<String> lines) {
        StringBuilder builder = new StringBuilder();
        for (String line : lines) {
            if (builder.length() > 0) builder.append('\n');
            builder.append(line);
        }
        return builder.toString();
    }
}
