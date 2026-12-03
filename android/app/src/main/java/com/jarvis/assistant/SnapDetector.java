package com.jarvis.assistant;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.MediaRecorder;
import android.os.SystemClock;
import android.util.Log;

/**
 * Continuous double-snap detector for the wake trigger.
 *
 * <p>The phone microphone is opened with {@link AudioRecord} on a dedicated
 * thread and the signal is pushed through a 1.5 kHz high-pass biquad, so a
 * finger snap (a short, broadband, high frequency transient) registers while
 * speech, footsteps and low frequency thuds are ignored.</p>
 *
 * <p>This lives in the foreground service instead of the WebView because
 * {@code getUserMedia} and {@code SpeechRecognition} fight over the microphone
 * on Android: whichever starts second silently kills the other. Here the
 * detector owns the microphone exclusively for as long as it runs, is stopped
 * before a command session starts, and is started again afterwards.</p>
 */
final class SnapDetector {

    interface Listener {
        void onDoubleSnap();
    }

    private static final String TAG = "JarvisSnap";

    private static final int SAMPLE_RATE = 16000;
    private static final int BLOCK = 1024;
    /** Two snaps must land inside this window to count as a double snap. */
    private static final long DOUBLE_WINDOW_MS = 1500L;
    /** Minimum spacing so a single snap with echo/reverb cannot fire twice. */
    private static final long MIN_GAP_MS = 130L;
    /** Ignore everything for a while after a wake so we never double-trigger. */
    private static final long COOLDOWN_MS = 3000L;
    /** Absolute floor of the high-pass envelope for quiet microphones. */
    private static final double ABSOLUTE_FLOOR = 240.0;
    /** High-pass envelope must exceed the noise floor by this factor. */
    private static final double FLOOR_RATIO = 3.2;

    private final Listener listener;

    private volatile boolean running;
    private Thread thread;
    private volatile AudioRecord record;

    SnapDetector(Listener listener) {
        this.listener = listener;
    }

    boolean isRunning() {
        return running;
    }

    void start() {
        if (running) return;
        running = true;
        thread = new Thread(new Runnable() {
            @Override
            public void run() {
                loop();
            }
        }, "jarvis-snap");
        thread.setPriority(Thread.NORM_PRIORITY - 1);
        thread.start();
    }

    void stop() {
        running = false;
        releaseRecord();
        Thread worker = thread;
        thread = null;
        if (worker != null && worker != Thread.currentThread()) {
            try {
                worker.join(400L);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
    }

    private void releaseRecord() {
        AudioRecord current = record;
        record = null;
        if (current == null) return;
        try {
            current.stop();
        } catch (Throwable ignored) {
            /* already stopped */
        }
        try {
            current.release();
        } catch (Throwable ignored) {
            /* already released */
        }
    }

    private void loop() {
        int minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT);
        if (minBuffer <= 0) {
            Log.w(TAG, "microphone cannot run at " + SAMPLE_RATE + " Hz");
            running = false;
            return;
        }

        AudioRecord recorder;
        try {
            recorder = new AudioRecord(
                    MediaRecorder.AudioSource.MIC,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    Math.max(minBuffer, BLOCK * 2 * 4));
            if (recorder.getState() != AudioRecord.STATE_INITIALIZED) {
                recorder.release();
                Log.w(TAG, "AudioRecord did not initialise");
                running = false;
                return;
            }
            record = recorder;
            recorder.startRecording();
        } catch (Throwable error) {
            Log.w(TAG, "microphone unavailable", error);
            releaseRecord();
            running = false;
            return;
        }

        Biquad highPass = new Biquad(1500.0, 0.707, SAMPLE_RATE);
        short[] block = new short[BLOCK];
        double floor = 8.0;
        long lastSnapAt = 0L;
        long lastFireAt = 0L;

        try {
            while (running) {
                int read;
                try {
                    read = recorder.read(block, 0, block.length);
                } catch (Throwable error) {
                    Log.w(TAG, "read failed", error);
                    break;
                }
                if (read <= 0) continue;

                double rawSum = 0.0;
                double highSum = 0.0;
                for (int i = 0; i < read; i++) {
                    double sample = block[i];
                    double filtered = highPass.process(sample);
                    rawSum += sample * sample;
                    highSum += filtered * filtered;
                }

                double rawRms = Math.sqrt(rawSum / read);
                double highRms = Math.sqrt(highSum / read);
                double threshold = Math.max(floor * FLOOR_RATIO, ABSOLUTE_FLOOR);
                long now = SystemClock.elapsedRealtime();

                if (highRms > threshold && rawRms > 350.0) {
                    if (now - lastFireAt >= COOLDOWN_MS) {
                        if (lastSnapAt > 0L
                                && now - lastSnapAt >= MIN_GAP_MS
                                && now - lastSnapAt <= DOUBLE_WINDOW_MS) {
                            lastSnapAt = 0L;
                            lastFireAt = now;
                            Listener target = listener;
                            if (target != null) target.onDoubleSnap();
                        } else {
                            lastSnapAt = now;
                        }
                    }
                    floor = Math.max(floor, highRms * 0.5);
                } else if (highRms < floor * 1.7) {
                    floor += (highRms - floor) * 0.04;
                }

                if (floor < 3.0) floor = 3.0;
                if (floor > 900.0) floor = 900.0;
                if (lastSnapAt > 0L && now - lastSnapAt > DOUBLE_WINDOW_MS) lastSnapAt = 0L;
            }
        } finally {
            releaseRecord();
        }
    }

    /** Direct form I biquad high-pass (RBJ audio EQ cookbook). */
    private static final class Biquad {
        private final double b0;
        private final double b1;
        private final double b2;
        private final double a1;
        private final double a2;

        private double x1;
        private double x2;
        private double y1;
        private double y2;

        Biquad(double frequency, double q, double sampleRate) {
            double w0 = 2.0 * Math.PI * frequency / sampleRate;
            double cos = Math.cos(w0);
            double alpha = Math.sin(w0) / (2.0 * q);
            double a0 = 1.0 + alpha;

            b0 = ((1.0 + cos) / 2.0) / a0;
            b1 = (-(1.0 + cos)) / a0;
            b2 = ((1.0 + cos) / 2.0) / a0;
            a1 = (-2.0 * cos) / a0;
            a2 = (1.0 - alpha) / a0;
        }

        double process(double x) {
            double y = b0 * x + b1 * x1 + b2 * x2 - a1 * y1 - a2 * y2;
            x2 = x1;
            x1 = x;
            y2 = y1;
            y1 = y;
            return y;
        }
    }
}
