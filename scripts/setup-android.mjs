#!/usr/bin/env node
/*
 * Idempotent Android setup for J.A.R.V.I.S.
 *
 * - copies the web shell into www/ (Capacitor's webDir)
 * - guarantees Android permissions, lock-screen flags, and foreground service
 * - installs MainActivity with hands-free autoplay, screen-off wake, and tap-to-hide
 */
import { copyFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const appId = 'com.jarvis.assistant';

const WEB_FILES = ['index.html', 'manifest.json', 'icon-192.png', 'icon-512.png', 'sw.js'];

/* ---------- 1. www/ ---------- */

const www = join(root, 'www');
mkdirSync(www, { recursive: true });
for (const file of WEB_FILES) {
  const from = join(root, file);
  if (!existsSync(from)) {
    console.warn('[jarvis] missing web asset: ' + file);
    continue;
  }
  copyFileSync(from, join(www, file));
}
console.log('[jarvis] copied web assets into www/');

/* ---------- 2. android project ---------- */

const androidDir = join(root, 'android');
const manifestPath = join(androidDir, 'app', 'src', 'main', 'AndroidManifest.xml');

if (!existsSync(manifestPath)) {
  console.error('[jarvis] android/app/src/main/AndroidManifest.xml is missing. Run "npx cap add android" first.');
  process.exit(1);
}

const PERMISSIONS = [
  'android.permission.RECORD_AUDIO',
  'android.permission.INTERNET',
  'android.permission.MODIFY_AUDIO_SETTINGS',
  'android.permission.CAMERA',
  'android.permission.VIBRATE',
  'android.permission.WAKE_LOCK',
  'android.permission.FOREGROUND_SERVICE',
  'android.permission.FOREGROUND_SERVICE_MICROPHONE',
  'android.permission.POST_NOTIFICATIONS'
];

const FEATURES = [
  ['android.hardware.microphone', 'false'],
  ['android.hardware.camera', 'false'],
  ['android.hardware.camera.flash', 'false']
];

let manifest = readFileSync(manifestPath, 'utf8');

const missingPermissions = PERMISSIONS.filter(
  (name) => manifest.indexOf('android:name="' + name + '"') === -1
);

if (missingPermissions.length) {
  const lines = missingPermissions
    .map((name) => '    <uses-permission android:name="' + name + '" />')
    .join('\n');
  const anchor = manifest.indexOf('<application');
  if (anchor === -1) {
    console.error('[jarvis] could not find <application> in AndroidManifest.xml');
    process.exit(1);
  }
  manifest = manifest.slice(0, anchor) + lines + '\n\n' + manifest.slice(anchor);
}

const missingFeatures = FEATURES.filter(
  ([name]) => manifest.indexOf('android:name="' + name + '"') === -1
);

if (missingFeatures.length) {
  const lines = missingFeatures
    .map(([name, required]) => '    <uses-feature android:name="' + name + '" android:required="' + required + '" />')
    .join('\n');
  const anchor = manifest.indexOf('<application');
  manifest = manifest.slice(0, anchor) + lines + '\n\n' + manifest.slice(anchor);
}

if (manifest.indexOf('android:showWhenLocked="true"') === -1) {
  manifest = manifest.replace(
    'android:name=".MainActivity"',
    'android:name=".MainActivity"\n            android:showWhenLocked="true"\n            android:turnScreenOn="true"'
  );
}

if (manifest.indexOf('.MainActivity$JarvisService') === -1) {
  manifest = manifest.replace(
    '</activity>',
    '</activity>\n\n        <service\n            android:name=".MainActivity$JarvisService"\n            android:exported="false"\n            android:foregroundServiceType="microphone" />'
  );
}

writeFileSync(manifestPath, manifest);
console.log('[jarvis] AndroidManifest.xml updated');

/* ---------- 3. MainActivity ---------- */

const javaDir = join(androidDir, 'app', 'src', 'main', 'java', ...appId.split('.'));
mkdirSync(javaDir, { recursive: true });

const mainActivity = `package ${appId};

import android.Manifest;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.PermissionRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;

import androidx.core.app.ActivityCompat;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;

import java.util.ArrayList;
import java.util.List;

public class MainActivity extends BridgeActivity {

    private static final int JARVIS_PERMISSIONS = 4711;
    private static final String CHANNEL_ID = "jarvis_bg_channel";
    private static final int NOTIF_ID = 4712;

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        applyLockScreenFlags();
        requestJarvisPermissions();

        WebView webView = getBridge().getWebView();
        WebSettings settings = webView.getSettings();
        settings.setMediaPlaybackRequiresUserGesture(false);

        webView.addJavascriptInterface(new JarvisNativeBridge(), "JarvisNative");

        webView.setWebChromeClient(new BridgeWebChromeClient(getBridge()) {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isGranted(Manifest.permission.RECORD_AUDIO) || !isGranted(Manifest.permission.CAMERA)) {
                            requestJarvisPermissions();
                        }
                        request.grant(request.getResources());
                    }
                });
            }
        });

        startJarvisForegroundService();
    }

    @Override
    public void onPause() {
        super.onPause();
        try {
            WebView webView = getBridge().getWebView();
            if (webView != null) {
                webView.onResume();
                webView.resumeTimers();
            }
        } catch (Exception ignored) {
        }
    }

    private void applyLockScreenFlags() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true);
            setTurnScreenOn(true);
        }
        getWindow().addFlags(
            WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED |
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON |
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON
        );
    }

    private boolean isGranted(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestJarvisPermissions() {
        List<String> missing = new ArrayList<>();
        if (!isGranted(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO);
        if (!isGranted(Manifest.permission.CAMERA)) missing.add(Manifest.permission.CAMERA);
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !isGranted(Manifest.permission.POST_NOTIFICATIONS)) {
            missing.add(Manifest.permission.POST_NOTIFICATIONS);
        }
        if (!missing.isEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), JARVIS_PERMISSIONS);
        }
    }

    private void startJarvisForegroundService() {
        try {
            Intent serviceIntent = new Intent(this, JarvisService.class);
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(serviceIntent);
            } else {
                startService(serviceIntent);
            }
        } catch (Exception ignored) {
        }
    }

    private class JarvisNativeBridge {
        @JavascriptInterface
        public void startBackgroundService() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    startJarvisForegroundService();
                }
            });
        }

        @JavascriptInterface
        public void hideToBackground() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    moveTaskToBack(true);
                }
            });
        }

        @JavascriptInterface
        public void wakeScreen() {
            runOnUiThread(new Runnable() {
                @Override
                public void run() {
                    try {
                        PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
                        if (pm != null) {
                            PowerManager.WakeLock wl = pm.newWakeLock(
                                PowerManager.SCREEN_BRIGHT_WAKE_LOCK |
                                PowerManager.ACQUIRE_CAUSES_WAKEUP |
                                PowerManager.ON_AFTER_RELEASE,
                                "jarvis:screen_wake"
                            );
                            wl.acquire(10000);
                        }

                        applyLockScreenFlags();

                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                            KeyguardManager km = (KeyguardManager) getSystemService(Context.KEYGUARD_SERVICE);
                            if (km != null && km.isKeyguardLocked()) {
                                km.requestDismissKeyguard(MainActivity.this, null);
                            }
                        }

                        Intent wakeIntent = new Intent(MainActivity.this, MainActivity.class);
                        wakeIntent.addFlags(
                            Intent.FLAG_ACTIVITY_NEW_TASK |
                            Intent.FLAG_ACTIVITY_REORDER_TO_FRONT |
                            Intent.FLAG_ACTIVITY_SINGLE_TOP
                        );
                        startActivity(wakeIntent);
                    } catch (Exception ignored) {
                    }
                }
            });
        }
    }

    public static class JarvisService extends Service {
        private PowerManager.WakeLock cpuWakeLock;

        @Override
        public void onCreate() {
            super.onCreate();
            createChannel();
            Notification notif = buildNotification();
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE);
            } else {
                startForeground(NOTIF_ID, notif);
            }

            PowerManager pm = (PowerManager) getSystemService(Context.POWER_SERVICE);
            if (pm != null) {
                cpuWakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "jarvis:bg_listen");
                cpuWakeLock.setReferenceCounted(false);
                cpuWakeLock.acquire();
            }
        }

        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            return START_STICKY;
        }

        @Override
        public void onDestroy() {
            if (cpuWakeLock != null && cpuWakeLock.isHeld()) {
                cpuWakeLock.release();
            }
            super.onDestroy();
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        private void createChannel() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                NotificationChannel channel = new NotificationChannel(
                    CHANNEL_ID,
                    "J.A.R.V.I.S. Background Listening",
                    NotificationManager.IMPORTANCE_LOW
                );
                NotificationManager nm = getSystemService(NotificationManager.class);
                if (nm != null) nm.createNotificationChannel(channel);
            }
        }

        private Notification buildNotification() {
            Intent openIntent = new Intent(this, MainActivity.class);
            openIntent.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_REORDER_TO_FRONT);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                flags |= PendingIntent.FLAG_IMMUTABLE;
            }
            PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent, flags);

            return new NotificationCompat.Builder(this, CHANNEL_ID)
                .setContentTitle("J.A.R.V.I.S. Active")
                .setContentText("Listening for \\"Jarvis\\" or double-snap")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
        }
    }
}
`;

writeFileSync(join(javaDir, 'MainActivity.java'), mainActivity);
console.log('[jarvis] MainActivity.java installed at ' + join('android/app/src/main/java', ...appId.split('.'), 'MainActivity.java'));
