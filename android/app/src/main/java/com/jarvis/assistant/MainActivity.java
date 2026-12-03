package com.jarvis.assistant;

import android.Manifest;
import android.app.KeyguardManager;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.speech.tts.TextToSpeech;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.ValueCallback;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;

import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * J.A.R.V.I.S. Android shell.
 *
 * <p>Responsibilities:</p>
 * <ul>
 *   <li>true immersive fullscreen (no status or navigation bar);</li>
 *   <li>auto-granting the WebView's capture requests so the microphone is never
 *       silently blocked on a later launch;</li>
 *   <li>the {@code JarvisBridge} JavaScript interface that lets the page dismiss
 *       itself, start a command turn and borrow the native voice;</li>
 *   <li>bringing the activity over the lock screen when
 *       {@link JarvisService} hears "Jarvis" or a double snap.</li>
 * </ul>
 */
public class MainActivity extends BridgeActivity implements JarvisService.Deliverer {

    private static final String TAG = "JarvisActivity";

    private static final int REQUEST_PERMISSIONS = 4711;
    private static final int REQUEST_OVERLAY = 4712;
    private static final String PREFS = "jarvis";
    private static final String PREF_OVERLAY_ASKED = "overlay_asked";

    private final Handler handler = new Handler(Looper.getMainLooper());

    private TextToSpeech tts;
    private boolean ttsReady;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        enableImmersiveMode();
        installWebChromeClient();
        installJavascriptBridge();
        initTextToSpeech();
        requestRuntimePermissions();
        requestOverlayPermissionOnce();

        startJarvisService();
        handleWakeIntent(getIntent());
    }

    @Override
    protected void onResume() {
        super.onResume();
        enableImmersiveMode();

        JarvisService.setDeliverer(this);
        JarvisService.send(this, JarvisService.ACTION_UI_ACTIVE);
        startJarvisService();

        js("window.jarvis && window.jarvis.onAppResume && window.jarvis.onAppResume()");
    }

    @Override
    protected void onPause() {
        js("window.jarvis && window.jarvis.onAppPause && window.jarvis.onAppPause()");
        JarvisService.clearDeliverer(this);
        JarvisService.send(this, JarvisService.ACTION_UI_IDLE);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        JarvisService.clearDeliverer(this);
        if (tts != null) {
            try {
                tts.stop();
                tts.shutdown();
            } catch (Throwable ignored) {
                /* engine already gone */
            }
            tts = null;
            ttsReady = false;
        }
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enableImmersiveMode();
    }

    @Override
    public void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleWakeIntent(intent);
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) {
            startJarvisService();
        }
    }

    /* ---------------- immersive fullscreen ---------------- */

    private void enableImmersiveMode() {
        Window window = getWindow();
        if (window == null) return;

        WindowCompat.setDecorFitsSystemWindows(window, false);

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            WindowInsetsController controller = window.getInsetsController();
            if (controller != null) {
                controller.hide(WindowInsets.Type.statusBars() | WindowInsets.Type.navigationBars());
                controller.setSystemBarsBehavior(
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE);
            }
        } else {
            View decor = window.getDecorView();
            decor.setSystemUiVisibility(
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                            | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                            | View.SYSTEM_UI_FLAG_FULLSCREEN);
        }
    }

    /* ---------------- WebView microphone handshake ---------------- */

    private void installWebChromeClient() {
        if (getBridge() == null || getBridge().getWebView() == null) return;

        getBridge().getWebView().setWebChromeClient(new BridgeWebChromeClient(getBridge()) {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            request.grant(request.getResources());
                        } catch (Throwable error) {
                            Log.w(TAG, "permission grant failed", error);
                        }
                    }
                });
            }
        });
    }

    private void installJavascriptBridge() {
        WebView web = webView();
        if (web == null) return;
        web.getSettings().setMediaPlaybackRequiresUserGesture(false);
        web.addJavascriptInterface(new JarvisBridge(), "JarvisBridge");
    }

    /* ---------------- permissions ---------------- */

    private boolean isGranted(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestRuntimePermissions() {
        List<String> missing = new ArrayList<>();
        if (!isGranted(Manifest.permission.RECORD_AUDIO)) {
            missing.add(Manifest.permission.RECORD_AUDIO);
        }
        if (!isGranted(Manifest.permission.CAMERA)) {
            missing.add(Manifest.permission.CAMERA);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                && !isGranted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (missing.isEmpty()) return;
        ActivityCompat.requestPermissions(
                this,
                missing.toArray(new String[0]),
                REQUEST_PERMISSIONS);
    }

    private void requestOverlayPermissionOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (Settings.canDrawOverlays(this)) return;

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_OVERLAY_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_OVERLAY_ASKED, true).apply();

        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + getPackageName()));
            startActivityForResult(intent, REQUEST_OVERLAY);
        } catch (Throwable error) {
            Log.w(TAG, "overlay settings unavailable", error);
        }
    }

    private void startJarvisService() {
        if (!isGranted(Manifest.permission.RECORD_AUDIO)) return;
        JarvisService.send(this, JarvisService.ACTION_START);
    }

    /* ---------------- native voice ---------------- */

    private void initTextToSpeech() {
        try {
            tts = new TextToSpeech(getApplicationContext(), new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    if (status != TextToSpeech.SUCCESS || tts == null) return;
                    try {
                        tts.setLanguage(Locale.UK);
                        tts.setPitch(0.82f);
                        tts.setSpeechRate(0.98f);
                        ttsReady = true;
                    } catch (Throwable error) {
                        Log.w(TAG, "voice setup failed", error);
                    }
                }
            });
        } catch (Throwable error) {
            Log.w(TAG, "text to speech unavailable", error);
        }
    }

    private void speakNative(String text) {
        if (text == null || text.length() == 0 || tts == null || !ttsReady) return;
        try {
            tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "jarvis");
        } catch (Throwable error) {
            Log.w(TAG, "speak failed", error);
        }
    }

    /* ---------------- wake from the service ---------------- */

    private void handleWakeIntent(Intent intent) {
        if (intent == null) return;
        boolean wake = intent.getBooleanExtra(JarvisService.EXTRA_WAKE, false);
        intent.removeExtra(JarvisService.EXTRA_WAKE);
        if (!wake) return;

        showOverLockScreen();
        dispatchWake(0);
    }

    private void showOverLockScreen() {
        Window window = getWindow();
        if (window != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        } else {
            window.addFlags(
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED
                            | WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON
                            | WindowManager.LayoutParams.FLAG_DISMISS_KEYGUARD);
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            KeyguardManager keyguard = (KeyguardManager) getSystemService(KEYGUARD_SERVICE);
            if (keyguard != null) {
                try {
                    keyguard.requestDismissKeyguard(this, null);
                } catch (Throwable error) {
                    Log.w(TAG, "keyguard dismiss refused", error);
                }
            }
        }
    }

    /** Poll until the page has installed {@code window.jarvis}, then wake it. */
    private void dispatchWake(final int attempt) {
        final WebView web = webView();
        if (web == null) return;

        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript(
                            "(function(){return (window.jarvis && window.jarvis.onNativeWake) ? '1' : '0';})()",
                            new ValueCallback<String>() {
                                @Override
                                public void onReceiveValue(String value) {
                                    if (value != null && value.indexOf('1') >= 0) {
                                        js("window.jarvis && window.jarvis.onNativeWake && window.jarvis.onNativeWake()");
                                    } else if (attempt < 60) {
                                        handler.postDelayed(new Runnable() {
                                            @Override
                                            public void run() {
                                                dispatchWake(attempt + 1);
                                            }
                                        }, 250L);
                                    }
                                }
                            });
                } catch (Throwable error) {
                    Log.w(TAG, "wake dispatch failed", error);
                }
            }
        });
    }

    /* ---------------- bridge plumbing ---------------- */

    private WebView webView() {
        try {
            return getBridge() == null ? null : getBridge().getWebView();
        } catch (Throwable error) {
            return null;
        }
    }

    private void js(final String code) {
        final WebView web = webView();
        if (web == null) return;
        web.post(new Runnable() {
            @Override
            public void run() {
                try {
                    web.evaluateJavascript(code, null);
                } catch (Throwable error) {
                    Log.w(TAG, "javascript failed", error);
                }
            }
        });
    }

    private String quote(String value) {
        return JSONObject.quote(value == null ? "" : value);
    }

    /* ---------------- JarvisService.Deliverer ---------------- */

    @Override
    public void onWakeDetected() {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                showOverLockScreen();
                enableImmersiveMode();
                dispatchWake(0);
            }
        });
    }

    @Override
    public void onCommandText(final String text) {
        js("window.jarvis && window.jarvis.onCommandResult && window.jarvis.onCommandResult(" + quote(text) + ")");
    }

    @Override
    public void onCommandError(final String code) {
        js("window.jarvis && window.jarvis.onCommandError && window.jarvis.onCommandError(" + quote(code) + ")");
    }

    /* ---------------- JavaScript bridge ---------------- */

    /** Everything the page is allowed to ask the native shell to do. */
    public class JarvisBridge {

        @JavascriptInterface
        public void setSessionActive(final boolean active) {
            JarvisService.send(MainActivity.this,
                    active ? JarvisService.ACTION_SESSION_START : JarvisService.ACTION_SESSION_END);
        }

        @JavascriptInterface
        public void startCommand() {
            JarvisService.send(MainActivity.this, JarvisService.ACTION_COMMAND_START);
        }

        @JavascriptInterface
        public void stopCommand() {
            JarvisService.send(MainActivity.this, JarvisService.ACTION_COMMAND_STOP);
        }

        /** Second tap: kill the awake overlay and hand the microphone back. */
        @JavascriptInterface
        public void dismiss() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    JarvisService.send(MainActivity.this, JarvisService.ACTION_SESSION_END);
                    JarvisService.send(MainActivity.this, JarvisService.ACTION_UI_IDLE);
                    Window window = getWindow();
                    if (window != null) {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    }
                    moveTaskToBack(true);
                }
            });
        }

        @JavascriptInterface
        public void startService() {
            startJarvisService();
        }

        @JavascriptInterface
        public void speakNative(final String text) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    MainActivity.this.speakNative(text);
                }
            });
        }

        @JavascriptInterface
        public void stopNativeSpeech() {
            if (tts == null) return;
            try {
                tts.stop();
            } catch (Throwable ignored) {
                /* engine busy */
            }
        }

        @JavascriptInterface
        public void vibrate(final int milliseconds) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        android.os.Vibrator vibrator =
                                (android.os.Vibrator) getSystemService(VIBRATOR_SERVICE);
                        if (vibrator == null || !vibrator.hasVibrator()) return;
                        vibrator.vibrate(Math.max(10, milliseconds));
                    } catch (Throwable ignored) {
                        /* no vibrator */
                    }
                }
            });
        }

        @JavascriptInterface
        public boolean hasOverlayPermission() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
            try {
                return Settings.canDrawOverlays(MainActivity.this);
            } catch (Throwable error) {
                return false;
            }
        }

        @JavascriptInterface
        public void requestOverlayPermission() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
                    try {
                        startActivityForResult(
                                new Intent(
                                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                        Uri.parse("package:" + getPackageName())),
                                REQUEST_OVERLAY);
                    } catch (Throwable error) {
                        Log.w(TAG, "overlay settings unavailable", error);
                    }
                }
            });
        }
    }
}
