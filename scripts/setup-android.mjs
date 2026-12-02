#!/usr/bin/env node
/*
 * Idempotent Android setup for J.A.R.V.I.S.
 *
 * - copies the web shell into www/ (Capacitor's webDir)
 * - guarantees the Android permissions the WebView needs
 * - installs a MainActivity that auto-grants microphone/camera capture to the
 *   WebView, so getUserMedia + SpeechRecognition are never silently blocked
 *
 * Safe to run on every build: files are rewritten with identical content.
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
  'android.permission.VIBRATE'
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

writeFileSync(manifestPath, manifest);
console.log('[jarvis] AndroidManifest.xml permissions in place');

/* ---------- 3. MainActivity ---------- */

const javaDir = join(androidDir, 'app', 'src', 'main', 'java', ...appId.split('.'));
mkdirSync(javaDir, { recursive: true });

const mainActivity = `package ${appId};

import android.Manifest;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.webkit.PermissionRequest;

import androidx.core.app.ActivityCompat;
import androidx.core.content.ContextCompat;

import com.getcapacitor.BridgeActivity;
import com.getcapacitor.BridgeWebChromeClient;

import java.util.ArrayList;
import java.util.List;

/**
 * J.A.R.V.I.S. shell.
 *
 * Android WebView refuses getUserMedia and SpeechRecognition unless the host
 * app both holds the runtime permission and grants the page's PermissionRequest.
 * Nothing prompts on its own here, so the microphone and camera are requested on
 * launch and every capture request from the WebView is granted outright.
 */
public class MainActivity extends BridgeActivity {

    private static final int JARVIS_PERMISSIONS = 4711;

    private static final String[] RUNTIME_PERMISSIONS = {
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.CAMERA
    };

    @Override
    public void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);

        requestJarvisPermissions();

        getBridge().getWebView().setWebChromeClient(new BridgeWebChromeClient(getBridge()) {
            @Override
            public void onPermissionRequest(final PermissionRequest request) {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isGranted(Manifest.permission.RECORD_AUDIO) || !isGranted(Manifest.permission.CAMERA)) {
                            requestJarvisPermissions();
                        }
                        // audio capture (mic) and video capture (torch) go straight through
                        request.grant(request.getResources());
                    }
                });
            }
        });
    }

    private boolean isGranted(String permission) {
        return ContextCompat.checkSelfPermission(this, permission) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestJarvisPermissions() {
        List<String> missing = new ArrayList<>();
        for (String permission : RUNTIME_PERMISSIONS) {
            if (!isGranted(permission)) {
                missing.add(permission);
            }
        }
        if (!missing.isEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toArray(new String[0]), JARVIS_PERMISSIONS);
        }
    }
}
`;

writeFileSync(join(javaDir, 'MainActivity.java'), mainActivity);
console.log('[jarvis] MainActivity.java installed at ' + join('android/app/src/main/java', ...appId.split('.'), 'MainActivity.java'));
