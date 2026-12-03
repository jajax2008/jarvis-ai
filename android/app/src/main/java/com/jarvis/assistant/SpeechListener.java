package com.jarvis.assistant;

import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.speech.RecognitionListener;
import android.speech.RecognizerIntent;
import android.speech.SpeechRecognizer;
import android.util.Log;

import java.util.ArrayList;

/**
 * One {@link SpeechRecognizer} session, optionally self-restarting.
 *
 * <p>{@code loop = true} keeps a standby session alive for the "Jarvis" wake
 * word; {@code loop = false} is a single command turn. Only one instance is ever
 * allowed to run at a time — the microphone belongs to exactly one owner — so
 * the service stops the wake listener before a command session starts and stops
 * the command session before the wake listener comes back.</p>
 */
final class SpeechListener {

    interface Callback {
        void onHeard(String text, boolean partial);

        void onError(String code);

        void onEnded();
    }

    private static final String TAG = "JarvisSpeech";
    private static final long LOOP_RESTART_MS = 400L;
    private static final long BUSY_RESTART_MS = 1200L;

    private final Context context;
    private final boolean loop;
    private final Callback callback;
    private final Handler handler = new Handler(Looper.getMainLooper());

    private SpeechRecognizer recognizer;
    private boolean running;
    private boolean sessionEnded = true;
    private long restartDelay = LOOP_RESTART_MS;
    private String lastPartial = "";

    private final Runnable startRunnable = new Runnable() {
        @Override
        public void run() {
            listen();
        }
    };

    private final RecognitionListener recognitionListener = new RecognitionListener() {
        @Override
        public void onReadyForSpeech(Bundle params) {
        }

        @Override
        public void onBeginningOfSpeech() {
        }

        @Override
        public void onRmsChanged(float rmsdB) {
        }

        @Override
        public void onBufferReceived(byte[] buffer) {
        }

        @Override
        public void onEndOfSpeech() {
        }

        @Override
        public void onError(int error) {
            lastPartial = "";
            String code = mapError(error);
            Log.d(TAG, "recognizer error " + error + " (" + code + ")");
            if (error == SpeechRecognizer.ERROR_RECOGNIZER_BUSY) {
                restartDelay = BUSY_RESTART_MS;
            }
            if (error == SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS
                    || error == SpeechRecognizer.ERROR_CLIENT
                    || error == SpeechRecognizer.ERROR_SERVER) {
                deliverError(code);
            }
            endSession();
        }

        @Override
        public void onResults(Bundle results) {
            ArrayList<String> matches = results == null
                    ? null
                    : results.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            lastPartial = "";
            if (matches != null && !matches.isEmpty()) {
                StringBuilder joined = new StringBuilder();
                for (int i = 0; i < matches.size(); i++) {
                    String line = matches.get(i);
                    if (line == null || line.length() == 0) continue;
                    if (joined.length() > 0) joined.append(" | ");
                    joined.append(line.trim());
                }
                if (joined.length() > 0) {
                    deliverHeard(joined.toString(), false);
                }
            }
            endSession();
        }

        @Override
        public void onPartialResults(Bundle partialResults) {
            ArrayList<String> matches = partialResults == null
                    ? null
                    : partialResults.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION);
            if (matches == null || matches.isEmpty()) return;
            String text = matches.get(0);
            if (text == null) return;
            text = text.trim();
            if (text.length() == 0 || text.equals(lastPartial)) return;
            lastPartial = text;
            deliverHeard(text, true);
        }

        @Override
        public void onEvent(int eventType, Bundle params) {
        }
    };

    SpeechListener(Context context, boolean loop, Callback callback) {
        this.context = context.getApplicationContext();
        this.loop = loop;
        this.callback = callback;
    }

    void start() {
        if (running) return;
        running = true;
        restartDelay = LOOP_RESTART_MS;
        handler.post(startRunnable);
    }

    void stop() {
        running = false;
        handler.removeCallbacks(startRunnable);
        teardown();
    }

    private void listen() {
        if (!running) return;

        if (!SpeechRecognizer.isRecognitionAvailable(context)) {
            running = false;
            deliverError("unsupported");
            return;
        }

        if (recognizer == null) {
            try {
                recognizer = SpeechRecognizer.createSpeechRecognizer(context);
                recognizer.setRecognitionListener(recognitionListener);
            } catch (Throwable error) {
                Log.w(TAG, "cannot create recognizer", error);
                recognizer = null;
                running = false;
                deliverError("unsupported");
                return;
            }
        }

        sessionEnded = false;
        lastPartial = "";

        try {
            recognizer.startListening(buildIntent());
        } catch (Throwable error) {
            Log.w(TAG, "startListening failed", error);
            teardown();
            running = false;
            deliverError("busy");
        }
    }

    private Intent buildIntent() {
        Intent intent = new Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM);
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-GB");
        intent.putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-GB");
        intent.putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true);
        intent.putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 3);
        intent.putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.getPackageName());
        return intent;
    }

    private void deliverHeard(String text, boolean partial) {
        Callback target = callback;
        if (target == null) return;
        try {
            target.onHeard(text, partial);
        } catch (Throwable error) {
            Log.w(TAG, "callback failed", error);
        }
    }

    private void deliverError(String code) {
        Callback target = callback;
        if (target == null) return;
        try {
            target.onError(code);
        } catch (Throwable error) {
            Log.w(TAG, "callback failed", error);
        }
    }

    private void endSession() {
        if (sessionEnded) return;
        sessionEnded = true;
        Callback target = callback;
        if (target != null) {
            try {
                target.onEnded();
            } catch (Throwable error) {
                Log.w(TAG, "callback failed", error);
            }
        }
        if (running && loop) {
            handler.postDelayed(startRunnable, restartDelay);
        } else {
            running = false;
        }
    }

    private void teardown() {
        SpeechRecognizer current = recognizer;
        recognizer = null;
        if (current == null) return;
        try {
            current.cancel();
        } catch (Throwable ignored) {
            /* nothing was listening */
        }
        try {
            current.destroy();
        } catch (Throwable ignored) {
            /* already destroyed */
        }
    }

    private static String mapError(int error) {
        switch (error) {
            case SpeechRecognizer.ERROR_AUDIO:
                return "audio";
            case SpeechRecognizer.ERROR_CLIENT:
                return "client";
            case SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS:
                return "permission";
            case SpeechRecognizer.ERROR_NETWORK:
            case SpeechRecognizer.ERROR_NETWORK_TIMEOUT:
                return "network";
            case SpeechRecognizer.ERROR_NO_MATCH:
                return "no-match";
            case SpeechRecognizer.ERROR_RECOGNIZER_BUSY:
                return "busy";
            case SpeechRecognizer.ERROR_SERVER:
                return "server";
            case SpeechRecognizer.ERROR_SPEECH_TIMEOUT:
                return "no-speech";
            default:
                return "error";
        }
    }
}
