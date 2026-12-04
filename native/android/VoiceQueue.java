package com.jarvis.assistant;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.speech.tts.TextToSpeech;
import android.speech.tts.UtteranceProgressListener;
import android.util.Log;

import java.io.File;
import java.io.FileOutputStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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

    private final Context context;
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

    VoiceQueue(Context context) {
        this.context = context.getApplicationContext();
        this.audioManager = (AudioManager) this.context.getSystemService(Context.AUDIO_SERVICE);
    }

    void setListener(Listener target) {
        listener = target;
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
                    try {
                        audio = WorkerClient.tts(item.text);
                    } catch (Throwable error) {
                        Log.d(TAG, "tts unavailable: " + error.getMessage());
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
