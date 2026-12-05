package com.jarvis.assistant;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * Tiny HTTP client for the Cloudflare Worker.
 *
 * <p>{@link #chat} posts the turn plus the persisted history and returns the
 * whole JSON answer, including any device actions the brain queued.
 * {@link #tts} downloads one sentence of Fish Audio speech as bytes; the caller
 * writes it to the cache and hands it to a MediaPlayer. Both use
 * {@link HttpURLConnection} so the APK carries no HTTP dependency at all.</p>
 *
 * <p>Reliability rules learned from the field:</p>
 * <ul>
 *   <li>Every request is retried on a dropped connection, a timeout, a 429 or a
 *       5xx, with a short backoff. One flaky mobile packet used to end the whole
 *       turn with "I could not reach my core".</li>
 *   <li>When the Worker already produced a speakable {@code reply} (for example
 *       "the core is rate limiting me"), that reply is returned even though the
 *       status is an error. The service speaks the truth instead of inventing a
 *       connection failure.</li>
 *   <li>The TTS call always carries the pinned voice id, so every sentence uses
 *       the same custom Fish voice after a restart or an app switch.</li>
 * </ul>
 */
final class WorkerClient {

    /**
     * Primary standalone core, then the previous Worker as a hot fallback.
     * Both expose the same /chat, /tts and /health contract, so a paused or
     * not-yet-deployed primary host must never become "my core is unreachable".
     */
    static final String[] BASE_URLS = {
            "https://jarvis-ai-worker.jasper-esclamado02.workers.dev",
            "https://jarvis-brain.jasper-esclamado02.workers.dev"
    };

    /** The primary uplink; kept for logs and older references. */
    static final String BASE = BASE_URLS[0];

    interface Callback {
        void onResult(JSONObject value);

        void onError(String message);
    }

    private static final String TAG = "JarvisWorker";
    private static final int CHAT_TIMEOUT_MS = 30000;
    private static final int TTS_TIMEOUT_MS = 20000;
    private static final int CHAT_ATTEMPTS = 3;
    private static final int TTS_ATTEMPTS = 2;

    /** Voice id the Worker reported on the last successful synthesis. */
    static volatile String lastVoiceId = "";

    private WorkerClient() {
    }

    /** Blocking call; run it off the main thread. */
    static JSONObject chat(String message, JSONArray history, JSONArray observations) throws IOException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("message", message == null ? "" : message);
            payload.put("history", history == null ? new JSONArray() : history);
            if (observations != null && observations.length() > 0) {
                payload.put("observations", observations);
            }
        } catch (Throwable error) {
            throw new IOException("cannot build the request", error);
        }

        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        IOException last = null;

        for (int host = 0; host < BASE_URLS.length; host++) {
            for (int attempt = 0; attempt < CHAT_ATTEMPTS; attempt++) {
                try {
                    return chatOnce(body, BASE_URLS[host]);
                } catch (Retryable error) {
                    last = error;
                    Log.d(TAG, "chat " + BASE_URLS[host] + " attempt " + (attempt + 1) + " failed: " + error.getMessage());
                    if (attempt < CHAT_ATTEMPTS - 1) sleep(450L * (attempt + 1));
                } catch (IOException error) {
                    /* A real HTTP answer (400, 401, ...) from the brain: do not
                       hide it behind a second host, surface it to the service. */
                    throw error;
                }
            }
            if (host + 1 < BASE_URLS.length) {
                Log.w(TAG, "chat uplink " + BASE_URLS[host] + " unavailable, trying the fallback");
            }
        }

        throw last != null ? last : new IOException("network");
    }

    private static JSONObject chatOnce(byte[] body, String base) throws IOException {
        HttpURLConnection connection = open(base + "/chat", "POST");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(CHAT_TIMEOUT_MS);
        connection.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);

        try {
            write(connection, body);
            int status = connection.getResponseCode();
            String raw = read(status >= 400 ? connection.getErrorStream() : connection.getInputStream());

            JSONObject data = null;
            try {
                data = raw.length() == 0 ? null : new JSONObject(raw);
            } catch (Throwable error) {
                data = null;
            }

            if (status >= 200 && status < 300) {
                if (data == null) throw new Retryable("/chat returned no JSON");
                return data;
            }

            /* The Worker speaks its own failures. Prefer that over a generic
               "cannot reach my core" — it is accurate and actionable. */
            String spoken = data == null ? "" : data.optString("reply", "").trim();
            if (spoken.length() > 0) {
                try {
                    data.put("_status", status);
                } catch (Throwable ignored) {
                    /* the key is only for diagnostics */
                }
                return data;
            }

            String detail = data == null ? "" : data.optString("detail", data.optString("error", ""));
            String message = "/chat HTTP " + status + (detail.length() > 0 ? ": " + detail : "");
            if (status == 404 || status == 429 || status >= 500) throw new Retryable(message);
            throw new IOException(message);
        } finally {
            connection.disconnect();
        }
    }

    /** One sentence of speech, or null when the voice is unavailable. */
    static byte[] tts(String text, String voiceId) throws IOException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("text", text);
            if (voiceId != null && voiceId.length() > 0) payload.put("voice_id", voiceId);
        } catch (Throwable error) {
            return null;
        }

        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        IOException last = null;

        for (int host = 0; host < BASE_URLS.length; host++) {
            for (int attempt = 0; attempt < TTS_ATTEMPTS; attempt++) {
                try {
                    return ttsOnce(body, voiceId, BASE_URLS[host]);
                } catch (Retryable error) {
                    last = error;
                    Log.d(TAG, "tts " + BASE_URLS[host] + " attempt " + (attempt + 1) + " failed: " + error.getMessage());
                    if (attempt < TTS_ATTEMPTS - 1) sleep(400L);
                } catch (IOException error) {
                    throw error;
                }
            }
            if (host + 1 < BASE_URLS.length) {
                Log.w(TAG, "tts uplink " + BASE_URLS[host] + " unavailable, trying the fallback");
            }
        }

        throw last != null ? last : new IOException("/tts unavailable");
    }

    private static byte[] ttsOnce(byte[] body, String voiceId, String base) throws IOException {
        HttpURLConnection connection = open(base + "/tts", "POST");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(TTS_TIMEOUT_MS);
        connection.setRequestProperty("Content-Type", "application/json;charset=UTF-8");
        if (voiceId != null && voiceId.length() > 0) {
            connection.setRequestProperty("X-Jarvis-Voice-Id", voiceId);
        }
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);

        try {
            write(connection, body);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                String raw = read(connection.getErrorStream());
                String message = "/tts HTTP " + status;
                try {
                    JSONObject detail = new JSONObject(raw);
                    String text = detail.optString("detail", detail.optString("error", ""));
                    if (text.length() > 0) message += ": " + text;
                } catch (Throwable ignored) {
                    /* not JSON */
                }
                if (status == 404 || status == 429 || status >= 500) throw new Retryable(message);
                throw new IOException(message);
            }

            String reported = connection.getHeaderField("X-Jarvis-Voice-Id");
            if (reported != null && reported.trim().length() > 0) lastVoiceId = reported.trim();

            InputStream input = connection.getInputStream();
            ByteArrayOutputStream buffer = new ByteArrayOutputStream(16 * 1024);
            byte[] chunk = new byte[8192];
            int read;
            while ((read = input.read(chunk)) > 0) {
                buffer.write(chunk, 0, read);
                if (buffer.size() > 8 * 1024 * 1024) break;
            }
            try {
                input.close();
            } catch (Throwable ignored) {
                /* already closed */
            }
            byte[] audio = buffer.toByteArray();
            String type = connection.getContentType();
            if (type != null && type.indexOf("audio") < 0) {
                throw new IOException("/tts returned " + type);
            }
            return audio;
        } finally {
            connection.disconnect();
        }
    }

    /** Fire an async chat and deliver the parsed answer on the main thread. */
    static void chatAsync(final String message, final JSONArray history, final JSONArray observations, final Callback callback) {
        Thread thread = new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    final JSONObject answer = chat(message, history, observations);
                    post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onResult(answer);
                        }
                    });
                } catch (final Throwable error) {
                    post(new Runnable() {
                        @Override
                        public void run() {
                            callback.onError(error.getMessage() == null ? "network" : error.getMessage());
                        }
                    });
                }
            }
        }, "jarvis-chat");
        thread.setDaemon(true);
        thread.start();
    }

    private static void post(Runnable runnable) {
        android.os.Handler handler = new android.os.Handler(android.os.Looper.getMainLooper());
        handler.post(runnable);
    }

    private static HttpURLConnection open(String address, String method) throws IOException {
        URL url = new URL(address);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod(method);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json, audio/mpeg");
        connection.setRequestProperty("Connection", "close");
        return connection;
    }

    private static void write(HttpURLConnection connection, byte[] body) throws IOException {
        OutputStream out;
        try {
            out = connection.getOutputStream();
        } catch (SocketTimeoutException error) {
            throw new Retryable("connect timeout");
        }
        try {
            out.write(body);
            out.flush();
        } finally {
            try {
                out.close();
            } catch (Throwable error) {
                Log.w(TAG, "request stream close failed", error);
            }
        }
    }

    private static String read(InputStream input) throws IOException {
        if (input == null) return "";
        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int count;
        while ((count = input.read(chunk)) > 0) {
            buffer.write(chunk, 0, count);
            if (buffer.size() > 1024 * 1024) break;
        }
        try {
            input.close();
        } catch (Throwable ignored) {
            /* already closed */
        }
        return new String(buffer.toByteArray(), StandardCharsets.UTF_8);
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    /** A failure worth retrying: dropped socket, timeout, 429 or 5xx. */
    private static final class Retryable extends IOException {
        Retryable(String message) {
            super(message);
        }
    }
}
