package com.jarvis.assistant;

import android.content.Context;
import android.content.SharedPreferences;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.speech.tts.Voice;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * A single, persistent spoken queue.
 *
 * <p>Replies arrive as whole paragraphs, but Android playback is happiest with
 * small pieces. {@link #speak(String)} splits the text into sentences, downloads
 * each sentence's audio ahead of time on one background thread (so the next
 * sentence is ready while the current one plays) and plays them back-to-back
 * through one {@link MediaPlayer} at a time. There is no playback timeout at
 * all: a long answer plays to its final syllable, which is what stops Jarvis
 * from clipping mid-sentence.</p>
 *
 * <p>The microphone is only released after the last sentence plus a short
 * buffer, and audio focus is held for exactly that long so the reply is never
 * ducked away or echoed back into the recogniser.</p>
 */
final class VoiceQueue {

    interface Listener {
        void onIdle();

        void onSpeakingChanged(boolean speaking);
    }

    private static final String TAG = "JarvisVoice";
    private static final long TAIL_BUFFER_MS = 250L;
    private static final long MAX_SENTENCE_CHARS = 320L;
    private static final long REMOTE_RETRY_MS = 500L;

    /** The custom Fish voice id, pinned in SharedPreferences and reused forever. */
    static final String PREF_VOICE_ID = "voice_id";
    /** The device engine's chosen voice name, pinned for the offline fallback. */
    static final String PREF_TTS_VOICE = "tts_voice";

    private final Context context;
    private final SharedPreferences prefs;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService downloads = Executors.newSingleThreadExecutor();
    private final ArrayDeque<Item> queue = new ArrayDeque<>();

    private AudioManager audioManager;
    private AudioFocusRequest focusRequest;
    private MediaPlayer player;
    private TextToSpeech tts;
    private boolean ttsReady;
    private boolean speaking;
    private boolean stopped = true;
    private int pendingTts;
    private int fileCounter;
    private Listener listener;
    private String voiceId = "";
    private String ttsVoiceName = "";

    VoiceQueue(Context context) {
        this.context = context.getApplicationContext();
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
        this.prefs = this.context.getSharedPreferences("jarvis", Context.MODE_PRIVATE);
        this.voiceId = prefs.getString(PREF_VOICE_ID, "");
        this.ttsVoiceName = prefs.getString(PREF_TTS_VOICE, "");
    }

    void setListener(Listener target) {
        listener = target;
    }

    /**
     * Pin the custom voice. Called with the Worker's FISH_MODEL_ID or with the
     * id the Worker reported on the last sentence, so a restart can never drop
     * back to whatever voice Fish would pick on its own.
     */
    void setVoiceId(String value) {
        if (value == null) return;
        String trimmed = value.trim();
        if (trimmed.length() == 0 || trimmed.equals(voiceId)) return;
        voiceId = trimmed;
        try {
            prefs.edit().putString(PREF_VOICE_ID, trimmed).apply();
        } catch (Throwable error) {
            Log.w(TAG, "cannot persist the voice id", error);
        }
    }

    String getVoiceId() {
        return voiceId;
    }

    /** Replaces whatever is playing with this new reply. */
    void speak(String text) {
        List<String> sentences = splitSentences(text);
        if (sentences.isEmpty()) {
            notifyIdle();
            return;
        }

        stopPlayback(false);
        stopped = false;
        pendingTts = 0;

        for (String sentence : sentences) {
            Item item = new Item(sentence);
            queue.addLast(item);
            enqueueDownload(item);
        }
        pump();
    }

    void stop() {
        stopPlayback(true);
    }

    void shutdown() {
        stopPlayback(true);
        try {
            downloads.shutdownNow();
        } catch (Throwable ignored) {
            /* already gone */
        }
        releaseTts();
    }

    boolean isSpeaking() {
        return speaking;
    }

    /* ---------------- playback ---------------- */

    private void pump() {
        if (stopped) return;
        if (player != null || speaking) return;

        Item item = queue.pollFirst();
        if (item == null) {
            finish();
            return;
        }

        if (item.file != null && item.file.exists()) {
            playFile(item);
        } else if (item.failed || item.fallback) {
            speakWithTts(item.text);
        } else {
            /* not downloaded yet: put it back and wait for the download. */
            queue.addFirst(item);
        }
    }

    private void playFile(final Item item) {
        MediaPlayer next = new MediaPlayer();
        next.setAudioAttributes(new AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build());

        next.setOnPreparedListener(new MediaPlayer.OnPreparedListener() {
            @Override
            public void onPrepared(MediaPlayer mediaPlayer) {
                if (stopped) {
                    releasePlayer(mediaPlayer);
                    return;
                }
                requestAudioFocus();
                setSpeaking(true);
                mediaPlayer.start();
            }
        });

        next.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
            @Override
            public void onCompletion(MediaPlayer mediaPlayer) {
                releasePlayer(mediaPlayer);
                deleteQuietly(item.file);
                handler.post(new Runnable() {
                    @Override
                    public void run() {
                        if (stopped) return;
                        setSpeaking(false);
                        pump();
                    }
                });
            }
        });

        next.setOnErrorListener(new MediaPlayer.OnErrorListener() {
            @Override
            public boolean onError(MediaPlayer mediaPlayer, int what, int extra) {
                Log.w(TAG, "media error " + what + "/" + extra + ", using the device voice");
                releasePlayer(mediaPlayer);
                deleteQuietly(item.file);
                item.file = null;
                item.failed = true;
                speakWithTts(item.text);
                return true;
            }
        });

        try {
            player = next;
            next.setDataSource(item.file.getAbsolutePath());
            next.prepareAsync();
        } catch (Throwable error) {
            Log.w(TAG, "cannot play sentence", error);
            releasePlayer(next);
            item.failed = true;
            speakWithTts(item.text);
        }
    }

    private void releasePlayer(MediaPlayer mediaPlayer) {
        if (player == mediaPlayer) player = null;
        try {
            mediaPlayer.reset();
            mediaPlayer.release();
        } catch (Throwable ignored) {
            /* already released */
        }
    }

    /* ---------------- TTS fallback ---------------- */

    private void speakWithTts(final String text) {
        ensureTts();
        setSpeaking(true);
        if (tts == null || !ttsReady) {
            handler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    if (!stopped) {
                        setSpeaking(false);
                        pump();
                    }
                }
            }, 400L);
            return;
        }

        pendingTts++;
        try {
            tts.speak(text, TextToSpeech.QUEUE_ADD, null, "jarvis:" + (fileCounter++));
        } catch (Throwable error) {
            pendingTts = Math.max(0, pendingTts - 1);
            Log.w(TAG, "device voice failed", error);
            if (pendingTts == 0) {
                setSpeaking(false);
                pump();
            }
        }
    }

    private void ensureTts() {
        if (tts != null) return;
        try {
            tts = new TextToSpeech(context, new TextToSpeech.OnInitListener() {
                @Override
                public void onInit(int status) {
                    if (status != TextToSpeech.SUCCESS || tts == null) {
                        ttsReady = false;
                        return;
                    }
                    try {
                        tts.setLanguage(Locale.UK);
                        tts.setPitch(0.82f);
                        tts.setSpeechRate(0.98f);
                        applyPreferredVoice();
                        tts.setOnUtteranceProgressListener(new UtteranceProgressListener() {
                            @Override
                            public void onStart(String utteranceId) {
                            }

                            @Override
                            public void onDone(String utteranceId) {
                                handler.post(new Runnable() {
                                    @Override
                                    public void run() {
                                        pendingTts = Math.max(0, pendingTts - 1);
                                        if (pendingTts == 0 && !stopped) {
                                            setSpeaking(false);
                                            pump();
                                        }
                                    }
                                });
                            }

                            @Override
                            public void onError(String utteranceId) {
                                onDone(utteranceId);
                            }
                        });
                        ttsReady = true;
                    } catch (Throwable error) {
                        Log.w(TAG, "device voice setup failed", error);
                    }
                }
            });
        } catch (Throwable error) {
            tts = null;
            ttsReady = false;
        }
    }

    /**
     * Keep the offline fallback on one stable voice instead of the engine's
     * default. The chosen name is persisted, so a service restart, a reboot or
     * an app switch cannot silently revert to the robotic default.
     */
    private void applyPreferredVoice() {
        if (tts == null) return;
        try {
            Set<Voice> voices = tts.getVoices();
            if (voices == null || voices.isEmpty()) return;

            if (ttsVoiceName.length() > 0) {
                for (Voice voice : voices) {
                    if (voice != null && ttsVoiceName.equals(voice.getName())) {
                        tts.setVoice(voice);
                        return;
                    }
                }
            }

            Voice best = null;
            int bestScore = -1;
            for (Voice voice : voices) {
                if (voice == null || voice.isNetworkConnectionRequired()) continue;
                Locale locale = voice.getLocale();
                String language = locale == null ? "" : locale.toString().toLowerCase(Locale.UK);
                String name = voice.getName() == null ? "" : voice.getName().toLowerCase(Locale.UK);
                int score = 0;
                if (language.startsWith("en_gb") || language.startsWith("en-gb")) score += 6;
                else if (language.startsWith("en")) score += 2;
                else continue;
                if (name.matches(".*(male|daniel|arthur|george|ryan|oliver|brian|guy|thomas|james).*")) score += 4;
                if (name.matches(".*(female|samantha|karen|serena|susan|victoria|zira|tessa|kate|fiona|moira|amy).*")) score -= 5;
                if (score > bestScore) {
                    bestScore = score;
                    best = voice;
                }
            }

            if (best != null) {
                tts.setVoice(best);
                ttsVoiceName = best.getName();
                try {
                    prefs.edit().putString(PREF_TTS_VOICE, ttsVoiceName).apply();
                } catch (Throwable ignored) {
                    /* best effort */
                }
            }
        } catch (Throwable error) {
            Log.d(TAG, "cannot pin the device voice: " + error.getMessage());
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private void releaseTts() {
        TextToSpeech engine = tts;
        tts = null;
        ttsReady = false;
        if (engine == null) return;
        try {
            engine.stop();
            engine.shutdown();
        } catch (Throwable ignored) {
            /* already shut down */
        }
    }

    /* ---------------- downloading ---------------- */

    private void enqueueDownload(final Item item) {
        try {
            downloads.execute(new Runnable() {
                @Override
                public void run() {
                    byte[] audio = null;
                    Throwable lastError = null;

                    /* Two remote attempts with the pinned voice before the device
                       engine is touched. A single dropped packet used to reset
                       the whole reply to the robotic system voice. */
                    for (int attempt = 0; attempt < 2 && audio == null; attempt++) {
                        try {
                            audio = WorkerClient.tts(item.text, voiceId);
                        } catch (Throwable error) {
                            lastError = error;
                            Log.d(TAG, "tts attempt " + (attempt + 1) + " failed: " + error.getMessage());
                            if (attempt == 0) sleep(REMOTE_RETRY_MS);
                        }
                    }

                    if (lastError != null && audio == null) {
                        Log.w(TAG, "remote voice unavailable: " + lastError.getMessage());
                    }

                    /* The Worker echoes the voice id it used: pin it the first
                       time so later sessions keep the exact same voice. */
                    String reported = WorkerClient.lastVoiceId;
                    if (reported != null && reported.length() > 0) {
                        voiceId = reported;
                        try {
                            prefs.edit().putString(PREF_VOICE_ID, reported).apply();
                        } catch (Throwable ignored) {
                            /* preference writes are best effort */
                        }
                    }

                    File file = null;
                    if (audio != null && audio.length > 400) {
                        file = new File(context.getCacheDir(), "jarvis-say-" + (fileCounter++) + ".mp3");
                        try (FileOutputStream out = new FileOutputStream(file)) {
                            out.write(audio);
                        } catch (Throwable error) {
                            deleteQuietly(file);
                            file = null;
                        }
                    }

                    item.file = file;
                    item.failed = file == null;

                    handler.post(new Runnable() {
                        @Override
                        public void run() {
                            if (!stopped) pump();
                        }
                    });
                }
            });
        } catch (Throwable error) {
            item.failed = true;
        }
    }

    /* ---------------- lifecycle ---------------- */

    private void stopPlayback(boolean notify) {
        stopped = true;
        queue.clear();

        MediaPlayer current = player;
        player = null;
        if (current != null) releasePlayer(current);

        if (tts != null) {
            try {
                tts.stop();
            } catch (Throwable ignored) {
                /* engine busy */
            }
        }
        pendingTts = 0;
        setSpeaking(false);
        abandonAudioFocus();

        if (notify) notifyIdle();
    }

    private void finish() {
        if (queue.isEmpty() && player == null && pendingTts == 0) {
            setSpeaking(false);
            handler.removeCallbacks(tailTask);
            handler.postDelayed(tailTask, TAIL_BUFFER_MS);
        }
    }

    private final Runnable tailTask = new Runnable() {
        @Override
        public void run() {
            if (!queue.isEmpty() || player != null || pendingTts > 0) return;
            abandonAudioFocus();
            notifyIdle();
        }
    };

    private void notifyIdle() {
        Listener target = listener;
        if (target == null) return;
        try {
            target.onIdle();
        } catch (Throwable error) {
            Log.w(TAG, "idle callback failed", error);
        }
    }

    private void setSpeaking(boolean value) {
        if (speaking == value) return;
        speaking = value;
        Listener target = listener;
        if (target == null) return;
        try {
            target.onSpeakingChanged(value);
        } catch (Throwable error) {
            Log.w(TAG, "speaking callback failed", error);
        }
    }

    /* ---------------- audio focus ---------------- */

    private void requestAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                if (focusRequest == null) {
                    focusRequest = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                            .setAudioAttributes(new AudioAttributes.Builder()
                                    .setUsage(AudioAttributes.USAGE_MEDIA)
                                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                                    .build())
                            .setWillPauseWhenDucked(false)
                            .build();
                }
                audioManager.requestAudioFocus(focusRequest);
            } else {
                audioManager.requestAudioFocus(
                        null,
                        AudioManager.STREAM_MUSIC,
                        AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK);
            }
        } catch (Throwable error) {
            Log.w(TAG, "audio focus refused", error);
        }
    }

    private void abandonAudioFocus() {
        if (audioManager == null) return;
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && focusRequest != null) {
                audioManager.abandonAudioFocusRequest(focusRequest);
            } else {
                audioManager.abandonAudioFocus(null);
            }
        } catch (Throwable ignored) {
            /* nothing held */
        }
    }

    /* ---------------- helpers ---------------- */

    /**
     * Split a spoken reply on . ! ? and paragraph breaks, keeping fragments that
     * belong together (a lone "Sir." stays with the sentence before it).
     */
    static List<String> splitSentences(String text) {
        List<String> sentences = new ArrayList<>();
        String value = String.valueOf(text == null ? "" : text).trim();
        if (value.length() == 0) return sentences;

        StringBuilder current = new StringBuilder();
        int length = value.length();

        for (int i = 0; i < length; i++) {
            char c = value.charAt(i);
            if (c == '\n') {
                flush(sentences, current);
                continue;
            }
            current.append(c);

            boolean end = c == '.' || c == '!' || c == '?';
            if (!end) continue;

            /* keep decimals and abbreviations ("3.5", "Mr.") together */
            if (c == '.' && i + 1 < length && Character.isDigit(value.charAt(i + 1))) continue;
            int next = i + 1;
            while (next < length && value.charAt(next) == ' ') next++;
            if (next < length && Character.isLowerCase(value.charAt(next))) continue;

            flush(sentences, current);
        }
        flush(sentences, current);

        /* Anything past the synthesiser's comfort zone is split on commas. */
        List<String> capped = new ArrayList<>();
        for (String sentence : sentences) {
            if (sentence.length() <= MAX_SENTENCE_CHARS) {
                capped.add(sentence);
                continue;
            }
            for (String part : sentence.split("(?<=,)\\s+")) {
                if (part.trim().length() > 0) capped.add(part.trim());
            }
        }
        return capped;
    }

    private static void flush(List<String> sentences, StringBuilder current) {
        String sentence = current.toString().trim();
        current.setLength(0);
        if (sentence.length() == 0) return;
        boolean complete = sentence.endsWith(".") || sentence.endsWith("!") || sentence.endsWith("?");
        if (sentence.length() < 12 && !complete && !sentences.isEmpty()) {
            int last = sentences.size() - 1;
            sentences.set(last, sentences.get(last) + " " + sentence);
            return;
        }
        sentences.add(sentence);
    }

    private static void deleteQuietly(File file) {
        if (file == null) return;
        try {
            if (file.exists()) file.delete();
        } catch (Throwable ignored) {
            /* cache is cleaned by the OS anyway */
        }
    }

    private static final class Item {
        final String text;
        File file;
        boolean failed;
        boolean fallback;

        Item(String text) {
            this.text = text;
        }
    }
}
