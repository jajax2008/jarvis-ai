package com.jarvis.assistant;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import java.util.Locale;

/**
 * J.A.R.V.I.S. standby service.
 *
 * <p>Owns the microphone whenever the page is not: the "Jarvis" wake word while
 * the screen is on, the double-snap detector while the screen is off, and a
 * single command turn when the UI asks for one. Exactly one of those is allowed
 * to hold the microphone at a time, which is what fixes the Android mic
 * exclusivity deadlock between {@code getUserMedia} and {@code SpeechRecognition}.</p>
 *
 * <p>It holds a partial wake lock so Doze does not silence the listener, keeps a
 * low priority foreground notification so it is never killed, and wakes the
 * screen and launches {@link MainActivity} when a trigger fires with the display
 * off.</p>
 */
public class JarvisService extends Service {

    private static final String TAG = "JarvisService";
    private static final String CHANNEL_ID = "jarvis_standby";
    private static final int NOTIFICATION_ID = 42;
    private static final long FULL_WAKE_TIMEOUT_MS = 15000L;
    private static final long WAKE_THROTTLE_MS = 2500L;

    public static final String ACTION_START = "com.jarvis.assistant.action.START";
    public static final String ACTION_STOP = "com.jarvis.assistant.action.STOP";
    public static final String ACTION_UI_ACTIVE = "com.jarvis.assistant.action.UI_ACTIVE";
    public static final String ACTION_UI_IDLE = "com.jarvis.assistant.action.UI_IDLE";
    public static final String ACTION_SESSION_START = "com.jarvis.assistant.action.SESSION_START";
    public static final String ACTION_SESSION_END = "com.jarvis.assistant.action.SESSION_END";
    public static final String ACTION_COMMAND_START = "com.jarvis.assistant.action.COMMAND_START";
    public static final String ACTION_COMMAND_STOP = "com.jarvis.assistant.action.COMMAND_STOP";
    public static final String EXTRA_WAKE = "com.jarvis.assistant.extra.WAKE";

    /** Bridge back into the WebView, implemented by {@link MainActivity}. */
    public interface Deliverer {
        void onWakeDetected();

        void onCommandText(String text);

        void onCommandError(String code);
    }

    private static volatile Deliverer deliverer;

    public static void setDeliverer(Deliverer target) {
        deliverer = target;
    }

    public static void clearDeliverer(Deliverer target) {
        if (deliverer == target) deliverer = null;
    }

    /** Fire-and-forget control message that survives the app being backgrounded. */
    public static void send(Context context, String action) {
        if (context == null || action == null) return;
        Intent intent = new Intent(context, JarvisService.class);
        intent.setAction(action);
        try {
            ContextCompat.startForegroundService(context, intent);
        } catch (Throwable error) {
            Log.w(TAG, "could not deliver " + action, error);
        }
    }

    private final Handler handler = new Handler(Looper.getMainLooper());

    private NotificationManager notificationManager;
    private PowerManager powerManager;
    private PowerManager.WakeLock partialWakeLock;
    private PowerManager.WakeLock fullWakeLock;

    private SnapDetector snapDetector;
    private SpeechListener keywordListener;
    private SpeechListener commandListener;

    private boolean sessionActive;
    private boolean commandActive;
    private boolean commandHeard;
    private boolean screenReceiverRegistered;
    private long lastWakeAt;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            applyMode();
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        createChannel();
        acquirePartialWakeLock();
        registerScreenReceiver();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_START;

        if (!goForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_UI_ACTIVE.equals(action)) {
            releaseFullWakeLock();
        } else if (ACTION_SESSION_START.equals(action)) {
            sessionActive = true;
        } else if (ACTION_SESSION_END.equals(action)) {
            sessionActive = false;
        } else if (ACTION_COMMAND_START.equals(action)) {
            startCommandSession();
        } else if (ACTION_COMMAND_STOP.equals(action)) {
            stopCommandSession();
        }

        applyMode();
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        stopWakeListeners();
        stopCommandSession();
        releaseFullWakeLock();
        releasePartialWakeLock();
        if (screenReceiverRegistered) {
            try {
                unregisterReceiver(screenReceiver);
            } catch (Throwable ignored) {
                /* never registered */
            }
            screenReceiverRegistered = false;
        }
        deliverer = null;
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ---------------- microphone ownership ---------------- */

    /**
     * Pick the single microphone owner: a command session wins, then the wake
     * word while the screen is on, then the snap detector while it is off.
     */
    private void applyMode() {
        if (sessionActive || commandActive) {
            stopWakeListeners();
            return;
        }
        if (isScreenOn()) {
            stopSnapDetector();
            startKeywordListener();
        } else {
            stopKeywordListener();
            startSnapDetector();
        }
    }

    private boolean isScreenOn() {
        try {
            return powerManager == null || powerManager.isInteractive();
        } catch (Throwable error) {
            return true;
        }
    }

    private void startSnapDetector() {
        if (snapDetector != null) return;
        snapDetector = new SnapDetector(new SnapDetector.Listener() {
            @Override
            public void onDoubleSnap() {
                onWakeDetected();
            }
        });
        snapDetector.start();
    }

    private void stopSnapDetector() {
        SnapDetector detector = snapDetector;
        snapDetector = null;
        if (detector != null) detector.stop();
    }

    private void startKeywordListener() {
        if (keywordListener != null) return;
        keywordListener = new SpeechListener(this, true, new SpeechListener.Callback() {
            @Override
            public void onHeard(String text, boolean partial) {
                if (text == null) return;
                String heard = text.toLowerCase(Locale.UK);
                if (heard.contains("jarvis") || heard.contains("jervis")
                        || heard.contains("javis") || heard.contains("jarvus")) {
                    onWakeDetected();
                }
            }

            @Override
            public void onError(String code) {
                Log.d(TAG, "wake word listener: " + code);
            }

            @Override
            public void onEnded() {
                /* the listener restarts itself */
            }
        });
        keywordListener.start();
    }

    private void stopKeywordListener() {
        SpeechListener listener = keywordListener;
        keywordListener = null;
        if (listener != null) listener.stop();
    }

    private void stopWakeListeners() {
        stopKeywordListener();
        stopSnapDetector();
    }

    /* ---------------- triggers ---------------- */

    private void onWakeDetected() {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeAt < WAKE_THROTTLE_MS) return;
        lastWakeAt = now;

        /* Hand the microphone over before anything else touches it. */
        stopWakeListeners();
        wakeScreen();

        Deliverer target = deliverer;
        if (target != null) {
            /* The page is alive: it greets and opens the command session. */
            target.onWakeDetected();
            return;
        }
        launchActivity();
    }

    private void wakeScreen() {
        if (powerManager == null) return;
        try {
            if (fullWakeLock == null) {
                fullWakeLock = powerManager.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK
                                | PowerManager.ACQUIRE_CAUSES_WAKEUP
                                | PowerManager.ON_AFTER_RELEASE,
                        "jarvis:screen");
                fullWakeLock.setReferenceCounted(false);
            }
            if (!fullWakeLock.isHeld()) {
                fullWakeLock.acquire(FULL_WAKE_TIMEOUT_MS);
            }
        } catch (Throwable error) {
            Log.w(TAG, "full wake lock refused", error);
        }
    }

    private void launchActivity() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        intent.putExtra(EXTRA_WAKE, true);
        try {
            startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "cannot launch the shell", error);
        }
    }

    /* ---------------- command turn ---------------- */

    private void startCommandSession() {
        commandActive = true;
        commandHeard = false;
        stopWakeListeners();
        stopCommandSessionInternal();

        commandListener = new SpeechListener(this, false, new SpeechListener.Callback() {
            @Override
            public void onHeard(String text, boolean partial) {
                if (partial) {
                    /* Partial text still proves the microphone is live. */
                    commandHeard = true;
                    return;
                }
                if (text == null || text.trim().length() == 0) return;
                commandHeard = true;
                Deliverer target = deliverer;
                if (target != null) target.onCommandText(text.trim());
            }

            @Override
            public void onError(String code) {
                if (!"busy".equals(code) && !"unsupported".equals(code) && !"permission".equals(code)) {
                    return;
                }
                Deliverer target = deliverer;
                if (target != null) target.onCommandError(code);
            }

            @Override
            public void onEnded() {
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        if (!commandActive || commandHeard) return;
                        Deliverer target = deliverer;
                        if (target != null) target.onCommandError("no-speech");
                    }
                }, 150L);
            }
        });
        commandListener.start();
    }

    private void stopCommandSession() {
        commandActive = false;
        stopCommandSessionInternal();
    }

    private void stopCommandSessionInternal() {
        SpeechListener listener = commandListener;
        commandListener = null;
        if (listener != null) listener.stop();
    }

    /* ---------------- foreground notification & locks ---------------- */

    private boolean goForeground() {
        try {
            startForeground(NOTIFICATION_ID, buildNotification());
            return true;
        } catch (Throwable error) {
            Log.w(TAG, "foreground start refused", error);
            return false;
        }
    }

    private void createChannel() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || notificationManager == null) return;
        NotificationChannel channel = new NotificationChannel(
                CHANNEL_ID,
                "Standby listener",
                NotificationManager.IMPORTANCE_LOW);
        channel.setDescription("Keeps the J.A.R.V.I.S. wake listener running");
        channel.setShowBadge(false);
        channel.enableVibration(false);
        channel.setSound(null, null);
        notificationManager.createNotificationChannel(channel);
    }

    private Notification buildNotification() {
        Intent open = new Intent(this, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);

        int pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            pendingFlags |= PendingIntent.FLAG_IMMUTABLE;
        }
        PendingIntent pending = PendingIntent.getActivity(this, 0, open, pendingFlags);

        return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("J.A.R.V.I.S.")
                .setContentText("Standing by")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pending)
                .setOngoing(true)
                .setSilent(true)
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_SERVICE)
                .setVisibility(NotificationCompat.VISIBILITY_SECRET)
                .build();
    }

    private void acquirePartialWakeLock() {
        if (powerManager == null) return;
        try {
            if (partialWakeLock == null) {
                partialWakeLock = powerManager.newWakeLock(
                        PowerManager.PARTIAL_WAKE_LOCK,
                        "jarvis:standby");
                partialWakeLock.setReferenceCounted(false);
            }
            if (!partialWakeLock.isHeld()) {
                partialWakeLock.acquire();
            }
        } catch (Throwable error) {
            Log.w(TAG, "partial wake lock refused", error);
        }
    }

    private void releasePartialWakeLock() {
        try {
            if (partialWakeLock != null && partialWakeLock.isHeld()) {
                partialWakeLock.release();
            }
        } catch (Throwable ignored) {
            /* already released */
        }
    }

    private void releaseFullWakeLock() {
        try {
            if (fullWakeLock != null && fullWakeLock.isHeld()) {
                fullWakeLock.release();
            }
        } catch (Throwable ignored) {
            /* already released */
        }
    }

    private void registerScreenReceiver() {
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_SCREEN_ON);
        filter.addAction(Intent.ACTION_SCREEN_OFF);
        filter.addAction(Intent.ACTION_USER_PRESENT);
        try {
            registerReceiver(screenReceiver, filter);
            screenReceiverRegistered = true;
        } catch (Throwable error) {
            Log.w(TAG, "screen receiver unavailable", error);
        }
    }
}
