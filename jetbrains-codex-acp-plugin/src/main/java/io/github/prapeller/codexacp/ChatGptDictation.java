package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.progress.ProgressIndicator;

import javax.sound.sampled.AudioFileFormat;
import javax.sound.sampled.AudioInputStream;
import javax.sound.sampled.AudioSystem;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

final class ChatGptDictation {
    static final String VIDEO_AUDIO_HINT = "ChatGPT transcribes microphone audio on Send. "
            + "Sign in to Codex with ChatGPT to use transcription.";
    private static final URI ENDPOINT = URI.create("https://chatgpt.com/backend-api/transcribe");
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(45);
    private static final Pattern BEARER = Pattern.compile("[A-Za-z0-9._~+/-]+=*");
    private static final HttpClient CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    private final String token;

    private ChatGptDictation(String token) {
        this.token = token;
    }

    static final class SignInRequiredException extends IOException {
        SignInRequiredException() {
            super("Sign in to Codex with ChatGPT to use cloud dictation.");
        }
    }

    static ChatGptDictation connect(Path projectDir) throws IOException {
        var params = new JsonObject();
        params.addProperty("includeToken", true);
        params.addProperty("refreshToken", false);
        JsonObject auth;
        try (var server = CodexAppServer.openManaged(projectDir)) {
            auth = server.request("getAuthStatus", params);
        } catch (IOException e) {
            throw new IOException("Could not read the ChatGPT sign-in from Codex.");
        }
        var method = string(auth, "authMethod");
        var token = string(auth, "authToken");
        if ((!method.equals("chatgpt") && !method.equals("chatgptAuthTokens")) || !BEARER.matcher(token).matches()) {
            throw new SignInRequiredException();
        }
        return new ChatGptDictation(token);
    }

    String transcribe(Path audio, String language, ProgressIndicator indicator) throws IOException, InterruptedException {
        indicator.setText("Transcribing with ChatGPT");
        var boundary = "codex-acp-" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        if (!"auto".equals(language)) {
            body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\n"
                    + language + "\r\n").getBytes(StandardCharsets.UTF_8));
        }
        body.writeBytes(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"file\"; filename=\"dictation.wav\"\r\n"
                + "Content-Type: audio/wav\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        var format = DictationRecording.TRANSCRIPTION_FORMAT;
        long frames = Files.size(audio) / format.getFrameSize();
        try (var stream = new AudioInputStream(Files.newInputStream(audio), format, frames)) {
            AudioSystem.write(stream, AudioFileFormat.Type.WAVE, body);
        }
        body.writeBytes(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        indicator.checkCanceled();
        var request = HttpRequest.newBuilder(ENDPOINT)
                .timeout(REQUEST_TIMEOUT)
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .header("Accept", "application/json")
                .header("User-Agent", "codex-acp-jetbrains/0.0.5")
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        var response = send(request, indicator);
        return transcript(response);
    }

    private static HttpResponse<String> send(HttpRequest request, ProgressIndicator indicator)
            throws IOException, InterruptedException {
        var pending = CLIENT.sendAsync(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        long deadline = System.nanoTime() + REQUEST_TIMEOUT.toNanos();
        try {
            while (true) {
                indicator.checkCanceled();
                try {
                    return pending.get(150, TimeUnit.MILLISECONDS);
                } catch (TimeoutException e) {
                    if (System.nanoTime() >= deadline) {
                        throw new IOException("ChatGPT dictation timed out.");
                    }
                } catch (ExecutionException e) {
                    throw new IOException("Could not reach ChatGPT dictation.");
                }
            }
        } finally {
            pending.cancel(true);
        }
    }

    private static String transcript(HttpResponse<String> response) throws IOException {
        switch (response.statusCode()) {
            case 200 -> {
                try {
                    var result = JsonParser.parseString(response.body()).getAsJsonObject();
                    var text = result.get("text");
                    if (text != null && text.isJsonPrimitive() && text.getAsJsonPrimitive().isString()) {
                        return text.getAsString().strip();
                    }
                } catch (JsonParseException | IllegalStateException ignored) {
                    // Report malformed responses without including their contents.
                }
                throw new IOException("ChatGPT returned an invalid dictation response.");
            }
            case 401, 403 -> throw new IOException("ChatGPT refused dictation for the current sign-in or workspace.");
            case 429 -> throw new IOException("ChatGPT dictation is temporarily rate-limited.");
            default -> throw new IOException("ChatGPT dictation failed (HTTP " + response.statusCode() + ").");
        }
    }

    private static String string(JsonObject object, String key) {
        var value = object.get(key);
        return value != null && value.isJsonPrimitive() && value.getAsJsonPrimitive().isString()
                ? value.getAsString() : "";
    }
}
