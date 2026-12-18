package io.github.prapeller.codexacp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.intellij.util.concurrency.AppExecutorUtil;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class CodexAppServer implements AutoCloseable {
    private static final int TIMEOUT_SECONDS = 20;

    private final Process process;
    private final BufferedReader input;
    private final BufferedWriter output;
    private int nextId;

    static CodexAppServer openManaged(Path projectDir) throws IOException {
        return openManaged(projectDir, null);
    }

    static CodexAppServer openManaged(Path projectDir, String modelProvider) throws IOException {
        var launch = ManagedAgentRuntime.getInstance().current();
        var command = new ArrayList<String>();
        command.add(launch.node().toString());
        command.addAll(launch.args());
        return open(projectDir, command, launch.environment(), modelProvider);
    }

    static CodexAppServer open(Path projectDir, List<String> launcher, Map<String, String> environment) throws IOException {
        return open(projectDir, launcher, environment, null);
    }

    private static CodexAppServer open(Path projectDir, List<String> launcher, Map<String, String> environment,
                                       String modelProvider) throws IOException {
        var command = new ArrayList<>(launcher);
        command.add("cli");
        if (modelProvider != null) {
            command.addAll(List.of("-c", "model_provider=" + new JsonPrimitive(modelProvider)));
        }
        command.addAll(List.of("app-server", "--listen", "stdio://"));
        var builder = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
        if (projectDir != null) {
            var directory = Files.isDirectory(projectDir) ? projectDir : Path.of(System.getProperty("user.home"));
            builder.directory(directory.toFile());
        }
        builder.environment().putAll(environment);
        return new CodexAppServer(builder.start());
    }

    private CodexAppServer(Process process) throws IOException {
        this.process = process;
        input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8));
        output = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        try {
            var client = new JsonObject();
            client.addProperty("name", "codex-acp-jetbrains");
            client.addProperty("title", "Codex ACP");
            client.addProperty("version", "0.0.2");
            var capabilities = new JsonObject();
            capabilities.addProperty("experimentalApi", true);
            var params = new JsonObject();
            params.add("clientInfo", client);
            params.add("capabilities", capabilities);
            request("initialize", params);
            send("initialized", null, null);
        } catch (IOException | RuntimeException e) {
            close();
            throw e;
        }
    }

    JsonObject request(String method, JsonObject params) throws IOException {
        int id = ++nextId;
        var timeout = AppExecutorUtil.getAppScheduledExecutorService().schedule(this::stop, TIMEOUT_SECONDS, TimeUnit.SECONDS);
        try {
            send(method, id, params);
            for (String line; (line = input.readLine()) != null; ) {
                var message = JsonParser.parseString(line).getAsJsonObject();
                var responseId = message.get("id");
                if (message.has("method") || responseId == null || !responseId.isJsonPrimitive() ||
                        !responseId.getAsJsonPrimitive().isNumber() || responseId.getAsInt() != id) {
                    continue;
                }
                var error = object(message, "error");
                if (error != null) {
                    var detail = error.get("message");
                    throw new IOException(detail == null ? "Codex rejected " + method + "." : detail.getAsString());
                }
                var result = object(message, "result");
                if (result != null) {
                    return result;
                }
                throw new IOException("Codex returned an invalid response to " + method + ".");
            }
            throw new IOException("The Codex app server stopped before answering " + method + ".");
        } catch (IllegalStateException | JsonParseException e) {
            throw new IOException("Codex returned an unreadable response to " + method + ".", e);
        } finally {
            timeout.cancel(false);
        }
    }

    private void send(String method, Integer id, JsonObject params) throws IOException {
        var message = new JsonObject();
        message.addProperty("jsonrpc", "2.0");
        message.addProperty("method", method);
        if (id != null) {
            message.addProperty("id", id);
        }
        if (params != null) {
            message.add("params", params);
        }
        output.write(message.toString());
        output.newLine();
        output.flush();
    }

    static JsonObject object(JsonObject parent, String key) {
        JsonElement element = parent == null ? null : parent.get(key);
        return element != null && element.isJsonObject() ? element.getAsJsonObject() : null;
    }

    private void stop() {
        process.descendants().forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
    }

    @Override
    public void close() {
        stop();
        try (input; output) {
            // The process has been stopped, so pipe errors during close are expected.
        } catch (IOException ignored) {
        }
    }
}
