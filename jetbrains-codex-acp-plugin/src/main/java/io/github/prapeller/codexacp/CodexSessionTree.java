package io.github.prapeller.codexacp;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

final class CodexSessionTree {
    record Row(CodexHistory.Session session, CodexHistory.Session root, int depth, boolean matchesFilter) {}

    private record Node(CodexHistory.Session session, int depth) {}

    private record ProjectRow(String projectId, Row row) {}

    private final Map<String, CodexHistory.Session> sessions = new LinkedHashMap<>();
    private final Map<String, List<CodexHistory.Session>> children = new HashMap<>();

    CodexSessionTree(Collection<CodexHistory.Session> sessions) {
        for (var session : sessions) {
            this.sessions.put(session.id(), session);
            children.computeIfAbsent(session.parentId(), key -> new ArrayList<>()).add(session);
        }
    }

    List<CodexHistory.Session> branch(String id) {
        var root = sessions.get(id);
        if (root == null) {
            return List.of();
        }
        var rows = new ArrayList<Row>();
        append(root, sessions.keySet(), sessions.keySet(), new HashSet<>(), rows);
        return rows.stream().map(Row::session).toList();
    }

    List<Row> visible(String search, boolean archived) {
        return visible(search, archived, CodexHistory.Session::cwd);
    }

    List<Row> visible(String search, boolean archived, Function<CodexHistory.Session, String> directory) {
        var query = search.strip().toLowerCase(Locale.ROOT);
        Set<String> matching = new HashSet<>();
        Set<String> included = new HashSet<>();
        for (var session : sessions.values()) {
            if (session.archived() == archived && (session.title().toLowerCase(Locale.ROOT).contains(query)
                    || directory.apply(session).toLowerCase(Locale.ROOT).contains(query) || session.id().contains(query))) {
                matching.add(session.id());
                for (var ancestor = session; ancestor != null && included.add(ancestor.id());
                        ancestor = sessions.get(ancestor.parentId())) {
                    // Keep the path to each result visible even when an ancestor is archived.
                }
            }
        }
        var rows = new ArrayList<Row>();
        Set<String> visited = new HashSet<>();
        for (var session : sessions.values()) {
            if (!sessions.containsKey(session.parentId())) {
                append(session, included, matching, visited, rows);
            }
        }
        for (var session : sessions.values()) {
            if (included.contains(session.id()) && !visited.contains(session.id())) {
                append(session, included, matching, visited, rows);
            }
        }
        return rows;
    }

    static Map<String, List<Row>> groupByProject(List<Row> rows, List<CodexHistory.ProjectGroup> projects) {
        return groupByProject(rows, projects, session -> null);
    }

    static Map<String, List<Row>> groupByProject(List<Row> rows, List<CodexHistory.ProjectGroup> projects,
                                                Function<CodexHistory.Session, String> movedProject) {
        var grouped = new LinkedHashMap<String, List<Row>>();
        var placed = new HashMap<String, ProjectRow>();
        for (var row : rows) {
            var session = row.session();
            var parent = placed.get(session.parentId());
            var inheritedProject = parent == null ? projectFor(row.root(), projects) : parent.projectId();
            var projectId = movedProject.apply(session);
            if (projectId == null) {
                projectId = inheritedProject;
            }
            var displayed = row;
            if (!projectId.equals(inheritedProject)) {
                displayed = new Row(session, session, 0, row.matchesFilter());
            } else if (parent != null) {
                displayed = new Row(session, parent.row().root(), parent.row().depth() + 1, row.matchesFilter());
            }
            placed.put(session.id(), new ProjectRow(projectId, displayed));
            grouped.computeIfAbsent(projectId, id -> new ArrayList<>()).add(displayed);
        }
        return grouped;
    }

    static String projectFor(CodexHistory.Session session, List<CodexHistory.ProjectGroup> projects) {
        if (projects.stream().anyMatch(entry -> entry.id().equals(session.projectId()))) {
            return session.projectId();
        }
        var cwd = CodexChatFolders.absolutePath(session.cwd());
        String best = "";
        int depth = -1;
        for (var candidate : projects) {
            var root = candidate.rootFor(cwd);
            if (root != null && root.getNameCount() > depth) {
                best = candidate.id();
                depth = root.getNameCount();
            }
        }
        return best;
    }

    private void append(CodexHistory.Session root, Set<String> included, Set<String> matching,
                        Set<String> visited, List<Row> rows) {
        var pending = new ArrayDeque<Node>();
        pending.push(new Node(root, 0));
        while (!pending.isEmpty()) {
            var node = pending.pop();
            var id = node.session().id();
            if (!included.contains(id) || !visited.add(id)) {
                continue;
            }
            rows.add(new Row(node.session(), root, node.depth(), matching.contains(id)));
            for (var child : children.getOrDefault(id, List.of()).reversed()) {
                pending.push(new Node(child, node.depth() + 1));
            }
        }
    }
}
