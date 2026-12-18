package io.github.prapeller.codexacp;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.comparison.ComparisonManager;
import com.intellij.diff.comparison.ComparisonPolicy;
import com.intellij.diff.comparison.DiffTooBigException;
import com.intellij.diff.editor.SimpleDiffVirtualFile;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.icons.AllIcons;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.project.Project;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;

import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.FlowLayout;
import java.awt.event.ActionListener;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Objects;

import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

final class AcpDiff {
    private final Path path;
    private final String before;
    private final String after;
    private final boolean full;
    private final boolean moved;
    private final Counts counts;
    private SimpleDiffVirtualFile preview;

    private record Counts(int added, int removed) {}

    private AcpDiff(Path path, String before, String after, boolean full, boolean moved, Counts counts) {
        this.path = path;
        this.before = before;
        this.after = after;
        this.full = full;
        this.moved = moved;
        this.counts = counts;
    }

    Path path() {
        return path;
    }

    String before() { return before; }
    String after() { return after; }
    boolean isFull() { return full; }
    boolean canRestore() { return full && !moved; }

    static AcpDiff fromContent(JsonObject diff, Path directory) {
        var name = string(diff, "path");
        if (name.isBlank()) {
            return null;
        }
        try {
            var path = directory.resolve(name).normalize();
            var meta = object(diff, "_meta");
            var kind = string(meta, "kind");
            var oldText = diff.get("oldText");
            var newText = diff.get("newText");
            boolean added = "add".equals(kind);
            boolean deleted = "delete".equals(kind);
            if (path.getFileName() == null || !text(newText) || (!added && !text(oldText))) {
                return null;
            }
            boolean partial = meta != null && meta.get("partial") instanceof JsonPrimitive flag && flag.getAsBoolean();
            var counts = partial && meta.get("added") instanceof JsonPrimitive plus && plus.isNumber()
                    && meta.get("removed") instanceof JsonPrimitive minus && minus.isNumber()
                    ? new Counts(plus.getAsInt(), minus.getAsInt()) : null;
            return new AcpDiff(path, added ? null : oldText.getAsString(), deleted ? null : newText.getAsString(),
                    !partial && (added || deleted || "update".equals(kind)), !string(meta, "previousPath").isBlank(), counts);
        } catch (InvalidPathException invalid) {
            return null;
        }
    }

    private static boolean text(JsonElement value) {
        return value instanceof JsonPrimitive primitive && primitive.isString();
    }

    AcpDiff followedBy(AcpDiff next) {
        if (canRestore() && next.canRestore() && Objects.equals(after, next.before)) {
            return new AcpDiff(path, before, next.after, true, false, null);
        }
        return new AcpDiff(path, next.before, next.after, false, moved || next.moved, next.counts);
    }

    JPanel fileRow(Project project, Path directory) {
        var row = new JPanel(new BorderLayout(JBUI.scale(6), 0));
        row.setOpaque(false);
        var name = path.getFileName().toString();
        var link = new ActionLink(name, (ActionListener) event -> open(project, directory));
        link.putClientProperty("html.disable", true);
        AcpTooltip.set(link, path.toString());
        var icon = FileTypeManager.getInstance().getFileTypeByFileName(name).getIcon();
        link.setIcon(icon == null ? AllIcons.FileTypes.Any_type : icon);
        row.add(link, BorderLayout.CENTER);
        var stats = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(6), 0));
        stats.setOpaque(false);
        var added = new JBLabel();
        added.setForeground(JBColor.namedColor("VersionControl.FileStatus.ADDED", new JBColor(0x207a3b, 0x7bc791)));
        var removed = new JBLabel();
        removed.setForeground(JBColor.namedColor("VersionControl.FileStatus.DELETED", new JBColor(0xb03036, 0xf28b8b)));
        stats.add(added);
        stats.add(removed);
        row.add(stats, BorderLayout.EAST);
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            var calculated = lineCounts();
            SwingUtilities.invokeLater(() -> {
                if (!project.isDisposed() && calculated != null) {
                    added.setText("+" + calculated.added());
                    removed.setText("−" + calculated.removed());
                }
            });
        });
        return row;
    }

    private Counts lineCounts() {
        if (counts != null) {
            return counts;
        }
        if (before == null || after == null) {
            return new Counts(after == null ? 0 : (int) after.lines().count(), before == null ? 0 : (int) before.lines().count());
        }
        try {
            var fragments = ComparisonManager.getInstance().compareLines(before, after, ComparisonPolicy.DEFAULT,
                    new EmptyProgressIndicator());
            int added = 0;
            int removed = 0;
            for (var fragment : fragments) {
                removed += fragment.getEndLine1() - fragment.getStartLine1();
                added += fragment.getEndLine2() - fragment.getStartLine2();
            }
            return new Counts(added, removed);
        } catch (DiffTooBigException ignored) {
            return null;
        }
    }

    private SimpleDiffRequest request(Project project) {
        var factory = DiffContentFactory.getInstance();
        var type = FileTypeManager.getInstance().getFileTypeByFileName(path.getFileName().toString());
        return new SimpleDiffRequest(path.getFileName().toString(), factory.create(project, Objects.toString(before, ""), type),
                factory.create(project, Objects.toString(after, ""), type), full ? "Before" : "Before (excerpt)",
                full ? "After" : "After (excerpt)");
    }

    boolean open(Project project, Path directory) {
        if (project.isDisposed() || path.getFileName() == null) {
            return false;
        }
        if (preview == null) {
            preview = new SimpleDiffVirtualFile(request(project));
            preview.putUserData(FileEditorManager.USE_CURRENT_WINDOW, true);
        }
        var editor = FileEditorManager.getInstance(project);
        if (editor.openFile(preview, true).length == 0 && !editor.isFileOpen(preview)) {
            return false;
        }
        SwingUtilities.invokeLater(() -> {
            if (!project.isDisposed()) {
                AcpProjectFiles.reveal(project, directory, path);
            }
        });
        return true;
    }
}
