package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

final class CodexRolloutMetadata {
    private CodexRolloutMetadata() {}

    static Path home() throws IOException {
        var configured = System.getenv("CODEX_HOME");
        return (configured == null || configured.isBlank()
                ? Path.of(System.getProperty("user.home"), ".codex") : Path.of(configured)).toRealPath();
    }

    static JsonObject read(Path home, String rolloutPath) throws IOException {
        var rollout = Path.of(rolloutPath).toRealPath();
        if ((!rollout.startsWith(home.resolve("sessions")) && !rollout.startsWith(home.resolve("archived_sessions")))
                || !Files.isRegularFile(rollout)) {
            return null;
        }
        try (var reader = Files.newBufferedReader(rollout)) {
            var header = reader.readLine();
            if (header == null) {
                return null;
            }
            var entry = JsonParser.parseString(header).getAsJsonObject();
            return "session_meta".equals(text(entry, "type")) ? CodexAppServer.object(entry, "payload") : null;
        }
    }

    static String text(JsonObject object, String field) {
        var value = object == null ? null : object.get(field);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }
}
