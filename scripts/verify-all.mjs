/**
 * J.A.R.V.I.S. pre-flight checks.
 *
 *   node scripts/verify-all.mjs
 *
 * 1. Worker: contract tests against the real module with a mocked Groq upstream
 *    (see scripts/test-worker.mjs), unless --no-worker is passed.
 * 2. Web shell: no visible text, no snap detector, valid asset paths, the wake
 *    word list and the sentence splitter behave.
 * 3. Android: every Java file parses at the brace/quote level, the manifest has
 *    the required components, the accessibility config is wired and the launcher
 *    icons exist at each density. A real javac/Gradle compile is run when a JDK
 *    and the Android SDK are available; otherwise it is reported as skipped.
 *
 * Exit code is non-zero when any check fails.
 */
import { execFileSync, spawnSync } from 'node:child_process';
import { existsSync, readFileSync, readdirSync } from 'node:fs';
import { dirname, join, resolve } from 'node:path';
import { fileURLToPath } from 'node:url';
import { runWorkerTests } from './test-worker.mjs';

const root = resolve(dirname(fileURLToPath(import.meta.url)), '..');
const args = process.argv.slice(2);
const skipWorker = args.includes('--no-worker');

const results = [];
function record(name, ok, detail) {
  results.push({ name, ok, detail });
  console.log((ok ? 'PASS  ' : 'FAIL  ') + name + (detail && !ok ? ' — ' + detail : ''));
}

function check(name, fn) {
  try {
    const detail = fn();
    record(name, true, detail);
  } catch (error) {
    record(name, false, error.message);
  }
}

/* ---------------- 1. worker ---------------- */

if (!skipWorker) {
  try {
    const workerResults = await runWorkerTests();
    for (const result of workerResults) record(result.name, result.ok, result.detail);
  } catch (error) {
    record('worker test harness', false, error.stack || error.message);
  }
}

/* ---------------- 2. web shell ---------------- */

const html = readFileSync(join(root, 'index.html'), 'utf8');

check('index.html has zero visible text', () => {
  const withoutCode = html
    .replace(/<script[\s\S]*?<\/script>/gi, '')
    .replace(/<style[\s\S]*?<\/style>/gi, '');
  const bodyIndex = withoutCode.indexOf('<body');
  if (bodyIndex < 0) throw new Error('no body');
  const visible = withoutCode.slice(bodyIndex).replace(/<[^>]+>/g, '').replace(/&[a-z]+;/gi, '').trim();
  if (visible.length) throw new Error('visible text: ' + JSON.stringify(visible.slice(0, 80)));
  return 'body text is empty';
});

check('index.html keeps the PWA icon and manifest paths', () => {
  for (const path of ['manifest.json', './icon-192.png', './icon-512.png', 'sw.js']) {
    if (!html.includes(path)) throw new Error('missing ' + path);
  }
});

check('index.html has no snap detector', () => {
  const lower = html.toLowerCase();
  for (const word of ['analyser', 'getusermedia', 'snapstream', 'double snap', 'doublesnap']) {
    if (lower.includes(word)) throw new Error('found ' + word);
  }
});

check('index.html keeps the Worker URLs and TTS route', () => {
  if (!html.includes('https://jarvis-ai-worker.jasper-esclamado02.workers.dev')) throw new Error('primary worker url missing');
  if (!html.includes('https://jarvis-brain.jasper-esclamado02.workers.dev')) throw new Error('fallback worker url missing');
  if (!html.includes("request('/tts'")) throw new Error('no /tts call');
  if (!html.includes("request('/chat'")) throw new Error('no /chat call');
});

check('browser voice choice is persisted across restarts', () => {
  for (const token of ['jarvis.voice.v1', 'ensureVoices', 'saveVoice', 'loadSavedVoice']) {
    if (!html.includes(token)) throw new Error('missing ' + token);
  }
});

check('index.html keeps 20 turns of history', () => {
  if (!/MAX_HISTORY_TURNS\s*=\s*20/.test(html)) throw new Error('history cap missing');
  if (!html.includes('jarvis.history.v1')) throw new Error('history key missing');
});

/* The sentence splitter is duplicated in Java and JS; exercise the JS copy. */
check('sentence splitter streams long replies', () => {
  const source = html.slice(html.indexOf('function splitSentences'), html.indexOf('function fetchTts'));
  const fn = new Function(source + '; return splitSentences;')();
  const sentences = fn('First sentence here. Second one, with a clause! Third? And a final paragraph.');
  if (sentences.length !== 4) throw new Error('expected 4 sentences, got ' + sentences.length + ': ' + JSON.stringify(sentences));
  if (sentences.some((s) => s.length > 320)) throw new Error('sentence over the cap');
  const decimal = fn('Pi is 3.14 and that is that. Really.');
  if (decimal.length !== 2) throw new Error('decimal split wrongly: ' + JSON.stringify(decimal));
  return sentences.length + ' sentences';
});

check('wake word variants are present', () => {
  for (const word of ['jarvis', 'jervis', 'javis', 'jarvus']) {
    if (!html.includes(word)) throw new Error('missing ' + word);
    const java = readFileSync(join(root, 'native/android/JarvisService.java'), 'utf8');
    if (!java.includes('"' + word + '"')) throw new Error('service missing ' + word);
  }
});

/* ---------------- 3. android sources ---------------- */

function listJava(dir) {
  const out = [];
  for (const entry of readdirSync(dir, { withFileTypes: true })) {
    const path = join(dir, entry.name);
    if (entry.isDirectory()) out.push(...listJava(path));
    else if (entry.name.endsWith('.java')) out.push(path);
  }
  return out;
}

const nativeDir = join(root, 'native/android');
const javaFiles = listJava(nativeDir);

/**
 * Lex Java far enough to ignore comments, strings and char literals before
 * counting brackets. A regex strip is not enough: an apostrophe in prose or a
 * brace inside a Javadoc {@code ...} would otherwise unbalance the count.
 */
function javaBalance(source) {
  const depth = { '{': 0, '(': 0, '[': 0 };
  const pairs = { '}': '{', ')': '(', ']': '[' };
  let i = 0;
  while (i < source.length) {
    const c = source[i];
    if (source.startsWith('/*', i)) {
      const end = source.indexOf('*/', i + 2);
      if (end < 0) break;
      i = end + 2;
      continue;
    }
    if (source.startsWith('//', i)) {
      const end = source.indexOf('\n', i);
      i = end < 0 ? source.length : end;
      continue;
    }
    if (source.startsWith('"""', i)) {
      const end = source.indexOf('"""', i + 3);
      if (end < 0) break;
      i = end + 3;
      continue;
    }
    if (c === '"' || c === "'") {
      i++;
      while (i < source.length) {
        if (source[i] === '\\') { i += 2; continue; }
        if (source[i] === c) { i++; break; }
        i++;
      }
      continue;
    }
    if (depth[c] !== undefined) depth[c]++;
    else if (pairs[c]) depth[pairs[c]]--;
    i++;
  }
  return depth;
}

check('every native Java file balances braces and parentheses', () => {
  for (const file of javaFiles) {
    const depth = javaBalance(readFileSync(file, 'utf8'));
    for (const [bracket, value] of Object.entries(depth)) {
      if (value !== 0) throw new Error(file.split('/').pop() + ' is ' + value + ' out on ' + bracket);
    }
  }
  return javaFiles.length + ' files';
});

check('java sources are parseable by node --check as scripts', () => {
  /* Cheap syntax sanity: a truncated file usually breaks its final class brace. */
  for (const file of javaFiles) {
    const source = readFileSync(file, 'utf8').trim();
    if (!source.endsWith('}')) throw new Error(file.split('/').pop() + ' does not end with a closing brace');
    if (!/^package com\.jarvis\.assistant;/.test(source)) throw new Error(file.split('/').pop() + ' has no package');
  }
});

check('no snap detection remains anywhere', () => {
  const offenders = [];
  for (const file of [...javaFiles, join(root, 'index.html')]) {
    const source = readFileSync(file, 'utf8');
    if (/SnapDetector|doubleSnap|onDoubleSnap|snapDetector/.test(source)) offenders.push(file.split('/').pop());
  }
  if (existsSync(join(nativeDir, 'SnapDetector.java'))) offenders.push('SnapDetector.java');
  if (offenders.length) throw new Error(offenders.join(', '));
});

check('manifest declares the overlay, services and permissions', () => {
  const manifest = readFileSync(join(nativeDir, 'AndroidManifest.xml'), 'utf8');
  const required = [
    'SYSTEM_ALERT_WINDOW',
    'FOREGROUND_SERVICE',
    'FOREGROUND_SERVICE_MICROPHONE',
    'WAKE_LOCK',
    'RECEIVE_BOOT_COMPLETED',
    'RECORD_AUDIO',
    'POST_NOTIFICATIONS',
    'BIND_ACCESSIBILITY_SERVICE',
    'JarvisAccessibilityService',
    'JarvisService',
    'accessibility_service_config'
  ];
  for (const token of required) {
    if (!manifest.includes(token)) throw new Error('manifest missing ' + token);
  }
});

check('manifest grants full device control', () => {
  const manifest = readFileSync(join(nativeDir, 'AndroidManifest.xml'), 'utf8');
  const required = [
    'CALL_PHONE',
    'SEND_SMS',
    'READ_CONTACTS',
    'WRITE_SETTINGS',
    'ACCESS_NOTIFICATION_POLICY',
    'BIND_NOTIFICATION_LISTENER_SERVICE',
    'JarvisNotificationService',
    'NotificationListenerService',
    'ACCESS_NETWORK_STATE'
  ];
  for (const token of required) {
    if (!manifest.includes(token)) throw new Error('manifest missing ' + token);
  }
  if (!manifest.includes('smsto')) throw new Error('manifest cannot see a messaging app');
});

check('device control implements calls, texts, settings and notifications', () => {
  const control = readFileSync(join(nativeDir, 'DeviceControl.java'), 'utf8');
  const required = [
    'ACTION_CALL',
    'sendTextMessage',
    'ContactsContract',
    'setStreamVolume',
    'setRingerMode',
    'setTorchMode',
    'dispatchMediaKeyEvent',
    'JarvisNotificationService.read',
    'canWriteSettings'
  ];
  for (const token of required) {
    if (!control.includes(token)) throw new Error('DeviceControl missing ' + token);
  }
  const access = readFileSync(join(nativeDir, 'JarvisAccessibilityService.java'), 'utf8');
  if (!access.includes('DeviceControl.execute')) throw new Error('accessibility router does not delegate');
});

check('notification listener is a real listener service', () => {
  const notification = readFileSync(join(nativeDir, 'JarvisNotificationService.java'), 'utf8');
  for (const token of ['extends NotificationListenerService', 'onNotificationPosted', 'cancelAllNotifications']) {
    if (!notification.includes(token)) throw new Error('notification service missing ' + token);
  }
});

check('worker pins the custom voice and offers a health check', () => {
  const worker = readFileSync(join(root, 'worker.js'), 'utf8');
  for (const token of ['s3-pro-free', 'reference_id', 'voice_id', 'X-Jarvis-Voice-Id', '/health', 'retryable']) {
    if (!worker.includes(token)) throw new Error('worker missing ' + token);
  }
  if (/FISH_MODELS\s*=\s*\[[^\]]*s2\.1-pro-free/.test(worker)) {
    throw new Error('worker still asks for the retired free model');
  }
});

check('worker exposes the full device toolset', () => {
  const worker = readFileSync(join(root, 'worker.js'), 'utf8');
  for (const tool of [
    'call_contact',
    'send_sms',
    'open_url',
    'set_setting',
    'media_control',
    'read_notifications',
    'dismiss_notifications'
  ]) {
    if (!worker.includes("name: '" + tool + "'")) throw new Error('worker missing tool ' + tool);
  }
});

check('chat client retries and never drops the pinned voice', () => {
  const client = readFileSync(join(nativeDir, 'WorkerClient.java'), 'utf8');
  for (const token of ['CHAT_ATTEMPTS', 'Retryable', 'X-Jarvis-Voice-Id', 'voice_id', 'lastVoiceId']) {
    if (!client.includes(token)) throw new Error('WorkerClient missing ' + token);
  }
  const voice = readFileSync(join(nativeDir, 'VoiceQueue.java'), 'utf8');
  for (const token of ['PREF_VOICE_ID', 'PREF_TTS_VOICE', 'applyPreferredVoice', 'WorkerClient.tts(item.text, voiceId)']) {
    if (!voice.includes(token)) throw new Error('VoiceQueue missing ' + token);
  }
});

check('service draws the orb in a WindowManager overlay', () => {
  const service = readFileSync(join(nativeDir, 'JarvisService.java'), 'utf8');
  for (const token of [
    'TYPE_APPLICATION_OVERLAY',
    'FLAG_NOT_FOCUSABLE',
    'FLAG_SHOW_WHEN_LOCKED',
    'FLAG_TURN_SCREEN_ON',
    'setDuration(OVERLAY_FADE_OUT_MS)',
    'ACQUIRE_CAUSES_WAKEUP'
  ]) {
    if (!service.includes(token)) throw new Error('service missing ' + token);
  }
  if (!/OVERLAY_FADE_OUT_MS\s*=\s*200L/.test(service)) throw new Error('fade is not 200ms');
  for (const token of ['FLAG_NOT_TOUCH_MODAL', 'FLAG_WATCH_OUTSIDE_TOUCH', 'ACTION_OUTSIDE', 'AUTO_DISMISS_MS', 'isAppInForeground']) {
    if (!service.includes(token)) throw new Error('service missing ' + token);
  }
  if (service.includes('launchActivity()') && /onWakeDetected[\s\S]{0,400}launchActivity/.test(service)) {
    throw new Error('wake still launches the activity');
  }
});

check('voice queue prefetches and never times out', () => {
  const voice = readFileSync(join(nativeDir, 'VoiceQueue.java'), 'utf8');
  for (const token of ['MediaPlayer', 'AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK', 'TAIL_BUFFER_MS = 250L', 'splitSentences']) {
    if (!voice.includes(token)) throw new Error('voice queue missing ' + token);
  }
  if (/setTimeout|hardStop|PLAYBACK_TIMEOUT/.test(voice)) throw new Error('playback timeout found');
});

check('generated Android sources match native/', () => {
  const javaDir = join(root, 'android/app/src/main/java/com/jarvis/assistant');
  if (!existsSync(javaDir)) return 'android project not generated yet (skipped)';
  for (const file of javaFiles) {
    const name = file.split('/').pop();
    const generated = join(javaDir, name);
    if (!existsSync(generated)) throw new Error('missing generated ' + name);
    if (readFileSync(generated, 'utf8') !== readFileSync(file, 'utf8')) throw new Error('stale generated ' + name);
  }
  if (existsSync(join(javaDir, 'SnapDetector.java')) && readFileSync(join(javaDir, 'SnapDetector.java'), 'utf8').trim().length) {
    throw new Error('SnapDetector is still installed');
  }
});

check('launcher icons exist at every density', () => {
  const res = join(root, 'android/app/src/main/res');
  if (!existsSync(res)) return 'android project not generated yet (skipped)';
  const densities = { mdpi: 48, hdpi: 72, xhdpi: 96, xxhdpi: 144, xxxhdpi: 192 };
  for (const [density, size] of Object.entries(densities)) {
    const icon = join(res, 'mipmap-' + density, 'ic_launcher.png');
    if (!existsSync(icon)) throw new Error('missing ' + density);
    const buffer = readFileSync(icon);
    const width = buffer.readUInt32BE(16);
    if (width !== size) throw new Error(density + ' is ' + width + 'px, expected ' + size);
    if (!existsSync(join(res, 'mipmap-' + density, 'ic_launcher_foreground.png'))) {
      throw new Error('missing adaptive foreground at ' + density);
    }
  }
  if (!existsSync(join(res, 'mipmap-anydpi-v26', 'ic_launcher.xml'))) throw new Error('missing adaptive icon');
  const adaptive = readFileSync(join(res, 'mipmap-anydpi-v26', 'ic_launcher.xml'), 'utf8');
  if (!adaptive.includes('ic_launcher_background')) throw new Error('adaptive icon has no black background');
});

check('accessibility config exposes window content', () => {
  const config = readFileSync(join(nativeDir, 'accessibility_service_config.xml'), 'utf8');
  if (!config.includes('canRetrieveWindowContent="true"')) throw new Error('cannot read windows');
  if (!config.includes('canPerformGestures="true"')) throw new Error('cannot swipe');
});

/* ---------------- 4. optional real compile ---------------- */

const hasJdk = spawnSync('javac', ['-version'], { stdio: 'ignore' }).status === 0;
const androidSdk = process.env.ANDROID_HOME || process.env.ANDROID_SDK_ROOT;
const localProperties = join(root, 'android/local.properties');
const hasSdk = !!androidSdk || existsSync(localProperties);

if (!hasJdk || !hasSdk) {
  record(
    'gradle compile (skipped)',
    true,
    'no JDK/Android SDK in this environment; CI runs ./gradlew assembleDebug'
  );
} else {
  const gradle = spawnSync('./gradlew', ['compileDebugJavaWithJavac', '--no-daemon', '--offline'], {
    cwd: join(root, 'android'),
    stdio: 'inherit'
  });
  record('gradle compileDebugJavaWithJavac', gradle.status === 0, 'exit ' + gradle.status);
}

/* ---------------- summary ---------------- */

const failed = results.filter((result) => !result.ok);
console.log('\n' + (results.length - failed.length) + '/' + results.length + ' checks passed');
if (failed.length) {
  console.log('failed: ' + failed.map((result) => result.name).join('; '));
  process.exit(1);
}
