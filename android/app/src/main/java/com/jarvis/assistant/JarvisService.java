package com.jarvis.assistant;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Color;
import android.graphics.PixelFormat;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;

import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * J.A.R.V.I.S. standby service — the single owner of the microphone, the voice
 * and the floating orb.
 *
 * <p>Lifecycle of a conversation:</p>
 * <ol>
 *   <li>The self-restarting {@link SpeechListener} listens continuously for
 *       "Jarvis" (plus the ways speech engines misspell it).</li>
 *   <li>On that word the listener is stopped, the screen is woken if needed and
 *       the orb is added to a transparent {@code TYPE_APPLICATION_OVERLAY}
 *       window. No activity is launched, so the user's app keeps running
 *       underneath and the screen never flickers.</li>
 *   <li>One command turn is recorded, sent to the Worker, and the sentence
 *       queue speaks the reply while the next sentence is prefetched.</li>
 *   <li>While the orb is up, a tap anywhere fades it out over 250 ms, stops
 *       speech and recording, and hands the microphone straight back to the
 *       wake word.</li>
 * </ol>
 *
 * <p>Device actions returned by the brain are executed by
 * {@link JarvisAccessibilityService}; its observation is posted straight back to
 * the Worker so the spoken answer can describe what actually happened.</p>
 */
public class JarvisService extends Service {

    private static final String TAG = "JarvisService";
    private static final String CHANNEL_ID = "jarvis_standby";
    private static final int NOTIFICATION_ID = 42;
    private static final long FULL_WAKE_TIMEOUT_MS = 12000L;
    private static final long WAKE_THROTTLE_MS = 2500L;
    private static final long OVERLAY_FADE_IN_MS = 300L;
    private static final long OVERLAY_FADE_OUT_MS = 200L;
    private static final long SILENCE_TIMEOUT_MS = 14000L;
    private static final long AUTO_DISMISS_MS = 6000L;
    private static final float OVERLAY_ORB_DP = 264f;
    private static final long RESTART_LISTEN_MS = 320L;

    private static final String PREFS = "jarvis";
    private static final String PREF_HISTORY = "history";

    public static final String ACTION_START = "com.jarvis.assistant.action.START";
    public static final String ACTION_STOP = "com.jarvis.assistant.action.STOP";
    public static final String ACTION_UI_ACTIVE = "com.jarvis.assistant.action.UI_ACTIVE";
    public static final String ACTION_LISTEN = "com.jarvis.assistant.action.LISTEN";
    public static final String ACTION_DISMISS = "com.jarvis.assistant.action.DISMISS";

    private static final String[] WAKE_WORDS = {"jarvis", "jervis", "javis", "jarvus"};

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
    private WindowManager windowManager;
    private View overlayRoot;

    private SpeechListener keywordListener;
    private SpeechListener commandListener;
    private VoiceQueue voice;
    private SharedPreferences prefs;

    private boolean conversationActive;
    private boolean commandActive;
    private boolean commandHeard;
    private boolean screenReceiverRegistered;
    private boolean speaking;
    private boolean dismissedForNow;
    private int orbPhase = OrbOverlayView.PHASE_IDLE;
    private long lastWakeAt;

    private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (Intent.ACTION_SCREEN_OFF.equals(intent.getAction()) && !conversationActive) {
                /* keep the wake word alive on the lock screen */
                ensureKeywordListener();
            }
        }
    };

    /* ================= lifecycle ================= */

    @Override
    public void onCreate() {
        super.onCreate();
        notificationManager = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        windowManager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        createChannel();
        acquirePartialWakeLock();
        registerScreenReceiver();

        voice = new VoiceQueue(this);
        /* Restore the pinned custom voice on every service start. */
        voice.setVoiceId(prefs.getString(VoiceQueue.PREF_VOICE_ID, ""));
        voice.setListener(new VoiceQueue.Listener() {
            @Override
            public void onIdle() {
                handler.post(JarvisService.this::onVoiceIdle);
            }

            @Override
            public void onSpeakingChanged(boolean nowSpeaking) {
                speaking = nowSpeaking;
                if (!nowSpeaking) {
                    voiceFinishedSpeaking();
                }
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null && intent.getAction() != null ? intent.getAction() : ACTION_START;

        if (!goForeground()) {
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_STOP.equals(action)) {
            dismissConversation();
            stopSelf();
            return START_NOT_STICKY;
        }

        if (ACTION_DISMISS.equals(action)) {
            dismissConversation();
        } else if (ACTION_UI_ACTIVE.equals(action)) {
            releaseFullWakeLock();
            dismissedForNow = false;
            /* The shell came to the front: its own orb takes over. */
            handoffToApp();
            if (!conversationActive) ensureKeywordListener();
        } else if (ACTION_LISTEN.equals(action)) {
            dismissedForNow = false;
            startWake("At your service, sir.");
        } else {
            ensureKeywordListener();
        }

        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        dismissConversation();
        stopKeywordListener();
        stopCommandListener();
        if (voice != null) voice.shutdown();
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
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    /* ================= wake word ================= */

    private void ensureKeywordListener() {
        if (conversationActive || keywordListener != null) return;
        if (!hasMicrophonePermission()) return;

        keywordListener = new SpeechListener(this, true, new SpeechListener.Callback() {
            @Override
            public void onHeard(String text, boolean partial) {
                if (text == null) return;
                String heard = text.toLowerCase(Locale.UK);
                for (String word : WAKE_WORDS) {
                    if (heard.contains(word)) {
                        startWake("At your service, sir.");
                        return;
                    }
                }
            }

            @Override
            public void onError(String code) {
                Log.d(TAG, "wake listener: " + code);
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

    private boolean hasMicrophonePermission() {
        return ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                == PackageManager.PERMISSION_GRANTED;
    }

    /* ================= conversation ================= */

    /**
     * The wake word fired: show the orb, greet and open one command turn.
     * Nothing is launched, so the current app is untouched.
     */
    private void startWake(String greeting) {
        long now = SystemClock.elapsedRealtime();
        if (now - lastWakeAt < WAKE_THROTTLE_MS) return;
        lastWakeAt = now;

        if (conversationActive) return;

        /* Inside the app: animate the page's own orb, never stack an overlay. */
        if (MainActivity.isAppInForeground) {
            startWakeInsideApp(greeting);
            return;
        }

        stopKeywordListener();
        stopCommandListener();
        dismissedForNow = false;
        conversationActive = true;

        wakeScreen();
        showOverlay();

        if (voice != null) voice.speak(greeting);
        else handler.postDelayed(this::startCommandTurn, 300L);
    }

    /**
     * The wake word fired while MainActivity is visible: no WindowManager view.
     * The service keeps owning the microphone and the voice; only the drawing
     * moves into the WebView orb, so there is exactly one orb on screen.
     */
    private void startWakeInsideApp(String greeting) {
        stopKeywordListener();
        stopCommandListener();
        dismissedForNow = false;
        conversationActive = true;

        MainActivity.notifyNativeWake();
        applyPhase(OrbOverlayView.PHASE_LISTENING);

        if (voice != null) voice.speak(greeting);
        else handler.postDelayed(this::startCommandTurn, 300L);
    }

    private void onVoiceIdle() {
        if (!conversationActive) {
            ensureKeywordListener();
            return;
        }
        if (dismissedForNow) return;
        startCommandTurn();
    }

    private void voiceFinishedSpeaking() {
        /* Nothing to do yet: the queue's idle callback starts the next turn,
           which keeps the microphone silent until the final sentence plus the
           250 ms tail buffer have played. */
    }

    private void startCommandTurn() {
        if (!conversationActive) {
            ensureKeywordListener();
            return;
        }
        if (speaking) return;

        stopCommandListener();
        if (!hasMicrophonePermission()) {
            finishConversation("Sir, I need microphone access.");
            return;
        }

        commandHeard = false;
        commandActive = true;
        applyPhase(OrbOverlayView.PHASE_LISTENING);
        armSilenceTimer();

        /* If nothing at all is said, the orb clears itself six seconds later. */
        if (!commandHeard) {
            handler.removeCallbacks(autoDismissTask);
            handler.postDelayed(autoDismissTask, AUTO_DISMISS_MS);
        }

        commandListener = new SpeechListener(this, false, new SpeechListener.Callback() {
            @Override
            public void onHeard(String text, boolean partial) {
                if (partial) {
                    commandHeard = true;
                    handler.removeCallbacks(autoDismissTask);
                    armSilenceTimer();
                    return;
                }
                if (text == null || text.trim().length() == 0) return;
                commandHeard = true;
                stopCommandListener();
                handleUtterance(text.trim());
            }

            @Override
            public void onError(String code) {
                Log.d(TAG, "command listener: " + code);
                if (!conversationActive || speaking) return;
                if ("no-speech".equals(code) || "no-match".equals(code)) {
                    handler.postDelayed(() -> {
                        if (conversationActive && !speaking) startCommandTurn();
                    }, RESTART_LISTEN_MS);
                    return;
                }
                if ("permission".equals(code) || "unsupported".equals(code)) {
                    finishConversation("Sir, my microphone is unavailable.");
                }
            }

            @Override
            public void onEnded() {
                if (!conversationActive || commandHeard || speaking) return;
                handler.postDelayed(() -> {
                    if (conversationActive && !commandHeard && !speaking) startCommandTurn();
                }, RESTART_LISTEN_MS);
            }
        });
        commandListener.start();
    }

    private void stopCommandListener() {
        SpeechListener listener = commandListener;
        commandListener = null;
        commandActive = false;
        if (listener != null) listener.stop();
    }

    private void armSilenceTimer() {
        handler.removeCallbacks(silenceTask);
        handler.postDelayed(silenceTask, SILENCE_TIMEOUT_MS);
    }

    private final Runnable silenceTask = new Runnable() {
        @Override
        public void run() {
            if (!conversationActive) return;
            finishConversation("Standing by, Sir.");
        }
    };

    /** Nothing heard after Jarvis finished speaking: clear the orb. */
    private final Runnable autoDismissTask = new Runnable() {
        @Override
        public void run() {
            if (!conversationActive || speaking || commandHeard) return;
            finishConversation(null);
        }
    };

    private void handleUtterance(String text) {
        handler.removeCallbacks(silenceTask);
        handler.removeCallbacks(autoDismissTask);
        stopCommandListener();
        applyPhase(OrbOverlayView.PHASE_THINKING);

        remember("user", text);
        requestAnswer(text, null, false);
    }

    /**
     * Ask the Worker. If the answer queues device actions, run them; when one of
     * them produced an observation (read_screen), post it back once so the
     * spoken reply can describe the real screen.
     */
    private void requestAnswer(final String message, final JSONArray observations, final boolean secondPass) {
        final JSONArray history = history();

        WorkerClient.chatAsync(message, history, observations, new WorkerClient.Callback() {
            @Override
            public void onResult(JSONObject answer) {
                if (!conversationActive) return;

                String reply = answer.optString("reply", "").trim();
                JSONArray actions = answer.optJSONArray("actions");
                JSONArray results = new JSONArray();

                if (actions != null && actions.length() > 0) {
                    for (int i = 0; i < actions.length(); i++) {
                        JSONObject action = actions.optJSONObject(i);
                        if (action == null) continue;
                        JSONObject result = JarvisAccessibilityService.execute(JarvisService.this, action);
                        results.put(result);
                    }
                }

                if (!secondPass && needsObservation(actions, results)) {
                    /* Say nothing yet: the model needs to see the screen first. */
                    requestAnswer(message, results, true);
                    return;
                }

                if (reply.length() == 0) {
                    reply = "Sir, my core sent an empty answer. Please ask me again.";
                }

                remember("assistant", reply);
                applyPhase(OrbOverlayView.PHASE_SPEAKING);
                if (voice != null) {
                    voice.speak(reply);
                } else {
                    finishConversation("Standing by, Sir.");
                }
            }

            @Override
            public void onError(String detail) {
                Log.w(TAG, "chat failed: " + detail);
                if (!conversationActive) return;
                applyPhase(OrbOverlayView.PHASE_SPEAKING);
                if (voice != null) {
                    voice.speak(spokenFailure(detail));
                } else {
                    finishConversation("Standing by, Sir.");
                }
            }
        });
    }

    private boolean needsObservation(JSONArray actions, JSONArray results) {
        if (actions == null) return false;
        for (int i = 0; i < actions.length(); i++) {
            JSONObject action = actions.optJSONObject(i);
            if (action == null) continue;
            String type = action.optString("type");
            /* Only these actions produce text the model must read back before
               it can answer; calls, texts and settings are fire-and-confirm. */
            if ("read_screen".equals(type) || "read_notifications".equals(type)) {
                return results.length() > 0;
            }
        }
        return false;
    }

    /** A truthful, short failure line instead of one generic connection error. */
    private static String spokenFailure(String detail) {
        String lower = detail == null ? "" : detail.toLowerCase(Locale.UK);
        if (lower.contains("network")
                || lower.contains("timeout")
                || lower.contains("resolve")
                || lower.contains("connect")
                || lower.contains("socket")
                || lower.contains("unreachable")
                || lower.contains("ssl")
                || lower.contains("offline")) {
            return "My uplink to the core is down, Sir. Check the connection and ask again.";
        }
        if (lower.contains("401") || lower.contains("403")) {
            return "Sir, the core rejected my credentials. Check the Worker keys.";
        }
        if (lower.contains("429")) {
            return "Sir, the core is rate limiting me. Ask again in a moment.";
        }
        return "Sir, my core is unreachable right now. Ask me again in a moment.";
    }

    private void finishConversation(String goodbye) {
        handler.removeCallbacks(silenceTask);
        handler.removeCallbacks(autoDismissTask);
        stopCommandListener();
        conversationActive = false;
        dismissedForNow = true;

        if (voice != null) voice.stop();
        hideOverlay();
        MainActivity.notifyNativeState("idle");
        releaseFullWakeLock();

        handler.postDelayed(this::ensureKeywordListener, goodbye == null ? 0L : 400L);
    }

    /* ================= overlay ================= */

    /**
     * The floating orb: a small, centered, non-modal window that never swallows
     * the screen underneath. Touches that miss the orb arrive as
     * {@code ACTION_OUTSIDE} and dismiss it immediately.
     */
    private void showOverlay() {
        if (overlayRoot != null) return;
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && !Settings.canDrawOverlays(this)) {
            /* No overlay permission: open the shell so the user can grant it. */
            launchActivity();
            return;
        }

        try {
            FrameLayout root = new FrameLayout(this);
            root.setBackgroundColor(Color.TRANSPARENT);
            root.setAlpha(0f);
            root.setScaleX(0.85f);
            root.setScaleY(0.85f);
            root.setClipChildren(false);

            OrbOverlayView orb = new OrbOverlayView(this);
            int size = Math.round(OVERLAY_ORB_DP * getResources().getDisplayMetrics().density);
            FrameLayout.LayoutParams orbParams =
                    new FrameLayout.LayoutParams(size, size);
            orbParams.gravity = Gravity.CENTER;
            root.addView(orb, orbParams);

            final View.OnTouchListener dismissTouch = new View.OnTouchListener() {
                @Override
                public boolean onTouch(View view, MotionEvent event) {
                    int action = event.getActionMasked();
                    /* any touch on the orb, or anywhere else while it is up */
                    if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_OUTSIDE) {
                        dismissByTouch();
                    }
                    return true;
                }
            };
            root.setOnTouchListener(dismissTouch);
            orb.setOnTouchListener(dismissTouch);

            WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                            | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                            | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                            | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                            | WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                    PixelFormat.TRANSLUCENT);
            params.gravity = Gravity.CENTER;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                params.layoutInDisplayCutoutMode =
                        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            }

            windowManager.addView(root, params);
            overlayRoot = root;

            /* 300 ms fade-in with a subtle 0.85 -> 1.0 scale-up. */
            root.animate()
                    .alpha(1f)
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(OVERLAY_FADE_IN_MS)
                    .start();
            setOrbPhase(OrbOverlayView.PHASE_LISTENING);
        } catch (Throwable error) {
            Log.w(TAG, "overlay unavailable, falling back to the shell", error);
            overlayRoot = null;
            launchActivity();
        }
    }

    private int overlayType() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            return WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY;
        }
        return WindowManager.LayoutParams.TYPE_PHONE;
    }

    /** Route a phase to whichever orb is on screen: the overlay or the page. */
    private void applyPhase(int phase) {
        orbPhase = phase;
        if (overlayRoot != null) {
            setOrbPhase(phase);
        } else {
            MainActivity.notifyNativeState(phaseName(phase));
        }
    }

    private static String phaseName(int phase) {
        switch (phase) {
            case OrbOverlayView.PHASE_LISTENING:
                return "listening";
            case OrbOverlayView.PHASE_THINKING:
                return "thinking";
            case OrbOverlayView.PHASE_SPEAKING:
                return "speaking";
            default:
                return "idle";
        }
    }

    /** The shell came to the front: drop the floating copy, keep the turn. */
    private void handoffToApp() {
        if (overlayRoot == null) return;
        hideOverlay();
        MainActivity.notifyNativeWake();
        MainActivity.notifyNativeState(phaseName(orbPhase));
    }

    private void setOrbPhase(int phase) {
        View root = overlayRoot;
        if (root instanceof FrameLayout && ((FrameLayout) root).getChildCount() > 0) {
            View child = ((FrameLayout) root).getChildAt(0);
            if (child instanceof OrbOverlayView) {
                ((OrbOverlayView) child).setPhase(phase);
            }
        }
    }

    /** A tap anywhere: instant, smooth fade, then straight back to standby. */
    private void dismissByTouch() {
        if (overlayRoot == null) return;

        handler.removeCallbacks(silenceTask);
        handler.removeCallbacks(autoDismissTask);
        stopCommandListener();
        conversationActive = false;
        dismissedForNow = true;

        if (voice != null) voice.stop();
        releaseFullWakeLock();
        hideOverlay();
        MainActivity.notifyNativeState("idle");

        handler.postDelayed(this::ensureKeywordListener, OVERLAY_FADE_OUT_MS + 40L);
    }

    private void hideOverlay() {
        final View root = overlayRoot;
        if (root == null) return;
        overlayRoot = null;

        try {
            root.animate().alpha(0f).setDuration(OVERLAY_FADE_OUT_MS).withEndAction(new Runnable() {
                @Override
                public void run() {
                    try {
                        if (root.getParent() != null) windowManager.removeView(root);
                    } catch (Throwable error) {
                        Log.w(TAG, "overlay already detached", error);
                    }
                }
            }).start();
        } catch (Throwable error) {
            try {
                windowManager.removeView(root);
            } catch (Throwable ignored) {
                /* already gone */
            }
        }
    }

    private void dismissConversation() {
        handler.removeCallbacks(silenceTask);
        handler.removeCallbacks(autoDismissTask);
        stopCommandListener();
        conversationActive = false;
        dismissedForNow = false;
        if (voice != null) voice.stop();
        hideOverlay();
        MainActivity.notifyNativeState("idle");
        releaseFullWakeLock();
    }

    /* ================= conversation memory ================= */

    private JSONArray history() {
        JSONArray stored = new JSONArray();
        try {
            String raw = prefs.getString(PREF_HISTORY, "[]");
            stored = new JSONArray(raw == null ? "[]" : raw);
        } catch (Throwable error) {
            stored = new JSONArray();
        }

        /* The Worker also trims, but keep the phone's copy to 20 turns. */
        int max = 40;
        if (stored.length() > max) {
            JSONArray trimmed = new JSONArray();
            for (int i = stored.length() - max; i < stored.length(); i++) {
                trimmed.put(stored.opt(i));
            }
            stored = trimmed;
        }
        return stored;
    }

    private void remember(String role, String content) {
        if (content == null || content.length() == 0) return;
        try {
            JSONArray stored = history();
            JSONObject turn = new JSONObject();
            turn.put("role", role);
            turn.put("content", content.length() > 2000 ? content.substring(0, 2000) : content);
            stored.put(turn);

            while (stored.length() > 40) {
                JSONArray trimmed = new JSONArray();
                for (int i = 1; i < stored.length(); i++) {
                    trimmed.put(stored.opt(i));
                }
                stored = trimmed;
            }
            prefs.edit().putString(PREF_HISTORY, stored.toString()).apply();
        } catch (Throwable error) {
            Log.w(TAG, "cannot persist history", error);
        }
    }

    /* ================= screen & activity ================= */

    private void wakeScreen() {
        if (powerManager == null) return;
        try {
            if (powerManager.isInteractive()) return;
            if (fullWakeLock == null) {
                fullWakeLock = powerManager.newWakeLock(
                        PowerManager.FULL_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP | PowerManager.ON_AFTER_RELEASE,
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

    private void releaseFullWakeLock() {
        try {
            if (fullWakeLock != null && fullWakeLock.isHeld()) fullWakeLock.release();
        } catch (Throwable ignored) {
            /* already released */
        }
    }

    private void launchActivity() {
        Intent intent = new Intent(this, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        try {
            startActivity(intent);
        } catch (Throwable error) {
            Log.w(TAG, "cannot launch the shell", error);
        }
    }

    /* ================= foreground notification & locks ================= */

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
                partialWakeLock = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:standby");
                partialWakeLock.setReferenceCounted(false);
            }
            if (!partialWakeLock.isHeld()) partialWakeLock.acquire();
        } catch (Throwable error) {
            Log.w(TAG, "partial wake lock refused", error);
        }
    }

    private void releasePartialWakeLock() {
        try {
            if (partialWakeLock != null && partialWakeLock.isHeld()) partialWakeLock.release();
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
