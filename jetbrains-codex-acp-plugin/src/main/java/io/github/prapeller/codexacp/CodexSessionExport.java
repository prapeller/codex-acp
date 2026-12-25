package io.github.prapeller.codexacp;

import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.util.io.FileUtil;

import java.io.BufferedWriter;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.StringJoiner;
import java.util.regex.Pattern;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

import static io.github.prapeller.codexacp.AcpSession.array;
import static io.github.prapeller.codexacp.AcpSession.string;

final class CodexSessionExport {
    enum Format {
        TXT, ZIP;

        String extension() { return "." + name().toLowerCase(Locale.ROOT); }
    }

    private static final Pattern DESKTOP_ATTACHMENT = Pattern.compile(
            "(?m)^## (.+?): ((?:/|[A-Za-z]:[\\\\/]|file://)[^\\r\\n]+)$");

    private CodexSessionExport() {}

    static void save(Path projectDir, CodexHistory.Session session, Path destination, Format format,
                     boolean replace, ProgressIndicator indicator) throws IOException {
        var staging = Files.createTempDirectory(destination.getParent(), ".codex-export-");
        try {
            var transcript = staging.resolve("transcript.txt");
            var output = transcript;
            if (format == Format.ZIP) {
                output = staging.resolve("session.zip");
                writeZip(projectDir, session, output, transcript, staging.resolve("events.jsonl"), indicator);
            } else {
                try (var writer = Files.newBufferedWriter(transcript)) {
                    CodexHistory.readSavedTurns(projectDir, session, indicator, turn -> {
                        for (var item : CodexHistory.historyArray(turn, "items")) {
                            indicator.checkCanceled();
                            writeMessage(writer, item.getAsJsonObject());
                        }
                    });
                }
            }
            indicator.checkCanceled();
            if (replace) {
                try {
                    Files.move(output, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException unsupported) {
                    Files.move(output, destination, StandardCopyOption.REPLACE_EXISTING);
                }
            } else {
                Files.move(output, destination);
            }
        } finally {
            FileUtil.delete(staging.toFile());
        }
    }

    private static void writeZip(Path projectDir, CodexHistory.Session session, Path zipPath, Path transcript,
                                 Path events, ProgressIndicator indicator) throws IOException {
        var started = Instant.now();
        var attachments = new JsonArray();
        try (var zip = new ZipOutputStream(Files.newOutputStream(zipPath))) {
            JsonObject thread;
            try (var text = Files.newBufferedWriter(transcript); var history = Files.newBufferedWriter(events)) {
                thread = CodexHistory.readSavedTurns(projectDir, session, indicator, turn -> {
                    var turnId = string(turn, "id");
                    for (var value : CodexHistory.historyArray(turn, "items")) {
                        indicator.checkCanceled();
                        var item = value.getAsJsonObject();
                        writeMessage(text, item);
                        writeEvent(history, turnId, "item", item);
                        writeAttachments(zip, attachments, item, indicator);
                    }
                    var details = new JsonObject();
                    turn.entrySet().forEach(field -> {
                        if (!field.getKey().equals("items")) details.add(field.getKey(), field.getValue());
                    });
                    writeEvent(history, turnId, "turn", details);
                });
            }
            var manifest = new JsonObject();
            manifest.addProperty("formatVersion", 1);
            manifest.addProperty("snapshotStartedAt", started.toString());
            manifest.addProperty("id", session.id());
            var latestTitle = string(thread, "name");
            manifest.addProperty("title", latestTitle.isBlank() ? session.title() : latestTitle);
            manifest.addProperty("archived", session.archived());
            for (var key : List.of("cwd", "model", "modelProvider", "projectId", "createdAt", "updatedAt", "status", "historyMode")) {
                if (thread.has(key)) manifest.add(key, thread.get(key));
            }
            var parentId = string(thread, "forkedFromId");
            if (parentId.isEmpty()) parentId = session.parentId();
            if (!parentId.isEmpty()) manifest.addProperty("forkedFromId", parentId);
            manifest.add("attachments", attachments);
            zip.putNextEntry(new ZipEntry("session.json"));
            var json = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create().toJson(manifest);
            zip.write((json + "\n").getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();
            for (var document : List.of(transcript, events)) {
                try (var input = Files.newInputStream(document)) {
                    zipEntry(zip, document.getFileName().toString(), input, indicator);
                }
            }
        }
    }

    private static void writeMessage(BufferedWriter writer, JsonObject item) throws IOException {
        String role;
        String text;
        switch (string(item, "type")) {
            case "userMessage" -> {
                role = "User";
                var blocks = new StringJoiner("\n\n");
                for (var value : array(item, "content")) {
                    var block = value.getAsJsonObject();
                    if ("text".equals(string(block, "type"))) blocks.add(string(block, "text"));
                }
                text = blocks.toString();
            }
            case "agentMessage" -> {
                role = "Assistant";
                text = string(item, "text");
            }
            default -> { return; }
        }
        if (text.isEmpty()) return;
        writer.write(role + "\n");
        writer.write(text);
        writer.write("\n\n");
    }

    private static void writeEvent(BufferedWriter writer, String turnId, String type, JsonObject data) throws IOException {
        var event = new JsonObject();
        event.addProperty("type", type);
        event.addProperty("turnId", turnId);
        event.add(type, data);
        writer.write(event.toString());
        writer.write('\n');
    }

    private static void writeAttachments(ZipOutputStream zip, JsonArray manifest, JsonObject item,
                                         ProgressIndicator indicator) throws IOException {
        var itemId = string(item, "id");
        switch (string(item, "type")) {
            case "userMessage" -> {
                for (var value : array(item, "content")) {
                    var block = value.getAsJsonObject();
                    var type = string(block, "type");
                    switch (type) {
                        case "image", "audio" -> {
                            var source = string(block, "url");
                            if (source.isEmpty()) source = "file-id:" + string(block, "fileId");
                            writeAttachment(zip, manifest, itemId, mediaName(type, source), source, indicator);
                        }
                        case "localImage", "localAudio", "mention" -> {
                            var source = string(block, "path");
                            var name = string(block, "name");
                            writeAttachment(zip, manifest, itemId, name.isEmpty() ? fileName(source) : name, source, indicator);
                        }
                        case "text" -> writeLinkedFiles(zip, manifest, itemId, string(block, "text"), indicator);
                    }
                }
            }
            case "imageGeneration" -> {
                var source = string(item, "savedPath");
                var embedded = string(item, "result");
                if (!embedded.isEmpty()) source = "data:image/png;base64," + embedded;
                if (source.isEmpty() && !string(item, "fileId").isEmpty()) source = "file-id:" + string(item, "fileId");
                if (!source.isEmpty()) writeAttachment(zip, manifest, itemId, mediaName("image", source), source, indicator);
            }
        }
    }

    private static void writeLinkedFiles(ZipOutputStream zip, JsonArray manifest, String itemId, String text,
                                         ProgressIndicator indicator) throws IOException {
        if (text.startsWith("[@") && AcpAttachment.fromSavedLink(text) instanceof AcpAttachment.LinkedResource link) {
            writeAttachment(zip, manifest, itemId, link.name().substring(1), link.uri(), indicator);
        }
        // The desktop client may serialize several attachments in a single prompt block.
        if (text.startsWith("# Files pasted by the user:\n") || text.startsWith("# Files mentioned by the user:\n")) {
            int end = text.indexOf("\n## My request:\n");
            if (end < 0) return;
            var files = DESKTOP_ATTACHMENT.matcher(text).region(0, end);
            while (files.find()) {
                writeAttachment(zip, manifest, itemId, files.group(1), files.group(2), indicator);
            }
        }
    }

    private static void writeAttachment(ZipOutputStream zip, JsonArray manifest, String itemId, String name,
                                        String source, ProgressIndicator indicator) throws IOException {
        indicator.checkCanceled();
        var entry = new JsonObject();
        entry.addProperty("itemId", itemId);
        entry.addProperty("name", name);
        entry.addProperty("source", source.startsWith("data:") ? "embedded" : source);
        manifest.add(entry);
        try (var input = openAttachment(source)) {
            if (input == null) {
                entry.addProperty("status", "unavailable");
                return;
            }
            var path = "attachments/" + manifest.size() + "-" + safeName(name);
            zipEntry(zip, path, input, indicator);
            entry.addProperty("status", "included");
            entry.addProperty("archivePath", path);
        }
    }

    private static InputStream openAttachment(String source) {
        try {
            if (source.startsWith("data:")) {
                int separator = source.indexOf(";base64,");
                return separator < 0 ? null : new ByteArrayInputStream(Base64.getDecoder().decode(source.substring(separator + 8)));
            }
            Path file;
            if (source.startsWith("file:")) {
                var uri = URI.create(source);
                if (uri.getAuthority() != null || uri.getPath() == null || uri.getPath().startsWith("//")) return null;
                file = Path.of(uri);
            } else {
                if (source.startsWith("//") || source.startsWith("\\\\")) return null;
                file = Path.of(source);
            }
            return file.isAbsolute() && Files.isRegularFile(file) ? Files.newInputStream(file) : null;
        } catch (IOException | IllegalArgumentException | SecurityException unavailable) {
            return null;
        }
    }

    private static String mediaName(String kind, String source) {
        if (!source.startsWith("data:") && !source.startsWith("file-id:")) return fileName(source);
        int slash = source.indexOf('/');
        int end = source.indexOf(';');
        if (slash < 0 || end <= slash + 1) return kind;
        var subtype = source.substring(slash + 1, end);
        return kind + "." + (subtype.equals("jpeg") ? "jpg" : subtype.equals("svg+xml") ? "svg" : subtype);
    }

    private static String fileName(String source) {
        int index = Math.max(source.lastIndexOf('/'), source.lastIndexOf('\\'));
        return source.substring(index + 1);
    }

    static String safeName(String name) {
        var safe = name.replaceAll("[\\p{Cntrl}<>:\"/\\\\|?*]", "_").strip().replaceFirst("[. ]+$", "");
        if (safe.isEmpty()) return "session";
        int length = Math.min(safe.codePointCount(0, safe.length()), 56);
        return safe.substring(0, safe.offsetByCodePoints(0, length));
    }

    private static void zipEntry(ZipOutputStream zip, String path, InputStream input,
                                 ProgressIndicator indicator) throws IOException {
        zip.putNextEntry(new ZipEntry(path));
        var buffer = new byte[64 * 1024];
        for (int count; (count = input.read(buffer)) != -1; ) {
            indicator.checkCanceled();
            zip.write(buffer, 0, count);
        }
        zip.closeEntry();
    }
}
