package com.jarvis.assistant;

import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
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
 */
final class WorkerClient {

    /** Same uplink the web shell uses. */
    static final String BASE = "https://jarvis-brain.jasper-esclamado02.workers.dev";

    interface Callback {
        void onResult(JSONObject value);

        void onError(String message);
    }

    private static final int CHAT_TIMEOUT_MS = 45000;
    private static final int TTS_TIMEOUT_MS = 20000;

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
        HttpURLConnection connection = open("/chat", "POST");
        connection.setConnectTimeout(12000);
        connection.setReadTimeout(CHAT_TIMEOUT_MS);
        connection.setRequestProperty("Content-Type", "text/plain;charset=UTF-8");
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
            if (status < 200 || status >= 300) {
                String detail = data != null ? data.optString("reply", data.optString("error", "")) : "";
                throw new IOException("/chat HTTP " + status + (detail.length() > 0 ? ": " + detail : ""));
            }
            if (data == null) throw new IOException("/chat returned no JSON");
            return data;
        } finally {
            connection.disconnect();
        }
    }

    /** One sentence of speech, or null when the voice is unavailable. */
    static byte[] tts(String text) throws IOException {
        JSONObject payload = new JSONObject();
        try {
            payload.put("text", text);
        } catch (Throwable error) {
            return null;
        }

        byte[] body = payload.toString().getBytes(StandardCharsets.UTF_8);
        HttpURLConnection connection = open("/tts", "POST");
        connection.setConnectTimeout(10000);
        connection.setReadTimeout(TTS_TIMEOUT_MS);
        connection.setRequestProperty("Content-Type", "text/plain;charset=UTF-8");
        connection.setDoOutput(true);
        connection.setFixedLengthStreamingMode(body.length);

        try {
            write(connection, body);
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300) {
                throw new IOException("/tts HTTP " + status);
            }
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

    private static HttpURLConnection open(String path, String method) throws IOException {
        URL url = new URL(BASE + path);
        HttpURLConnection connection = (HttpURLConnection) url.openConnection();
        connection.setRequestMethod(method);
        connection.setUseCaches(false);
        connection.setRequestProperty("Accept", "application/json, audio/mpeg");
        return connection;
    }

    private static void write(HttpURLConnection connection, byte[] body) throws IOException {
        OutputStream out = connection.getOutputStream();
        try {
            out.write(body);
            out.flush();
        } finally {
            try {
                out.close();
            } catch (Throwable error) {
                Log.w("JarvisWorker", "request stream close failed", error);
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
}
