package io.github.prapeller.codexacp;

import com.intellij.openapi.command.WriteCommandAction;
import com.intellij.openapi.fileEditor.FileDocumentManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VirtualFile;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

final class AcpRollback {
    private AcpRollback() {}

    static void restore(Project project, List<AcpDiff> changes) throws IOException {
        apply(project, changes, false);
    }

    static void reapply(Project project, List<AcpDiff> changes) throws IOException {
        apply(project, changes, true);
    }

    private static void apply(Project project, List<AcpDiff> changes, boolean reapply) throws IOException {
        if (changes.isEmpty()) {
            return;
        }
        var files = LocalFileSystem.getInstance();
        var plan = new ArrayList<RestoreFile>();
        for (var change : changes) {
            var path = change.path();
            if (!change.canRestore() || !path.isAbsolute()) {
                throw new IOException("A complete file snapshot is unavailable for " + path);
            }
            var parentPath = path.getParent();
            if (parentPath == null || !parentPath.equals(parentPath.toRealPath())) {
                throw new IOException("Cannot safely restore the parent directory of " + path);
            }
            var parent = files.refreshAndFindFileByNioFile(parentPath);
            if (parent == null || !parent.isDirectory()) {
                throw new IOException("The parent directory is unavailable for " + path);
            }
            parent.refresh(false, false);
            var before = bytes(change.before());
            var after = bytes(change.after());
            plan.add(reapply ? new RestoreFile(path, parent, before, after) : new RestoreFile(path, parent, after, before));
        }

        var command = reapply ? "Restore Files After Failed Codex Rollback" : "Roll Back Codex Changes";
        WriteCommandAction.writeCommandAction(project).withName(command).run(() -> {
            for (var file : plan) {
                file.verify(file.current());
            }
            var completed = new ArrayList<RestoreFile>();
            try {
                for (var file : plan) {
                    file.verify(file.current());
                    file.write(file.original());
                    completed.add(file);
                }
            } catch (IOException | RuntimeException error) {
                var failed = new ArrayList<Path>();
                for (var file : completed.reversed()) {
                    try {
                        file.verify(file.original());
                        file.write(file.current());
                    } catch (IOException | RuntimeException retry) {
                        failed.add(file.path());
                        error.addSuppressed(retry);
                    }
                }
                if (!failed.isEmpty()) {
                    throw new IOException("Rollback stopped. Check these files before retrying: " + failed, error);
                }
                throw error;
            }
        });
    }

    private static byte[] bytes(String text) {
        return text == null ? null : text.getBytes(StandardCharsets.UTF_8);
    }

    private record RestoreFile(Path path, VirtualFile parent, byte[] current, byte[] original) {
        private VirtualFile file() {
            return parent.findChild(path.getFileName().toString());
        }

        void verify(byte[] expected) throws IOException {
            if (!parent.isValid() || !path.getParent().equals(path.getParent().toRealPath())) {
                throw new IOException("The parent directory has changed for " + path);
            }
            var file = file();
            if (file != null) {
                var documents = FileDocumentManager.getInstance();
                var document = documents.getCachedDocument(file);
                if (document != null && documents.isDocumentUnsaved(document)) {
                    throw new IOException("Save or discard the editor changes before rolling back " + path);
                }
                if (!file.isWritable()) {
                    throw new IOException("The file is read-only: " + path);
                }
            }
            boolean matches = expected == null ? Files.notExists(path, LinkOption.NOFOLLOW_LINKS) && file == null
                    : file != null && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)
                    && Files.size(path) == expected.length && Arrays.equals(Files.readAllBytes(path), expected);
            if (!matches) {
                throw new IOException("The file has changed since Codex edited it: " + path);
            }
            if ((current == null || original == null) && !parent.isWritable()) {
                throw new IOException("The directory is read-only: " + parent.getPath());
            }
        }

        void write(byte[] contents) throws IOException {
            var name = path.getFileName().toString();
            var file = file();
            if (contents == null) {
                if (file != null) {
                    file.delete(this);
                }
            } else if (file != null) {
                file.setBinaryContent(contents);
            } else {
                var created = parent.createChildData(this, name);
                try {
                    created.setBinaryContent(contents);
                } catch (IOException error) {
                    try {
                        created.delete(this);
                    } catch (IOException cleanup) {
                        error.addSuppressed(cleanup);
                    }
                    throw error;
                }
            }
        }
    }
}
