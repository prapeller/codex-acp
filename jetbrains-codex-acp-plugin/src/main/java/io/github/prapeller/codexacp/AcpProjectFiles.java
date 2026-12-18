package io.github.prapeller.codexacp;

import com.intellij.icons.AllIcons;
import com.intellij.ide.SelectInContext;
import com.intellij.ide.SelectInTarget;
import com.intellij.ide.dnd.aware.DnDAwareTree;
import com.intellij.ide.projectView.ProjectView;
import com.intellij.ide.projectView.impl.AbstractProjectViewPane;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ReadAction;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.roots.ProjectFileIndex;
import com.intellij.openapi.util.ActionCallback;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.openapi.vfs.VfsUtilCore;
import com.intellij.openapi.vfs.VirtualFile;
import com.intellij.openapi.wm.ToolWindowId;
import com.intellij.openapi.wm.ToolWindowManager;
import com.intellij.ui.components.JBScrollPane;

import javax.swing.Icon;
import javax.swing.JComponent;
import javax.swing.JTree;
import javax.swing.SwingUtilities;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import java.awt.Component;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.List;

final class AcpProjectFiles {
    private static final Key<Object> REVEAL = Key.create("codex.acp.plugin.reveal.file");

    private AcpProjectFiles() {}

    static void reveal(Project project, Path directory, Path path) {
        var request = new Object();
        project.putUserData(REVEAL, request);
        var files = LocalFileSystem.getInstance();
        var file = files.findFileByNioFile(path);
        if (file != null) {
            select(project, directory, file, request);
            return;
        }
        Runnable selectRefreshed = () -> SwingUtilities.invokeLater(() -> {
            if (!isCurrent(project, request)) {
                return;
            }
            var refreshed = files.findFileByNioFile(path);
            for (var parent = path.getParent(); refreshed == null && parent != null; parent = parent.getParent()) {
                refreshed = files.findFileByNioFile(parent);
            }
            if (refreshed != null) {
                select(project, directory, refreshed, request);
            }
        });
        var application = ApplicationManager.getApplication();
        application.invokeLater(() -> {
            if (isCurrent(project, request)) {
                files.refreshNioFiles(List.of(path), true, false, selectRefreshed);
            }
        }, application.getDefaultModalityState());
    }

    private static boolean isCurrent(Project project, Object request) {
        return !project.isDisposed() && project.getUserData(REVEAL) == request;
    }

    private static void select(Project project, Path directory, VirtualFile file, Object request) {
        var window = ToolWindowManager.getInstance(project).getToolWindow(ToolWindowId.PROJECT_VIEW);
        if (window == null || !file.isValid()) {
            return;
        }
        var files = LocalFileSystem.getInstance();
        var sessionRoot = files.findFileByNioFile(directory);
        var basePath = project.getBasePath();
        var projectRoot = basePath == null ? null : files.findFileByPath(basePath);
        boolean inProject = ReadAction.compute(() -> ProjectFileIndex.getInstance(project).isInProject(file))
                || under(projectRoot, file);
        if (!inProject && !under(sessionRoot, file)) {
            return;
        }
        window.show(() -> {
            if (!isCurrent(project, request) || !file.isValid()) {
                return;
            }
            var view = ProjectView.getInstance(project);
            if (inProject) {
                var pane = view.getDefaultViewId();
                Runnable selectFile = () -> {
                    if (isCurrent(project, request)) {
                        view.selectCB(null, file, false).doWhenRejected(() -> {
                            if (isCurrent(project, request)) {
                                selectInSession(project, view, under(sessionRoot, file) ? sessionRoot : projectRoot, file);
                            }
                        });
                    }
                };
                if (pane.equals(view.getCurrentViewId())) {
                    selectFile.run();
                } else {
                    view.changeViewCB(pane, null).doWhenDone(selectFile);
                }
            } else {
                selectInSession(project, view, sessionRoot, file);
            }
        });
    }

    private static boolean under(VirtualFile root, VirtualFile file) {
        return root != null && file != null && VfsUtilCore.isAncestor(root, file, false);
    }

    private static void selectInSession(Project project, ProjectView view, VirtualFile root, VirtualFile file) {
        if (!under(root, file)) {
            return;
        }
        var pane = (SessionFilesPane) view.getProjectViewPaneById(SessionFilesPane.ID);
        if (pane == null) {
            pane = new SessionFilesPane(project, view, root, file);
            view.addProjectPane(pane);
        }
        var target = pane;
        if (SessionFilesPane.ID.equals(view.getCurrentViewId())) {
            target.showPath(root, file);
        } else {
            view.changeViewCB(SessionFilesPane.ID, null).doWhenDone(() -> target.showPath(root, file));
        }
    }

    private static final class SessionFilesPane extends AbstractProjectViewPane {
        private static final String ID = "CodexAcpPlugin.SessionFiles";
        private final ProjectView view;
        private final JBScrollPane component;
        private VirtualFile root;
        private VirtualFile file;

        SessionFilesPane(Project project, ProjectView view, VirtualFile root, VirtualFile file) {
            super(project);
            this.view = view;
            myTree = new DnDAwareTree();
            myTree.setCellRenderer(new DefaultTreeCellRenderer() {
                @Override public Component getTreeCellRendererComponent(JTree tree, Object value, boolean selected,
                        boolean expanded, boolean leaf, int row, boolean focused) {
                    super.getTreeCellRendererComponent(tree, value, selected, expanded, leaf, row, focused);
                    if (value instanceof DefaultMutableTreeNode node && node.getUserObject() instanceof VirtualFile item) {
                        setText(node.isRoot() ? item.getPath() : item.getName());
                        setIcon(item.isDirectory() ? AllIcons.Nodes.Folder : item.getFileType().getIcon());
                    }
                    return this;
                }
            });
            myTree.addMouseListener(new MouseAdapter() {
                @Override public void mouseClicked(MouseEvent event) {
                    if (event.getClickCount() == 2 && SwingUtilities.isLeftMouseButton(event)
                            && myTree.getLastSelectedPathComponent() instanceof DefaultMutableTreeNode node
                            && node.getUserObject() instanceof VirtualFile item && item.isValid() && !item.isDirectory()) {
                        FileEditorManager.getInstance(myProject).openFile(item, true);
                    }
                }
            });
            component = new JBScrollPane(myTree);
            showPath(root, file);
        }

        private void showPath(VirtualFile root, VirtualFile file) {
            this.root = root;
            this.file = file;
            var ancestors = new ArrayDeque<VirtualFile>();
            for (var item = file; !root.equals(item); item = item.getParent()) {
                ancestors.addFirst(item);
            }
            var top = new DefaultMutableTreeNode(root);
            var node = top;
            for (var item : ancestors) {
                var child = new DefaultMutableTreeNode(item, item.isDirectory());
                node.add(child);
                node = child;
            }
            myTree.setModel(new DefaultTreeModel(top));
            var selection = new TreePath(node.getPath());
            myTree.setSelectionPath(selection);
            myTree.scrollPathToVisible(selection);
        }

        @Override public String getTitle() { return "Codex Session Files"; }
        @Override public Icon getIcon() { return AllIcons.Nodes.Folder; }
        @Override public String getId() { return ID; }
        @Override public int getWeight() { return 50; }
        @Override public JComponent createComponent() { return component; }
        @Override public JComponent getComponentToFocus() { return myTree; }

        @Override public ActionCallback updateFromRoot(boolean restoreExpandedPaths) {
            if (file.isValid()) {
                showPath(root, file);
            }
            return ActionCallback.DONE;
        }

        @Override public void select(Object element, VirtualFile file, boolean requestFocus) {
            if (under(root, file)) {
                showPath(root, file);
                if (requestFocus) {
                    myTree.requestFocusInWindow();
                }
            }
        }

        @Override public SelectInTarget createSelectInTarget() {
            return new SelectInTarget() {
                @Override public String toString() { return getTitle(); }
                @Override public String getToolWindowId() { return ToolWindowId.PROJECT_VIEW; }
                @Override public String getMinorViewId() { return ID; }
                @Override public float getWeight() { return SessionFilesPane.this.getWeight(); }

                @Override public boolean canSelect(SelectInContext context) {
                    return under(root, context.getVirtualFile());
                }

                @Override public void selectIn(SelectInContext context, boolean requestFocus) {
                    if (canSelect(context)) {
                        view.changeViewCB(ID, null).doWhenDone(() -> select(null, context.getVirtualFile(), requestFocus));
                    }
                }
            };
        }
    }
}
