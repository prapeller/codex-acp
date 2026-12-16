package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static io.github.prapeller.codexacp.CodexAppServer.object;

final class AccountLimits {
    private static final String AGENT = "codex-acp";

    record Window(int minutes, int remainingPercent, Instant resetsAt) {}

    static List<Window> read(Path projectDir) throws IOException {
        var configPath = Path.of(System.getProperty("user.home"), ".jetbrains", "acp.json");
        if (!Files.isRegularFile(configPath)) {
            throw new IOException("Register codex-acp in JetBrains AI Chat first.");
        }
        var config = parseObject(Files.readString(configPath));
        var agent = object(object(config, "agent_servers"), AGENT);
        if (agent == null || !agent.has("command")) {
            throw new IOException("Register codex-acp in JetBrains AI Chat first.");
        }

        // Reuse the configured launcher's pinned Codex CLI and account environment.
        var command = new ArrayList<String>();
        command.add(agent.get("command").getAsString());
        if (agent.has("args")) {
            for (var argument : agent.getAsJsonArray("args")) {
                command.add(argument.getAsString());
            }
        }
        var env = new HashMap<String, String>();
        var environment = object(agent, "env");
        if (environment != null) {
            for (var entry : environment.entrySet()) {
                env.put(entry.getKey(), entry.getValue().getAsString());
            }
        }
        try (var server = CodexAppServer.open(projectDir, command, env)) {
            return readWindows(server);
        }
    }

    static List<Window> readManaged(Path projectDir) throws IOException {
        try (var server = CodexAppServer.openManaged(projectDir)) {
            return readWindows(server);
        }
    }

    private static List<Window> readWindows(CodexAppServer server) throws IOException {
        var result = server.request("account/rateLimits/read", null);
        var bucket = object(object(result, "rateLimitsByLimitId"), "codex");
        if (bucket == null) {
            bucket = object(result, "rateLimits");
        }
        var windows = new ArrayList<Window>(2);
        addWindow(windows, object(bucket, "primary"));
        addWindow(windows, object(bucket, "secondary"));
        return List.copyOf(windows);
    }

    private static void addWindow(List<Window> windows, JsonObject source) {
        if (source == null || !hasValue(source, "windowDurationMins") || !hasValue(source, "usedPercent")) {
            return;
        }
        int minutes = source.get("windowDurationMins").getAsInt();
        double used = source.get("usedPercent").getAsDouble();
        if (minutes <= 0 || !Double.isFinite(used)) {
            return;
        }
        int remaining = (int) Math.round(Math.max(0, Math.min(100, 100 - used)));
        Instant reset = hasValue(source, "resetsAt") ? Instant.ofEpochSecond(source.get("resetsAt").getAsLong()) : null;
        windows.add(new Window(minutes, remaining, reset));
    }

    private static boolean hasValue(JsonObject source, String key) {
        return source.has(key) && !source.get(key).isJsonNull();
    }

    private static JsonObject parseObject(String json) {
        return JsonParser.parseString(json).getAsJsonObject();
    }

}
