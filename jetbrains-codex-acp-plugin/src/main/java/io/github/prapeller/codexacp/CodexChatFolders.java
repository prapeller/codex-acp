package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.application.PathManager;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

final class CodexChatFolders {
    private CodexChatFolders() {}

    record Assignment(Path folder, boolean explicit) {}

    static Path storage() {
        return PathManager.getConfigDir().resolve("codex-acp").resolve("chat-folders");
    }

    static Path absolutePath(String value) {
        try {
            var path = Path.of(value).normalize();
            return path.isAbsolute() ? path : null;
        } catch (InvalidPathException ignored) {
            return null;
        }
    }

    static boolean available(Path folder) {
        return folder != null && Files.isDirectory(folder) && Files.isReadable(folder);
    }

    static Path workingFolder(String threadId, String original) throws IOException {
        var assignment = assignment(threadId, original);
        return assignment == null ? absolutePath(original) : assignment.folder();
    }

    static Assignment assignment(String threadId, String original) throws IOException {
        var stored = absolutePath(original);
        try {
            var data = JsonParser.parseString(Files.readString(file(threadId))).getAsJsonObject();
            var saved = absolutePath(CodexRolloutMetadata.text(data, "folder"));
            if (saved != null && (original.equals(CodexRolloutMetadata.text(data, "original")) || saved.equals(stored))) {
                return new Assignment(saved, "true".equals(CodexRolloutMetadata.text(data, "explicit")));
            }
        } catch (NoSuchFileException ignored) {
            return null;
        } catch (JsonParseException | IllegalStateException error) {
            throw new IOException("Could not read the chat's saved working folder.", error);
        }
        return null;
    }

    static void remember(String threadId, String original, Assignment assignment) throws IOException {
        var folder = assignment.folder();
        if (!available(folder) || !folder.isAbsolute()) {
            throw new IOException("The selected working folder is unavailable. Choose another folder.");
        }
        var target = file(threadId);
        if (!assignment.explicit() && folder.equals(absolutePath(original)) && !Files.exists(target)) {
            return;
        }

        var data = new JsonObject();
        data.addProperty("original", original);
        data.addProperty("folder", folder.toString());
        data.addProperty("explicit", assignment.explicit());
        Files.createDirectories(target.getParent());
        var temporary = Files.createTempFile(target.getParent(), "folder-", ".tmp");
        try {
            Files.writeString(temporary, data.toString());
            Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    private static Path file(String threadId) throws IOException {
        if (!threadId.matches("[A-Za-z0-9_-]{1,128}")) {
            throw new IOException("Codex returned an invalid session ID.");
        }
        return storage().resolve(threadId + ".json");
    }
}
