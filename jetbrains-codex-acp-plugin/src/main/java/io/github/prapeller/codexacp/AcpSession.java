package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.intellij.openapi.util.io.FileUtil;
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
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

final class AcpSession implements AutoCloseable {
    interface Client {
        void update(JsonObject params);

        void authStatus(JsonObject params);

        CompletableFuture<JsonObject> request(String method, JsonObject params);

        void disconnected(IOException failure);
    }

    static final class RpcError extends IOException {
        private final int code;
        private final JsonObject data;

        RpcError(JsonObject error) {
            super(string(error, "message"));
            code = error.has("code") ? error.get("code").getAsInt() : 0;
            data = object(error, "data");
        }

        int code() {
            return code;
        }

        JsonObject data() {
            return data;
        }
    }

    private final Process process;
    private final BufferedWriter output;
    private final Client client;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicInteger nextId = new AtomicInteger();
    private final Map<Integer, CompletableFuture<JsonObject>> pending = new ConcurrentHashMap<>();
    private final Map<JsonElement, CompletableFuture<JsonObject>> incoming = new ConcurrentHashMap<>();

    AcpSession(ManagedAgentRuntime.Launch launch, Path directory, Map<String, String> sessionEnvironment,
                     Client client) throws IOException {
        this.client = client;
        var command = new ArrayList<String>();
        command.add(launch.node().toString());
        command.addAll(launch.args());
        var builder = new ProcessBuilder(command).directory(directory.toFile())
                .redirectError(ProcessBuilder.Redirect.DISCARD);
        builder.environment().remove("NODE_OPTIONS");
        builder.environment().putAll(launch.environment());
        builder.environment().putAll(sessionEnvironment);
        Path traceDirectory = null;
        if ("true".equals(sessionEnvironment.get(AcpSettingsPopup.CAPTURE_ENV)) &&
                !"1".equals(sessionEnvironment.get("CODEX_ACP_JETBRAINS_OLLAMA"))) {
            traceDirectory = Files.createTempDirectory("codex-acp-trace-");
            builder.environment().put("CODEX_ACP_JETBRAINS_TRACE_ROOT", traceDirectory.toString());
        }
        try {
            process = builder.start();
        } catch (IOException | RuntimeException failure) {
            if (traceDirectory != null) FileUtil.delete(traceDirectory.toFile());
            throw failure;
        }
        if (traceDirectory != null) {
            var directoryToDelete = traceDirectory;
            process.onExit().thenRunAsync(() -> FileUtil.delete(directoryToDelete.toFile()),
                    AppExecutorUtil.getAppExecutorService());
        }
        output = new BufferedWriter(new OutputStreamWriter(process.getOutputStream(), StandardCharsets.UTF_8));
        Thread.ofVirtual().name("Codex ACP reader").start(this::receive);
    }

    CompletableFuture<JsonObject> initialize() {
        var clientInfo = object("name", "jetbrains-codex-acp-plugin", "title", "JetBrains Codex ACP Plugin", "version", "0.0.5");
        var capabilities = new JsonObject();
        var sessionCapabilities = new JsonObject();
        sessionCapabilities.add("cursors", new JsonObject());
        var configOptions = new JsonObject();
        configOptions.add("boolean", new JsonObject());
        sessionCapabilities.add("configOptions", configOptions);
        capabilities.add("session", sessionCapabilities);
        var elicitation = new JsonObject();
        elicitation.add("url", new JsonObject());
        elicitation.add("form", new JsonObject());
        capabilities.add("elicitation", elicitation);

        // Request rewind cursors while leaving full-text diff content enabled.
        var supported = new JsonArray();
        supported.add("sessionRewind");
        supported.add("sessionFailure");
        var air = new JsonObject();
        air.addProperty("version", 1);
        air.add("capabilities", supported);
        var jetbrains = new JsonObject();
        jetbrains.add("air", air);
        var metadata = new JsonObject();
        metadata.add("jetbrains", jetbrains);
        metadata.addProperty("terminal_output_delta", true);
        capabilities.add("_meta", metadata);

        var params = new JsonObject();
        params.addProperty("protocolVersion", 1);
        params.add("clientInfo", clientInfo);
        params.add("clientCapabilities", capabilities);
        return request("initialize", params).thenCompose(response -> {
            if (new JsonPrimitive(1).equals(response.get("protocolVersion"))) {
                return CompletableFuture.completedFuture(response);
            }
            return CompletableFuture.failedFuture(new IOException("Codex ACP did not negotiate protocol version 1."));
        });
    }

    CompletableFuture<JsonObject> request(String method, JsonObject params) {
        var id = nextId.incrementAndGet();
        var response = new CompletableFuture<JsonObject>();
        pending.put(id, response);
        var message = object("jsonrpc", "2.0", "method", method);
        message.addProperty("id", id);
        message.add("params", params);
        try {
            send(message);
        } catch (IOException failure) {
            pending.remove(id);
            response.completeExceptionally(failure);
            terminate(failure);
        }
        return response;
    }

    void notify(String method, JsonObject params) {
        var message = object("jsonrpc", "2.0", "method", method);
        message.add("params", params);
        try {
            send(message);
        } catch (IOException failure) {
            terminate(failure);
        }
    }

    private synchronized void send(JsonObject message) throws IOException {
        if (closed.get()) {
            throw new IOException("The ACP connection is closed.");
        }
        output.write(message.toString());
        output.write('\n');
        output.flush();
    }

    private void receive() {
        try (var input = new BufferedReader(new InputStreamReader(process.getInputStream(), StandardCharsets.UTF_8))) {
            for (String line; (line = input.readLine()) != null; ) {
                var message = JsonParser.parseString(line);
                if (message instanceof JsonObject frame) {
                    dispatch(frame);
                }
            }
            terminate(new IOException("The Codex ACP process closed the connection."));
        } catch (IOException | RuntimeException failure) {
            terminate(new IOException("Could not read the Codex ACP connection.", failure));
        }
    }

    private void dispatch(JsonObject frame) {
        var id = frame.get("id");
        var method = string(frame, "method");
        if (!method.isEmpty()) {
            var params = object(frame, "params");
            if (params == null) {
                params = new JsonObject();
            }
            if (id == null || id.isJsonNull()) {
                if ("session/update".equals(method)) {
                    client.update(params);
                } else if ("auth/status_update".equals(method)) {
                    client.authStatus(params);
                } else if ("$/cancel_request".equals(method) && params.get("requestId") instanceof JsonPrimitive requestId) {
                    var request = incoming.get(requestId);
                    if (request != null) {
                        request.cancel(false);
                    }
                }
            } else {
                var response = client.request(method, params);
                if (response == null) {
                    respond(id, null, -32601, "Unsupported client method: " + method);
                } else {
                    incoming.put(id, response);
                    response.whenComplete((result, failure) -> {
                        incoming.remove(id, response);
                        if (closed.get()) {
                            return;
                        }
                        if (response.isCancelled()) {
                            respond(id, null, -32800, "Request cancelled.");
                        } else if (failure == null) {
                            respond(id, result, 0, "");
                        } else {
                            respond(id, null, -32603, "Could not answer the Codex request.");
                        }
                    });
                }
            }
        } else if (id instanceof JsonPrimitive primitive && primitive.isNumber()) {
            var response = pending.remove(primitive.getAsInt());
            if (response != null) {
                var error = object(frame, "error");
                var result = object(frame, "result");
                if (error != null) {
                    response.completeExceptionally(new RpcError(error));
                } else if (result != null || JsonNull.INSTANCE.equals(frame.get("result"))) {
                    response.complete(result == null ? new JsonObject() : result);
                } else {
                    response.completeExceptionally(new IOException("Codex ACP returned an invalid response."));
                }
            }
        }
    }

    private void respond(JsonElement id, JsonObject result, int errorCode, String description) {
        var response = object("jsonrpc", "2.0");
        response.add("id", id);
        if (errorCode == 0) {
            response.add("result", result);
        } else {
            var error = object("message", description);
            error.addProperty("code", errorCode);
            response.add("error", error);
        }
        try {
            send(response);
        } catch (IOException failure) {
            terminate(failure);
        }
    }

    static JsonObject object(String... fields) {
        var result = new JsonObject();
        for (int i = 0; i < fields.length; i += 2) {
            result.addProperty(fields[i], fields[i + 1]);
        }
        return result;
    }

    static JsonObject object(JsonObject object, String key) {
        return object != null && object.get(key) instanceof JsonObject child ? child : null;
    }

    static JsonArray array(JsonObject object, String key) {
        return object != null && object.get(key) instanceof JsonArray values ? values : new JsonArray();
    }

    static String string(JsonObject object, String key) {
        return object != null && object.get(key) instanceof JsonPrimitive value && value.isString() ? value.getAsString() : "";
    }

    private void terminate(IOException failure) {
        if (closed.compareAndSet(false, true)) {
            process.descendants().forEach(ProcessHandle::destroyForcibly);
            process.destroyForcibly();
            pending.forEach((id, request) -> request.completeExceptionally(failure));
            pending.clear();
            incoming.clear();
            client.disconnected(failure);
        }
    }

    @Override
    public void close() {
        terminate(new IOException("The Codex ACP session was closed."));
    }
}
