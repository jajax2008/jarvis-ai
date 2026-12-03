#!/usr/bin/env node
/*
 * J.A.R.V.I.S. Android build preparation (idempotent).
 *
 * 1. Copies every web asset the shell needs (index.html, manifest.json, sw.js and
 *    both icons) into www/, which is Capacitor's webDir.
 * 2. Installs the native shell sources from native/android into the Capacitor
 *    Android project: AndroidManifest.xml, MainActivity, JarvisService, the snap
 *    detector, the speech listener, the boot receiver and the fullscreen theme.
 *
 * Running this twice produces identical files, so CI can call it on every build
 * and a freshly generated `npx cap add android` project is patched the same way.
 */
import { copyFileSync, existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const appId = 'com.jarvis.assistant';

const WEB_FILES = ['index.html', 'manifest.json', 'sw.js', 'icon-192.png', 'icon-512.png'];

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
 * `npx cap add android` always ends up with the same permissions, service,
 * receiver and lock screen attributes.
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

  const sources = ['MainActivity.java', 'JarvisService.java', 'SnapDetector.java', 'SpeechListener.java', 'BootReceiver.java'];
  for (const file of sources) {
    const from = join(root, 'native', 'android', file);
    if (!existsSync(from)) {
      console.error('[jarvis] missing native source: ' + file);
      process.exit(1);
    }
    copyFileSync(from, join(javaDir, file));
  }
  console.log('[jarvis] installed ' + sources.length + ' native sources into ' + join('android/app/src/main/java', ...appId.split('.')));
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

/**
 * The Android project and the Worker both read the same two values; keep the
 * Capacitor config honest even if a generated project drifted.
 */
function writeCapacitorConfig() {
  const target = join(root, 'android', 'app', 'src', 'main', 'assets', 'capacitor.config.json');
  if (!existsSync(dirname(target))) return;

  const source = join(root, 'capacitor.config.json');
  if (!existsSync(source)) return;

  // `cap sync` writes this copy itself; only fill it in when it is absent so a
  // sync in progress is never clobbered.
  if (existsSync(target)) return;
  writeFileSync(target, readFileSync(source, 'utf8'));
}

copyWebAssets();
const ready = writeManifest();

if (ready) {
  writeJavaSources();
  writeTheme();
  writeCapacitorConfig();
} else {
  console.log('[jarvis] web assets are ready; re-run after "npx cap add android"');
}
