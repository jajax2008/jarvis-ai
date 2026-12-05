#!/usr/bin/env node
/*
 * J.A.R.V.I.S. Android build preparation (idempotent).
 *
 * 1. Copies every web asset the shell needs (index.html, manifest.json, sw.js and
 *    both icons) into www/, which is Capacitor's webDir.
 * 2. Installs the native shell from native/android into the Capacitor Android
 *    project: AndroidManifest.xml, the activity, the standby service, the
 *    accessibility service and its config, the speech listener, the orb, the
 *    voice queue, the worker client, the boot receiver and the fullscreen theme.
 * 3. Generates every launcher icon density (plus the adaptive icon) from the PWA
 *    icon, so the APK carries the exact same logo as the installed web app.
 *
 * Running this twice produces identical files, so CI can call it on every build
 * and a freshly generated `npx cap add android` project is patched the same way.
 */
import { copyFileSync, existsSync, mkdirSync, readFileSync, unlinkSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { generateLauncherIcons } from './lib/icons.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const appId = 'com.jarvis.assistant';

const WEB_FILES = ['index.html', 'manifest.json', 'sw.js', 'icon-192.png', 'icon-512.png'];

const JAVA_SOURCES = [
  'MainActivity.java',
  'JarvisService.java',
  'JarvisAccessibilityService.java',
  'JarvisNotificationService.java',
  'DeviceControl.java',
  'SpeechListener.java',
  'VoiceQueue.java',
  'OrbOverlayView.java',
  'WorkerClient.java',
  'BootReceiver.java'
];

const STRINGS = {
  accessibility_service_label: 'J.A.R.V.I.S. control',
  accessibility_service_summary: 'Lets J.A.R.V.I.S. open apps, tap, scroll, type and read the screen',
  accessibility_service_description:
    'J.A.R.V.I.S. uses accessibility to carry out the actions you ask for by voice: open an app, tap a visible button, scroll, type into a field or read the screen aloud.'
};

function copyWebAssets() {
  const www = join(root, 'www');
  mkdirSync(www, { recursive: true });

  const missing = [];
  for (const file of WEB_FILES) {
    const from = join(root, file);
    if (!existsSync(from)) {
      missing.push(file);
      continue;
    }
    copyFileSync(from, join(www, file));
  }

  if (missing.length) {
    console.error('[jarvis] missing web assets: ' + missing.join(', '));
    process.exit(1);
  }
  console.log('[jarvis] copied ' + WEB_FILES.length + ' web assets into www/');
}

/**
 * The manifest is generated rather than patched so a project produced by
 * `npx cap add android` always ends up with the same permissions, services and
 * lock screen attributes.
 */
function writeManifest() {
  const target = join(root, 'android', 'app', 'src', 'main', 'AndroidManifest.xml');
  if (!existsSync(target)) {
    console.warn('[jarvis] android project not generated yet — run "npx cap add android" first');
    return false;
  }
  copyFileSync(join(root, 'native', 'android', 'AndroidManifest.xml'), target);
  console.log('[jarvis] AndroidManifest.xml installed');
  return true;
}

function writeJavaSources() {
  const javaDir = join(root, 'android', 'app', 'src', 'main', 'java', ...appId.split('.'));
  mkdirSync(javaDir, { recursive: true });

  for (const file of JAVA_SOURCES) {
    const from = join(root, 'native', 'android', file);
    if (!existsSync(from)) {
      console.error('[jarvis] missing native source: ' + file);
      process.exit(1);
    }
    copyFileSync(from, join(javaDir, file));
  }

  /* The old snap detector must not linger in a project generated earlier. */
  const stale = join(javaDir, 'SnapDetector.java');
  if (existsSync(stale)) {
    unlinkSync(stale);
    console.log('[jarvis] removed the obsolete SnapDetector');
  }

  console.log('[jarvis] installed ' + JAVA_SOURCES.length + ' native sources into ' + join('android/app/src/main/java', ...appId.split('.')));
}

function writeAccessibilityConfig() {
  const xmlDir = join(root, 'android', 'app', 'src', 'main', 'res', 'xml');
  mkdirSync(xmlDir, { recursive: true });
  copyFileSync(
    join(root, 'native', 'android', 'accessibility_service_config.xml'),
    join(xmlDir, 'accessibility_service_config.xml')
  );
  console.log('[jarvis] accessibility service config installed');
}

/** Merge the service strings into the generated values/strings.xml. */
function writeStrings() {
  const target = join(root, 'android', 'app', 'src', 'main', 'res', 'values', 'strings.xml');
  if (!existsSync(target)) {
    console.warn('[jarvis] res/values/strings.xml missing — skipping strings');
    return;
  }

  let xml = readFileSync(target, 'utf8');
  for (const [name, value] of Object.entries(STRINGS)) {
    if (xml.includes('name="' + name + '"')) continue;
    xml = xml.replace('</resources>', '    <string name="' + name + '">' + value + '</string>\n</resources>');
  }
  writeFileSync(target, xml);
  console.log('[jarvis] accessibility strings installed');
}

function writeTheme() {
  const target = join(root, 'android', 'app', 'src', 'main', 'res', 'values', 'styles.xml');
  if (!existsSync(dirname(target))) {
    console.warn('[jarvis] res/values missing — skipping theme');
    return;
  }
  copyFileSync(join(root, 'native', 'android', 'styles.xml'), target);
  console.log('[jarvis] fullscreen theme installed');
}

/** The PWA icon becomes the launcher icon at every density. */
function writeIcons() {
  const resDir = join(root, 'android', 'app', 'src', 'main', 'res');
  if (!existsSync(resDir)) {
    console.warn('[jarvis] res/ missing — skipping launcher icons');
    return;
  }

  const candidates = ['icon-512.png', 'icon-192.png'];
  const source = candidates.map((file) => join(root, file)).find((path) => existsSync(path));
  if (!source) {
    console.error('[jarvis] no PWA icon found (icon-512.png / icon-192.png)');
    process.exit(1);
  }

  const written = generateLauncherIcons(resDir, source);
  console.log('[jarvis] generated ' + written.length + ' launcher icon files from ' + source.split('/').pop());
}

/**
 * Keep the copy Capacitor reads in the Android project honest. `cap sync`
 * writes this itself; only fill it in when it is absent so a sync in progress
 * is never clobbered.
 */
function writeCapacitorConfig() {
  const target = join(root, 'android', 'app', 'src', 'main', 'assets', 'capacitor.config.json');
  if (!existsSync(dirname(target))) return;

  const source = join(root, 'capacitor.config.json');
  if (!existsSync(source)) return;
  if (existsSync(target)) return;
  writeFileSync(target, readFileSync(source, 'utf8'));
}

copyWebAssets();
const ready = writeManifest();

if (ready) {
  writeJavaSources();
  writeAccessibilityConfig();
  writeStrings();
  writeTheme();
  writeIcons();
  writeCapacitorConfig();
} else {
  console.log('[jarvis] web assets are ready; re-run after "npx cap add android"');
}
