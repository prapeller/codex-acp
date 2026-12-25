package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.progress.ProgressIndicator;

import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;
import java.util.stream.Stream;

final class CodexHistory {
    private static final Logger LOG = Logger.getInstance(CodexHistory.class);
    private static final String FOLDER_RELOCATIONS = "codex-acp.folder-relocations";
    private static final List<String> ALL_SOURCES = List.of("cli", "vscode", "exec", "appServer", "unknown",
            "subAgent", "subAgentReview", "subAgentCompact", "subAgentThreadSpawn", "subAgentOther");

    record Session(String id, String title, String cwd, Instant updatedAt, boolean archived, String rolloutPath,
                   String projectId, String parentId, String modelProvider) {
        Session withArchived(boolean value) {
            return new Session(id, title, cwd, updatedAt, value, rolloutPath, projectId, parentId, modelProvider);
        }

        Session withTitle(String value) {
            return new Session(id, value, cwd, updatedAt, archived, rolloutPath, projectId, parentId, modelProvider);
        }
    }

    record ProjectGroup(String id, String name, List<Path> roots, Map<Path, Path> relocations) {
        ProjectGroup(String id, String name, List<Path> roots) {
            this(id, name, roots, Map.of());
        }

        Path rootFor(Path directory) {
            return directory == null ? null : Stream.concat(roots.stream(), relocations.keySet().stream())
                    .filter(directory::startsWith).max(Comparator.comparingInt(Path::getNameCount)).orElse(null);
        }

        Path relocate(Path directory) {
            var root = rootFor(directory);
            var replacement = root == null || roots.contains(root) ? null : relocations.get(root);
            return replacement == null ? directory : replacement.resolve(root.relativize(directory));
        }
    }

    record Catalog(List<Session> sessions, List<ProjectGroup> projects, Map<String, CodexChatFolders.Assignment> chatFolders) {}

    record DeleteResult(List<String> deletedIds, String error) {}

    @FunctionalInterface
    interface Request {
        JsonObject request(String method, JsonObject params) throws IOException;
    }

    static Catalog list(Path projectDir, ProgressIndicator indicator) throws IOException {
        List<Session> sessions;
        List<ProjectGroup> projects;
        try (var server = CodexAppServer.openManaged(projectDir)) {
            sessions = listSessions(server::request, indicator, false, "");
            projects = listProjects(server, indicator);
        }
        var chatFolders = new LinkedHashMap<String, CodexChatFolders.Assignment>();
        for (var session : sessions) {
            indicator.checkCanceled();
            try {
                var assignment = CodexChatFolders.assignment(session.id(), session.cwd());
                if (assignment != null) {
                    chatFolders.put(session.id(), assignment);
                }
            } catch (IOException error) {
                LOG.debug("Could not read the recorded working folder for a Codex session", error);
            }
        }
        return new Catalog(sessions, projects, Map.copyOf(chatFolders));
    }

    private static List<Session> listSessions(Request server, ProgressIndicator indicator,
                                              boolean verifyForDeletion, String attachedTo) throws IOException {
        Map<String, Session> sessions = new LinkedHashMap<>();
        for (boolean archived : new boolean[]{false, true}) {
            var params = new JsonObject();
            params.addProperty("limit", 100);
            params.addProperty("sortKey", "updated_at");
            params.addProperty("archived", archived);
            var sources = new JsonArray();
            if (verifyForDeletion) {
                ALL_SOURCES.forEach(sources::add);
            }
            params.add("sourceKinds", sources);
            params.add("modelProviders", new JsonArray());
            if (!attachedTo.isEmpty()) {
                params.addProperty("attachedToThreadId", attachedTo);
            }
            var cursors = new HashSet<String>();
            while (true) {
                indicator.checkCanceled();
                var page = server.request("thread/list", params);
                for (var entry : page.getAsJsonArray("data")) {
                    indicator.checkCanceled();
                    var thread = entry.getAsJsonObject();
                    var parent = attachedTo.isEmpty() ? forkParent(server, thread, verifyForDeletion) : attachedTo;
                    var session = session(thread, archived, parent);
                    sessions.putIfAbsent(session.id(), session);
                }
                if (!nextPage(params, page, cursors)) {
                    break;
                }
            }
        }
        return sessions.values().stream().sorted(Comparator.comparing(Session::updatedAt).reversed()).toList();
    }

    private static Session session(JsonObject thread, boolean archived, String parent) {
        var id = string(thread, "id");
        var title = string(thread, "name");
        if (title.isBlank()) {
            title = string(thread, "preview");
        }
        return new Session(id, title.isBlank() ? id : title, string(thread, "cwd"),
                Instant.ofEpochSecond(thread.get("updatedAt").getAsLong()), archived, string(thread, "path"),
                string(thread, "projectId"), parent, string(thread, "modelProvider"));
    }

    private static String forkParent(Request server, JsonObject thread, boolean verify) throws IOException {
        var parent = string(thread, "forkedFromId");
        var path = string(thread, "path");
        if (!parent.isEmpty() || path.isEmpty()) {
            return parent;
        }
        var id = string(thread, "id");
        try {
            var metadata = CodexRolloutMetadata.read(CodexRolloutMetadata.home(), path);
            if (id.equals(string(metadata, "id"))) {
                return string(metadata, "forked_from_id");
            }
        } catch (IOException | RuntimeException ignored) {
            // Codex can resolve paths that changed after a thread was archived.
        }
        try {
            var params = new JsonObject();
            params.addProperty("threadId", id);
            var stored = CodexAppServer.object(server.request("thread/read", params), "thread");
            return string(stored, "forkedFromId");
        } catch (IOException error) {
            if (verify) {
                throw new IOException("Could not verify the fork history for session " + id + ". " + error.getMessage(), error);
            }
            return "";
        }
    }

    private static List<ProjectGroup> listProjects(CodexAppServer server, ProgressIndicator indicator) throws IOException {
        var projects = new ArrayList<ProjectGroup>();
        var params = new JsonObject();
        params.addProperty("limit", 100);
        var cursors = new HashSet<String>();
        while (true) {
            indicator.checkCanceled();
            var page = server.request("project/list", params);
            for (var entry : page.getAsJsonArray("data")) {
                projects.add(project(entry.getAsJsonObject()));
            }
            if (!nextPage(params, page, cursors)) {
                return List.copyOf(projects);
            }
        }
    }

    static ProjectGroup createProject(Path projectDir, String name, List<Path> folders) throws IOException {
        var roots = new JsonArray();
        folders.forEach(folder -> roots.add(projectRoot(folder)));
        var params = new JsonObject();
        params.addProperty("name", name);
        params.add("roots", roots);
        params.addProperty("idempotencyKey", UUID.randomUUID().toString());
        try (var server = CodexAppServer.openManaged(projectDir)) {
            var created = CodexAppServer.object(server.request("project/create", params), "project");
            if (created == null || string(created, "id").isEmpty()) {
                throw new IOException("Codex did not return the created project.");
            }
            return project(created);
        }
    }

    static ProjectGroup renameProject(Path projectDir, String projectId, String name) throws IOException {
        var params = new JsonObject();
        params.addProperty("projectId", projectId);
        params.addProperty("name", name);
        try (var server = CodexAppServer.openManaged(projectDir)) {
            return updateProject(server, params);
        }
    }

    static void deleteProject(Path projectDir, String projectId) throws IOException {
        var params = new JsonObject();
        params.addProperty("projectId", projectId);
        try (var server = CodexAppServer.openManaged(projectDir)) {
            server.request("project/delete", params);
        }
    }

    static ProjectGroup replaceProjectFolder(Path projectDir, String projectId, Path previous, Path replacement) throws IOException {
        if (!CodexChatFolders.available(replacement)) {
            throw new IOException("The selected source folder is unavailable.");
        }
        try (var server = CodexAppServer.openManaged(projectDir)) {
            var params = new JsonObject();
            params.addProperty("projectId", projectId);
            var data = CodexAppServer.object(server.request("project/read", params), "project");
            if (!projectId.equals(string(data, "id"))) {
                throw new IOException("Codex did not return this project. Refresh Codex History and try again.");
            }
            var current = project(data);
            if (previous != null && !current.roots().contains(previous)) {
                throw new IOException("The project's source folders changed. Refresh Codex History and try again.");
            }
            if (replacement.equals(previous)) {
                return current;
            }

            var roots = new JsonArray();
            for (var entry : data.getAsJsonArray("roots")) {
                var path = CodexChatFolders.absolutePath(string(entry.getAsJsonObject(), "path"));
                if (previous != null && previous.equals(path)) {
                    if (!current.roots().contains(replacement)) {
                        roots.add(projectRoot(replacement));
                    }
                } else {
                    roots.add(entry);
                }
            }
            if (previous == null && !current.roots().contains(replacement)) {
                roots.add(projectRoot(replacement));
            }
            params.add("roots", roots);
            if (previous != null) {
                var stored = CodexAppServer.object(data, "metadata");
                var metadata = stored == null ? new JsonObject() : stored.deepCopy();
                var relocations = new JsonObject();
                current.relocations().forEach((from, to) -> {
                    var target = to.startsWith(previous) ? replacement.resolve(previous.relativize(to)) : to;
                    if (!from.equals(target)) {
                        relocations.addProperty(from.toString(), target.toString());
                    }
                });
                relocations.addProperty(previous.toString(), replacement.toString());
                metadata.addProperty(FOLDER_RELOCATIONS, relocations.toString());
                params.add("metadata", metadata);
            }
            return updateProject(server, params);
        }
    }

    private static ProjectGroup updateProject(CodexAppServer server, JsonObject params) throws IOException {
        var updated = CodexAppServer.object(server.request("project/update", params), "project");
        if (!string(params, "projectId").equals(string(updated, "id"))) {
            throw new IOException("Codex did not confirm the project update.");
        }
        return project(updated);
    }

    private static JsonObject projectRoot(Path folder) {
        var root = new JsonObject();
        root.addProperty("path", folder.toString());
        return root;
    }

    private static ProjectGroup project(JsonObject data) {
        var roots = new ArrayList<Path>();
        for (var entry : data.getAsJsonArray("roots")) {
            var directory = string(entry.getAsJsonObject(), "path");
            try {
                var path = Path.of(directory).normalize();
                if (path.isAbsolute()) {
                    roots.add(path);
                }
            } catch (InvalidPathException ignored) {
                // Projects can have roots on a host with a different filesystem.
            }
        }
        var metadata = CodexAppServer.object(data, "metadata");
        var saved = string(metadata, FOLDER_RELOCATIONS);
        boolean olderMetadata = saved.isEmpty();
        if (olderMetadata && metadata != null) {
            // Older builds stored the same relocation map under a different namespace.
            var candidates = metadata.keySet().stream().filter(key -> key.endsWith(".folder-relocations")).limit(2).toList();
            if (candidates.size() == 1) {
                saved = string(metadata, candidates.getFirst());
            }
        }
        var relocations = new LinkedHashMap<Path, Path>();
        try {
            if (!saved.isEmpty()) {
                var map = JsonParser.parseString(saved).getAsJsonObject();
                for (var from : map.keySet()) {
                    var previous = CodexChatFolders.absolutePath(from);
                    var replacement = CodexChatFolders.absolutePath(string(map, from));
                    if (previous != null && replacement != null
                            && (!olderMetadata || roots.stream().anyMatch(replacement::startsWith))) {
                        relocations.put(previous, replacement);
                    }
                }
            }
        } catch (IllegalStateException | JsonParseException ignored) {
            // Older clients and other integrations can write project metadata.
        }
        return new ProjectGroup(string(data, "id"), string(data, "name"), List.copyOf(roots), Map.copyOf(relocations));
    }

    static Session fork(Path projectDir, String originalId, String targetProvider) throws IOException {
        try (var server = CodexAppServer.openManaged(projectDir, targetProvider)) {
            var params = new JsonObject();
            params.addProperty("threadId", originalId);
            var original = CodexAppServer.object(server.request("thread/read", params), "thread");
            if (!originalId.equals(string(original, "id"))) {
                throw new IOException("Codex did not return the chat to fork.");
            }
            var cwd = targetProvider == null ? CodexChatFolders.workingFolder(originalId, string(original, "cwd")) : projectDir;
            params.addProperty("excludeTurns", true);
            if (targetProvider != null) {
                params.addProperty("modelProvider", targetProvider);
            } else if ("ollama".equals(string(original, "modelProvider"))) {
                params.addProperty("modelProvider", "ollama");
            }
            if (cwd != null) {
                params.addProperty("cwd", cwd.toString());
            }
            var fork = CodexAppServer.object(server.request("thread/fork", params), "thread");
            var forkId = fork == null ? "" : string(fork, "id");
            if (forkId.isBlank() || forkId.equals(originalId)) {
                throw new IOException("Codex did not return a new session for the branch.");
            }
            var saved = session(fork, false, originalId);
            if (targetProvider != null && !targetProvider.equals(saved.modelProvider())) {
                throw new IOException("Codex did not open the branch with the selected provider.");
            }
            return new Session(saved.id(), session(original, false, "").title() + " (branch)", saved.cwd(), saved.updatedAt(), saved.archived(),
                    saved.rolloutPath(), saved.projectId(), saved.parentId(), saved.modelProvider());
        }
    }

    static boolean accountMismatch(String message) {
        return message != null && message.contains("created with a different ChatGPT account or workspace");
    }

    @FunctionalInterface
    interface SavedTurnConsumer {
        void accept(JsonObject turn) throws IOException;
    }

    static JsonObject readSavedTurns(Path projectDir, Session session, ProgressIndicator indicator,
                                    SavedTurnConsumer consumer) throws IOException {
        indicator.checkCanceled();
        try (var server = CodexAppServer.openManaged(projectDir)) {
            var params = threadParams(session);
            var thread = CodexAppServer.object(server.request("thread/read", params), "thread");
            if (!session.id().equals(string(thread, "id"))) {
                throw new IOException("Codex did not return the selected session.");
            }
            if ("paginated".equals(string(thread, "historyMode"))) {
                readPagedTurns(server, params, indicator, consumer);
            } else {
                params.addProperty("includeTurns", true);
                var response = initialHistory(server, "thread/read", params);
                if (response != null) {
                    var saved = CodexAppServer.object(response, "thread");
                    for (var turn : historyArray(saved, "turns")) {
                        indicator.checkCanceled();
                        consumer.accept(turn.getAsJsonObject());
                    }
                }
            }
            return thread;
        }
    }

    private static void readPagedTurns(CodexAppServer server, JsonObject params, ProgressIndicator indicator,
                                       SavedTurnConsumer consumer) throws IOException {
        params.addProperty("itemsView", "full");
        params.addProperty("sortDirection", "desc");
        params.addProperty("limit", 1);
        var response = initialHistory(server, "thread/turns/list", params);
        if (response == null) return;
        var latest = historyArray(response, "data");
        if (latest.isEmpty()) return;

        // Keep the version of the active turn that was saved when the read started.
        var lastTurn = latest.get(0).getAsJsonObject();
        var lastId = string(lastTurn, "id");
        if (lastId.isEmpty()) throw new IOException("Codex returned a turn without an ID.");
        params.addProperty("sortDirection", "asc");
        params.addProperty("limit", 5);
        var cursors = new HashSet<String>();
        JsonObject page;
        do {
            indicator.checkCanceled();
            page = server.request("thread/turns/list", params);
            for (var value : historyArray(page, "data")) {
                indicator.checkCanceled();
                var turn = value.getAsJsonObject();
                if (lastId.equals(string(turn, "id"))) {
                    consumer.accept(lastTurn);
                    return;
                }
                consumer.accept(turn);
            }
        } while (nextPage(params, page, cursors));
        throw new IOException("The saved session changed during export. Try exporting it again.");
    }

    private static JsonObject initialHistory(CodexAppServer server, String method, JsonObject params) throws IOException {
        try {
            return server.request(method, params);
        } catch (IOException error) {
            if (error.getMessage() != null && error.getMessage().contains("not materialized")) return null;
            throw error;
        }
    }

    static JsonArray historyArray(JsonObject object, String field) throws IOException {
        if (object != null && object.get(field) instanceof JsonArray values) return values;
        throw new IOException("Codex returned incomplete session history (missing " + field + ").");
    }

    static void setArchived(Path projectDir, Session session) throws IOException {
        change(projectDir, session, session.archived() ? "thread/unarchive" : "thread/archive");
    }

    static Session renameChat(Path projectDir, Session session, String name) throws IOException {
        var params = threadParams(session);
        params.addProperty("name", name);
        try (var server = CodexAppServer.openManaged(projectDir)) {
            server.request("thread/name/set", params);
        }
        return session.withTitle(name);
    }

    static Session moveChat(Path projectDir, Session session, String projectId) throws IOException {
        var params = threadParams(session);
        params.addProperty("projectId", projectId);
        try (var server = CodexAppServer.openManaged(projectDir)) {
            var updated = CodexAppServer.object(server.request("thread/metadata/update", params), "thread");
            if (!session.id().equals(string(updated, "id")) || !projectId.equals(string(updated, "projectId"))) {
                throw new IOException("Codex did not confirm the chat's project change.");
            }
            return session(updated, session.archived(), session.parentId());
        }
    }

    static List<Session> deletePlan(Path projectDir, String rootId, ProgressIndicator indicator) throws IOException {
        try (var server = CodexAppServer.openManaged(projectDir)) {
            return deletePlan(server::request, rootId, indicator);
        }
    }

    static List<Session> deletePlan(Request server, String rootId, ProgressIndicator indicator) throws IOException {
        Map<String, Session> sessions = new LinkedHashMap<>();
        listSessions(server, indicator, true, "").forEach(session -> sessions.put(session.id(), session));
        var branch = new CodexSessionTree(sessions.values()).branch(rootId);
        if (branch.isEmpty()) {
            throw new IOException("The selected chat is no longer in Codex history.");
        }
        var pending = new ArrayDeque<>(branch);
        var scanned = new HashSet<String>();
        while (!pending.isEmpty()) {
            var parent = pending.removeFirst();
            if (!scanned.add(parent.id())) {
                continue;
            }
            for (var attached : listSessions(server, indicator, true, parent.id())) {
                if (!sessions.containsKey(attached.id())) {
                    sessions.put(attached.id(), attached);
                    pending.addAll(new CodexSessionTree(sessions.values()).branch(attached.id()));
                }
            }
        }
        return new CodexSessionTree(sessions.values()).branch(rootId);
    }

    static DeleteResult deleteBranch(Path projectDir, List<Session> confirmed, Predicate<String> releaseLocalWriter,
                                     ProgressIndicator indicator) throws IOException {
        try (var server = CodexAppServer.openManaged(projectDir)) {
            return deleteBranch(server::request, confirmed, releaseLocalWriter, indicator);
        }
    }

    static DeleteResult deleteBranch(Request server, List<Session> confirmed, Predicate<String> releaseLocalWriter,
                                     ProgressIndicator indicator) throws IOException {
        var current = deletePlan(server, confirmed.getFirst().id(), indicator);
        if (!ids(confirmed).equals(ids(current))) {
            throw new IOException("The branch changed. Choose Delete again to review the updated list.");
        }
        var deleted = new ArrayList<String>();
        for (var session : current.reversed()) {
            indicator.setText2(session.title());
            try {
                delete(server, session, () -> releaseLocalWriter.test(session.id()));
                deleted.add(session.id());
            } catch (IOException error) {
                var message = error.getMessage();
                if (message != null && message.contains("forked history still references it")) {
                    message = "Codex found a dependent branch. Refresh and review the branch before trying again.";
                }
                return new DeleteResult(List.copyOf(deleted), message == null ? "Codex could not delete this session." : message);
            }
        }
        return new DeleteResult(List.copyOf(deleted), null);
    }

    private static Set<String> ids(List<Session> sessions) {
        return sessions.stream().map(Session::id).collect(Collectors.toSet());
    }

    private static void delete(Request server, Session session, BooleanSupplier releaseLocalWriter) throws IOException {
        var params = threadParams(session);
        int retries = 0;
        while (true) {
            try {
                server.request("thread/delete", params);
                return;
            } catch (IOException error) {
                var message = error.getMessage();
                if (message == null || !message.contains("thread " + session.id() + " already has an active writer")) {
                    throw error;
                }
                if ((retries == 0 && !releaseLocalWriter.getAsBoolean()) || retries == 12) {
                    throw new IOException("A Codex process still has this chat open. Close the session there or quit that client, then retry Delete.", error);
                }
                retries++;
                try {
                    Thread.sleep(250);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted while waiting for Codex to close the chat.", interrupted);
                }
            }
        }
    }

    private static void change(Path projectDir, Session session, String method) throws IOException {
        try (var server = CodexAppServer.openManaged(projectDir)) {
            server.request(method, threadParams(session));
        }
    }

    private static JsonObject threadParams(Session session) {
        var params = new JsonObject();
        params.addProperty("threadId", session.id());
        return params;
    }

    private static boolean nextPage(JsonObject params, JsonObject page, Set<String> cursors) throws IOException {
        var cursor = string(page, "nextCursor");
        if (cursor.isEmpty()) {
            return false;
        }
        if (!cursors.add(cursor)) {
            throw new IOException("Codex repeated a history cursor.");
        }
        params.addProperty("cursor", cursor);
        return true;
    }

    private static String string(JsonObject value, String key) {
        return CodexRolloutMetadata.text(value, key);
    }
}
