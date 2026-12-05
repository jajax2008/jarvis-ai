package com.jarvis.assistant;

import android.Manifest;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowInsetsController;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebView;

import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;
import androidx.core.view.WindowCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;

import java.util.ArrayList;
import java.util.List;

/**
 * J.A.R.V.I.S. setup shell.
 *
 * <p>The app window is only the onboarding surface: a black, text-free orb that
 * the user taps once to grant the permissions and start the standby service.
 * Every conversation after that happens in the floating overlay owned by
 * {@link JarvisService}, so the activity is never launched or resumed just
 * because the wake word was heard inside another app.</p>
 */
public class MainActivity extends BridgeActivity {

    /**
     * True while the shell is on screen. The service reads this before deciding
     * whether to attach the floating overlay: inside the app the page's own orb
     * animates instead, so the user never sees two orbs stacked.
     */
    public static volatile boolean isAppInForeground = false;

    private static volatile java.lang.ref.WeakReference<MainActivity> live =
            new java.lang.ref.WeakReference<>(null);

    /** Wake the WebView orb instead of putting a second orb on top of it. */
    public static void notifyNativeWake() {
        final MainActivity activity = live.get();
        if (activity == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                activity.js("window.onJarvisNativeWake && window.onJarvisNativeWake()");
            }
        });
    }

    /** Mirror the service's phase on the page orb: idle, listening, thinking, speaking. */
    public static void notifyNativeState(final String phase) {
        final MainActivity activity = live.get();
        if (activity == null || phase == null) return;
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                activity.js("window.onJarvisNativeState && window.onJarvisNativeState('" + phase + "')");
            }
        });
    }

    private static final String TAG = "JarvisActivity";
    private static final int REQUEST_PERMISSIONS = 4711;
    private static final int REQUEST_OVERLAY = 4712;
    private static final String PREFS = "jarvis";
    private static final String PREF_OVERLAY_ASKED = "overlay_asked";
    private static final String PREF_ACCESSIBILITY_ASKED = "accessibility_asked";
    private static final String PREF_WRITE_SETTINGS_ASKED = "write_settings_asked";
    private static final String PREF_NOTIFICATIONS_ASKED = "notifications_asked";

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        live = new java.lang.ref.WeakReference<>(this);

        enableImmersiveMode();
        installWebChromeClient();
        installJavascriptBridge();
        requestRuntimePermissions();
        requestOverlayPermission();
        promptForAccessibility();
        requestWriteSettings();
        requestNotificationAccess();
        startJarvisService();
    }

    @Override
    public void onResume() {
        super.onResume();
        isAppInForeground = true;
        enableImmersiveMode();
        startJarvisService();
        JarvisService.send(this, JarvisService.ACTION_UI_ACTIVE);
        js("window.jarvis && window.jarvis.onAppResume && window.jarvis.onAppResume()");
    }

    @Override
    public void onPause() {
        isAppInForeground = false;
        js("window.jarvis && window.jarvis.onAppPause && window.jarvis.onAppPause()");
        super.onPause();
    }

    @Override
    public void onDestroy() {
        isAppInForeground = false;
        MainActivity activity = live.get();
        if (activity == this) live = new java.lang.ref.WeakReference<>(null);
        super.onDestroy();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) enableImmersiveMode();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, @NonNull String[] permissions, @NonNull int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode == REQUEST_PERMISSIONS) startJarvisService();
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
        addPermission(missing, Manifest.permission.RECORD_AUDIO);
        addPermission(missing, Manifest.permission.CALL_PHONE);
        addPermission(missing, Manifest.permission.SEND_SMS);
        addPermission(missing, Manifest.permission.READ_CONTACTS);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            addPermission(missing, Manifest.permission.POST_NOTIFICATIONS);
        }
        if (missing.isEmpty()) return;
        ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), REQUEST_PERMISSIONS);
    }

    private void addPermission(List<String> missing, String permission) {
        if (!isGranted(permission)) missing.add(permission);
    }

    /** WRITE_SETTINGS is an app-op switch, not a runtime permission. */
    private void requestWriteSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        try {
            if (Settings.System.canWrite(this)) return;
        } catch (Throwable error) {
            return;
        }

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_WRITE_SETTINGS_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_WRITE_SETTINGS_ASKED, true).apply();
        DeviceControl.openWriteSettings(this);
    }

    /** The notification shade is readable only after this explicit grant. */
    private void requestNotificationAccess() {
        if (JarvisNotificationService.isEnabled(this)) return;

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_NOTIFICATIONS_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_NOTIFICATIONS_ASKED, true).apply();
        JarvisNotificationService.openSettings(this);
    }

    private void requestOverlayPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;
        if (Settings.canDrawOverlays(this)) return;

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_OVERLAY_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_OVERLAY_ASKED, true).apply();

        try {
            startActivityForResult(
                    new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                            Uri.parse("package:" + getPackageName())),
                    REQUEST_OVERLAY);
        } catch (Throwable error) {
            Log.w(TAG, "overlay settings unavailable", error);
        }
    }

    /** Offer the accessibility switch once; the orb cannot control apps without it. */
    private void promptForAccessibility() {
        if (JarvisAccessibilityService.isEnabled(this)) return;

        SharedPreferences prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        if (prefs.getBoolean(PREF_ACCESSIBILITY_ASKED, false)) return;
        prefs.edit().putBoolean(PREF_ACCESSIBILITY_ASKED, true).apply();

        try {
            new AlertDialog.Builder(this)
                    .setTitle("Hands-free control")
                    .setMessage("Allow J.A.R.V.I.S. accessibility so it can open apps, tap, scroll, type and read the screen for you.")
                    .setPositiveButton("Enable", (dialog, which) -> JarvisAccessibilityService.openSettings(this))
                    .setNegativeButton("Later", null)
                    .show();
        } catch (Throwable error) {
            Log.w(TAG, "accessibility prompt failed", error);
        }
    }

    private void startJarvisService() {
        JarvisService.send(this, JarvisService.ACTION_START);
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

    /* ---------------- JavaScript bridge ---------------- */

    /** Everything the setup page is allowed to ask the native shell to do. */
    public class JarvisBridge {

        @JavascriptInterface
        public void start() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startJarvisService();
                }
            });
        }

        @JavascriptInterface
        public void listen() {
            JarvisService.send(MainActivity.this, JarvisService.ACTION_LISTEN);
        }

        @JavascriptInterface
        public void dismiss() {
            JarvisService.send(MainActivity.this, JarvisService.ACTION_DISMISS);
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
                    requestOverlayPermission();
                }
            });
        }

        @JavascriptInterface
        public boolean isAccessibilityEnabled() {
            return JarvisAccessibilityService.isEnabled(MainActivity.this);
        }

        @JavascriptInterface
        public void openAccessibilitySettings() {
            JarvisAccessibilityService.openSettings(MainActivity.this);
        }

        @JavascriptInterface
        public boolean hasNotificationAccess() {
            return JarvisNotificationService.isEnabled(MainActivity.this);
        }

        @JavascriptInterface
        public void openNotificationSettings() {
            JarvisNotificationService.openSettings(MainActivity.this);
        }

        @JavascriptInterface
        public boolean hasWriteSettings() {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
            try {
                return Settings.System.canWrite(MainActivity.this);
            } catch (Throwable error) {
                return false;
            }
        }

        @JavascriptInterface
        public void openWriteSettings() {
            DeviceControl.openWriteSettings(MainActivity.this);
        }

        @JavascriptInterface
        public void requestFullControl() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    if (!JarvisAccessibilityService.isEnabled(MainActivity.this)) {
                        JarvisAccessibilityService.openSettings(MainActivity.this);
                    } else if (!JarvisNotificationService.isEnabled(MainActivity.this)) {
                        JarvisNotificationService.openSettings(MainActivity.this);
                    } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M
                            && !Settings.System.canWrite(MainActivity.this)) {
                        DeviceControl.openWriteSettings(MainActivity.this);
                    }
                }
            });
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
        public void keepAwake(final boolean awake) {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    Window window = getWindow();
                    if (window == null) return;
                    if (awake) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                    else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                }
            });
        }
    }
}
