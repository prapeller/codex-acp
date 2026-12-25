package io.github.prapeller.codexacp;

import com.intellij.icons.AllIcons;
import com.intellij.ide.HelpTooltip;
import com.intellij.ide.dnd.DnDDragStartBean;
import com.intellij.ide.dnd.DnDEvent;
import com.intellij.ide.dnd.DnDSupport;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionPlaces;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.impl.ActionButton;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptorFactory;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectUtil;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.ui.ComboBox;
import com.intellij.openapi.ui.DialogBuilder;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.JBColor;
import com.intellij.ui.ColorUtil;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;

import javax.swing.Action;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JFileChooser;
import javax.swing.JPanel;
import javax.swing.JPopupMenu;
import javax.swing.KeyStroke;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.filechooser.FileNameExtensionFilter;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.event.FocusAdapter;
import java.awt.event.FocusEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.time.format.FormatStyle;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.BiPredicate;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

final class CodexHistoryDialog extends DialogWrapper {
    private static final Logger LOG = Logger.getInstance(CodexHistoryDialog.class);
    private static final int PAGE_SIZE = 50;
    private static final String GROUP_BY_PROJECT = "codexAcp.history.groupByProject";
    private static final String MOVED_CHAT_PREFIX = "codexAcp.history.movedChat.";
    private static final String DROP_PROJECT = "codexAcp.history.dropProject";
    private static final JBColor ROW_SELECTION = JBColor.namedColor("List.selectionInactiveBackground", new JBColor(0xE2E5E9, 0x40434A));
    private static final DateTimeFormatter DATE = DateTimeFormatter
            .ofLocalizedDateTime(FormatStyle.MEDIUM, FormatStyle.SHORT).withZone(ZoneId.systemDefault());

    private final Project project;
    private final Path projectDir;
    private final BiPredicate<ChatDetails, Boolean> openChat;
    private final BiPredicate<CodexHistory.ProjectGroup, Path> openProjectChat;
    private final Predicate<String> releaseLocalWriter;
    private final Consumer<String> forgetLocalChat;
    private final Supplier<String> activeThreadId;
    private final Consumer<ChatDetails> updateActiveChat;
    private final JBTextField search = new JBTextField();
    private final JBCheckBox archived = new JBCheckBox("Archived");
    private final JBCheckBox group = new JBCheckBox("Group by project");
    private final JBLabel status = new JBLabel();
    private final JPanel rows = new JPanel();
    private final JBScrollPane scroll = new JBScrollPane(rows);
    private final ActionButton refresh = iconButton(AllIcons.Actions.Refresh, "Refresh History", true, this::reload);
    private final JButton newProject = new JButton("New Project…");
    private List<CodexHistory.Session> sessions = List.of();
    private List<CodexHistory.ProjectGroup> projects = List.of();
    private final Map<String, CodexChatFolders.Assignment> chatFolders = new HashMap<>();
    private RowSelection selected;
    private JPanel selectedRow;
    private Disposable dragSources;
    private int visible = PAGE_SIZE;
    private boolean busy;

    CodexHistoryDialog(Project project, BiPredicate<ChatDetails, Boolean> openChat,
                       BiPredicate<CodexHistory.ProjectGroup, Path> openProjectChat,
                       Predicate<String> releaseLocalWriter, Consumer<String> forgetLocalChat,
                       Supplier<String> activeThreadId, Consumer<ChatDetails> updateActiveChat) {
        super(project);
        this.project = project;
        var basePath = project.getBasePath();
        projectDir = basePath == null ? null : Path.of(basePath);
        this.openChat = openChat;
        this.openProjectChat = openProjectChat;
        this.releaseLocalWriter = releaseLocalWriter;
        this.forgetLocalChat = forgetLocalChat;
        this.activeThreadId = activeThreadId;
        this.updateActiveChat = updateActiveChat;
        setTitle("Codex History");
        setModal(false);
        init();
    }

    @Override
    protected Action[] createActions() {
        return new Action[0];
    }

    @Override
    protected JComponent createSouthPanel() {
        return null;
    }

    @Override
    protected JComponent createCenterPanel() {
        rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
        installDropTarget();
        scroll.setPreferredSize(new Dimension(JBUI.scale(900), JBUI.scale(460)));
        search.getEmptyText().setText("Search by title or directory");
        search.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override
            protected void textChanged(DocumentEvent event) {
                resetPage();
            }
        });
        archived.addActionListener(event -> resetPage());
        group.setSelected(PropertiesComponent.getInstance().getBoolean(GROUP_BY_PROJECT));
        group.addActionListener(event -> {
            PropertiesComponent.getInstance().setValue(GROUP_BY_PROJECT, group.isSelected(), false);
            resetPage();
        });
        newProject.addActionListener(event -> createProject());
        var options = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(6), 0));
        options.add(refresh);
        options.add(archived);
        options.add(group);
        options.add(newProject);
        var filters = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        filters.add(search, BorderLayout.CENTER);
        filters.add(options, BorderLayout.EAST);
        status.setVisible(false);
        var panel = new JPanel(new BorderLayout(0, JBUI.scale(8)));
        panel.add(filters, BorderLayout.NORTH);
        panel.add(scroll, BorderLayout.CENTER);
        panel.add(status, BorderLayout.SOUTH);
        return panel;
    }

    void reload() {
        run("Loading Codex history…", true, indicator -> CodexHistory.list(projectDir, indicator), result -> {
            sessions = result.sessions();
            projects = result.projects();
            chatFolders.clear();
            chatFolders.putAll(result.chatFolders());
            resetPage();
        });
    }

    private void createProject() {
        var dialog = new CodexProjectDialog(project);
        if (!dialog.showAndGet()) {
            return;
        }
        var name = dialog.projectName();
        var folders = dialog.sourceFolders();
        run("Creating Codex project…", false, indicator -> CodexHistory.createProject(projectDir, name, folders), created -> {
            var updated = new ArrayList<>(projects);
            updated.add(created);
            projects = List.copyOf(updated);
            group.setSelected(true);
            PropertiesComponent.getInstance().setValue(GROUP_BY_PROJECT, true, false);
            resetPage();
        });
    }

    private void resetPage() {
        visible = PAGE_SIZE;
        render();
        scroll.getVerticalScrollBar().setValue(0);
    }

    private void render() {
        if (isDisposed()) {
            return;
        }
        var tree = new CodexSessionTree(sessions);
        var matching = tree.visible(search.getText(), archived.isSelected(), this::displayDirectory);
        if (dragSources != null) {
            Disposer.dispose(dragSources);
            dragSources = null;
        }
        rows.removeAll();
        selectedRow = null;
        newProject.setEnabled(!busy);
        var page = matching.stream().limit(visible).toList();
        if (group.isSelected()) {
            dragSources = Disposer.newDisposable("Codex History drag sources");
            Disposer.register(getDisposable(), dragSources);
            renderGroups(page);
        } else {
            page.forEach(item -> rows.add(row(item, currentProject(item.session()))));
        }
        if (matching.size() > visible) {
            var more = new JButton("Show more");
            more.addActionListener(event -> {
                visible += PAGE_SIZE;
                render();
            });
            rows.add(more);
        } else if (matching.isEmpty() && !busy) {
            rows.add(new JBLabel(archived.isSelected() ? "No matching archived sessions." : "No matching sessions."));
        }
        rows.revalidate();
        rows.repaint();
    }

    private void renderGroups(List<CodexSessionTree.Row> page) {
        var grouped = CodexSessionTree.groupByProject(page, projects, this::movedProject);
        for (var entry : projects) {
            var items = grouped.get(entry.id());
            if (items == null && !search.getText().isBlank()) {
                continue;
            }
            addGroup(entry.name(), entry, items);
        }
        var unassigned = grouped.get("");
        if (unassigned != null || !projects.isEmpty()) {
            addGroup("Other sessions", null, unassigned);
        }
    }

    private void addGroup(String name, CodexHistory.ProjectGroup group, List<CodexSessionTree.Row> items) {
        var title = new JBLabel();
        title.putClientProperty("html.disable", true);
        title.setText(name);
        title.setFont(title.getFont().deriveFont(java.awt.Font.BOLD));
        var header = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        var projectId = group == null ? "" : group.id();
        header.putClientProperty(DROP_PROJECT, projectId);
        header.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        header.setBorder(JBUI.Borders.empty(9, 6, 4, 6));
        var details = new JPanel();
        details.setOpaque(false);
        details.setLayout(new BoxLayout(details, BoxLayout.Y_AXIS));
        details.add(title);
        header.add(details, BorderLayout.CENTER);
        if (group != null) {
            var selection = new RowSelection(group.id(), true);
            var clicks = makeSelectable(header, selection, name, null, () -> projectMenu(group));
            details.addMouseListener(clicks);
            title.addMouseListener(clicks);
            for (var root : group.roots()) {
                var path = new JBLabel(summary(root.toString(), 100));
                path.setFont(JBUI.Fonts.smallFont());
                AcpTooltip.set(path, root.toString());
                path.addMouseListener(clicks);
                details.add(path);
            }
        }
        header.setMaximumSize(new Dimension(Integer.MAX_VALUE, header.getPreferredSize().height));
        rows.add(header);
        if (items != null) {
            items.forEach(item -> rows.add(row(item, projectId)));
        }
    }

    private void installDropTarget() {
        DnDSupport.createBuilder(rows)
                .disableAsSource()
                .setDisposableParent(getDisposable())
                .setTargetChecker(event -> {
                    var target = dropTarget(event);
                    event.setDropPossible(target != null);
                    if (target == null) {
                        event.hideHighlighter();
                    } else {
                        event.setHighlighting(target, DnDEvent.DropTargetHighlightingType.RECTANGLE);
                    }
                    return false;
                })
                .setDropHandler(event -> {
                    var target = dropTarget(event);
                    if (target != null) {
                        var chat = (DraggedChat) event.getAttachedObject();
                        var destination = (String) target.getClientProperty(DROP_PROJECT);
                        SwingUtilities.invokeLater(() -> moveChat(chat.session(), destination));
                    }
                })
                .install();
    }

    private JComponent dropTarget(DnDEvent event) {
        if (busy || !group.isSelected() || !(event.getAttachedObject() instanceof DraggedChat chat) || chat.dialog() != this) {
            return null;
        }
        var hovered = rows.getComponentAt(event.getPointOn(rows));
        if (hovered instanceof JComponent header && header.getClientProperty(DROP_PROJECT) instanceof String projectId
                && !projectId.equals(chat.projectId())) {
            return header;
        }
        return null;
    }

    private void installDragSource(CodexHistory.Session session, String projectId, JComponent... components) {
        var chat = new DraggedChat(this, session, projectId);
        for (var component : components) {
            DnDSupport.createBuilder(component)
                    .disableAsTarget()
                    .setDisposableParent(dragSources)
                    .setBeanProvider(info -> new DnDDragStartBean(busy ? null : chat))
                    .install();
        }
    }

    private record DraggedChat(CodexHistoryDialog dialog, CodexHistory.Session session, String projectId) {}

    private JPopupMenu projectMenu(CodexHistory.ProjectGroup group) {
        var menu = new JPopupMenu();
        menu.add("New Chat").addActionListener(event -> newProjectChat(group));
        menu.add("Rename").addActionListener(event -> renameProject(group));
        menu.add("Change Source Dir").addActionListener(event -> changeProjectFolder(group));
        menu.add("Delete").addActionListener(event -> deleteProject(group));
        return menu;
    }

    private void renameProject(CodexHistory.ProjectGroup group) {
        var name = requestName("Rename Codex Project", group.name());
        if (name != null) {
            run("Renaming Codex project…", false, indicator -> CodexHistory.renameProject(projectDir, group.id(), name), changed -> {
                replaceProject(changed);
                finish("Project renamed.");
            });
        }
    }

    private void deleteProject(CodexHistory.ProjectGroup group) {
        if (Messages.showYesNoDialog(project, "Delete project “" + summary(group.name(), 110) + "”?",
                "Delete Codex Project", "Delete", "Cancel", Messages.getWarningIcon()) != Messages.YES) {
            return;
        }
        run("Deleting Codex project…", false, indicator -> {
            CodexHistory.deleteProject(projectDir, group.id());
            return group.id();
        }, deleted -> {
            projects = projects.stream().filter(entry -> !entry.id().equals(deleted)).toList();
            finish("Project deleted.");
        });
    }

    private void replaceProject(CodexHistory.ProjectGroup changed) {
        projects = projects.stream().map(entry -> entry.id().equals(changed.id()) ? changed : entry).toList();
    }

    private void newProjectChat(CodexHistory.ProjectGroup group) {
        if (group.roots().isEmpty()) {
            replaceFolder(group, null, true, this::startProjectChat);
            return;
        }
        var folder = chooseSourceRoot(group, "Choose the working folder for the new chat.");
        if (folder != null) {
            run("Checking the project folder…", true, indicator -> CodexChatFolders.available(folder), available -> {
                if (available) {
                    startProjectChat(group, folder);
                } else {
                    replaceFolder(group, folder, true, this::startProjectChat);
                }
            });
        }
    }

    private void startProjectChat(CodexHistory.ProjectGroup group, Path folder) {
        if (openProjectChat.test(group, folder)) {
            close(OK_EXIT_CODE);
        } else {
            finish("Wait for the current Codex operation to finish.");
        }
    }

    private void changeProjectFolder(CodexHistory.ProjectGroup group) {
        var folder = chooseSourceRoot(group, "Choose the source folder to replace.");
        if (folder != null || group.roots().isEmpty()) {
            replaceFolder(group, folder, false, (changed, replacement) -> {});
        }
    }

    private Path chooseSourceRoot(CodexHistory.ProjectGroup group, String message) {
        var roots = group.roots();
        if (roots.size() <= 1) {
            return roots.isEmpty() ? null : roots.getFirst();
        }
        var choices = roots.stream().map(Path::toString).toArray(String[]::new);
        int selected = chooseOption(message, "Codex Project Folder", choices);
        return selected < 0 ? null : roots.get(selected);
    }

    private int chooseOption(String message, String title, String[] choices) {
        var options = new ComboBox<>(choices);
        var label = new JBLabel(message);
        label.setIcon(Messages.getQuestionIcon());
        label.setLabelFor(options);
        var content = new JPanel(new BorderLayout(0, JBUI.scale(8)));
        content.add(label, BorderLayout.NORTH);
        content.add(options, BorderLayout.CENTER);

        var dialog = new DialogBuilder(getContentPane());
        dialog.setTitle(title);
        dialog.setCenterPanel(content);
        dialog.setPreferredFocusComponent(options);
        dialog.addOkAction();
        dialog.addCancelAction();
        return dialog.showAndGet() ? options.getSelectedIndex() : -1;
    }

    private void replaceFolder(CodexHistory.ProjectGroup group, Path original, boolean missing,
                               BiConsumer<CodexHistory.ProjectGroup, Path> afterSave) {
        if (isDisposed()) {
            return;
        }
        var message = original == null ? "Project “" + group.name() + "” has no source folder. Choose a folder to use."
                : "Choose a replacement for the source folder of “" + group.name() + "”.\n\n" + original;
        if (missing && original != null) {
            message = "The source folder for “" + group.name() + "” was not found or is unavailable. "
                    + "Choose its replacement.\n\n" + original;
        }
        if (missing && !confirmFolderChoice("Codex Project Folder", message)) {
            return;
        }
        var replacement = chooseFolder("Codex Project Folder", message);
        if (replacement == null) {
            return;
        }
        run("Saving the project folder…", false,
                indicator -> CodexHistory.replaceProjectFolder(projectDir, group.id(), original, replacement), changed -> {
                    if (!isDisposed()) {
                        replaceProject(changed);
                        finish("Source folder saved.");
                        afterSave.accept(changed, replacement);
                    }
                });
    }

    private Path chooseFolder(String title, String message) {
        var descriptor = FileChooserDescriptorFactory.createSingleFolderDescriptor();
        descriptor.setTitle(title);
        descriptor.setDescription(message);
        var folder = FileChooser.chooseFile(descriptor, project, ProjectUtil.guessProjectDir(project));
        return folder == null || !folder.isInLocalFileSystem() ? null : folder.toNioPath().toAbsolutePath().normalize();
    }

    private boolean confirmFolderChoice(String title, String message) {
        return Messages.showOkCancelDialog(project, message, title, "Choose Folder…", "Cancel", Messages.getWarningIcon()) == Messages.OK;
    }

    private JPanel row(CodexSessionTree.Row item, String displayedProject) {
        var session = item.session();
        var directory = displayDirectory(session);
        var title = new JBLabel();
        title.putClientProperty("html.disable", true);
        title.setText((item.depth() == 0 ? "" : "└  ") + summary(session.title(), 75));
        AcpTooltip.set(title, "Session " + session.title());
        var provider = switch (session.modelProvider()) {
            case "", "openai" -> "Codex";
            case "ollama" -> "Ollama";
            default -> session.modelProvider();
        };
        var metadata = DATE.format(session.updatedAt()) + "  ·  Provider: " + provider + "  ·  " + summary(directory, 75)
                + (session.archived() ? "  ·  Archived" : "");
        if (group.isSelected() && item.depth() != 0) {
            var projectId = currentProject(session);
            if (!projectId.equals(displayedProject)) {
                var name = projects.stream().filter(entry -> entry.id().equals(projectId))
                        .map(CodexHistory.ProjectGroup::name).findFirst().orElse("Other sessions");
                metadata += "  ·  " + name;
            }
        }
        var info = new JBLabel();
        info.putClientProperty("html.disable", true);
        info.setText(metadata);
        AcpTooltip.set(info, "Directory " + directory);
        if (item.depth() != 0) {
            title.setFont(JBUI.Fonts.smallFont());
            info.setFont(JBUI.Fonts.smallFont());
        }
        title.setEnabled(item.matchesFilter());
        info.setEnabled(item.matchesFilter());
        var details = new JPanel(new BorderLayout());
        details.setOpaque(false);
        details.add(title, BorderLayout.CENTER);
        details.add(info, BorderLayout.SOUTH);

        var row = new JPanel(new BorderLayout(JBUI.scale(8), 0));
        row.setAlignmentX(JComponent.LEFT_ALIGNMENT);
        int depth = Math.min(item.depth(), 10) + (group.isSelected() ? 1 : 0);
        row.setBorder(JBUI.Borders.empty(5, 6 + 17 * depth, 5, 6));
        row.add(details, BorderLayout.CENTER);
        var actions = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(3), 0));
        actions.setOpaque(false);
        boolean enabled = item.matchesFilter() && !busy;
        actions.add(iconButton(AllIcons.Actions.Download, "Export Session", enabled, () -> showExportMenu(actions, session)));
        actions.add(iconButton(session.archived() ? AllIcons.Actions.Rollback : AllIcons.FileTypes.Archive,
                session.archived() ? "Restore" : "Archive", enabled, () -> archive(session)));
        actions.add(iconButton(AllIcons.Actions.GC, "Delete", enabled, () -> delete(session)));
        row.add(actions, BorderLayout.EAST);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
        var selection = new RowSelection(session.id(), false);
        Runnable activate = item.matchesFilter() ? () -> open(session) : null;
        var clicks = makeSelectable(row, selection, session.title(), activate,
                () -> chatMenu(session, displayedProject, item.matchesFilter()));
        details.addMouseListener(clicks);
        title.addMouseListener(clicks);
        info.addMouseListener(clicks);
        var hover = new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent event) { clicks.mouseEntered(event); }
            @Override public void mouseExited(MouseEvent event) { clicks.mouseExited(event); }
        };
        actions.addMouseListener(hover);
        for (var button : actions.getComponents()) button.addMouseListener(hover);
        if (dragSources != null && item.matchesFilter()) {
            installDragSource(session, displayedProject, row, details, title, info);
        }
        return row;
    }

    private JPopupMenu chatMenu(CodexHistory.Session session, String displayedProject, boolean enabled) {
        var menu = new JPopupMenu();
        menu.add("Rename").addActionListener(event -> renameChat(session));
        menu.add("Change Source Dir").addActionListener(event -> changeChatFolder(session));
        var moveTo = menu.add("Move to Project");
        moveTo.setEnabled(projects.stream().anyMatch(entry -> !entry.id().equals(displayedProject)));
        moveTo.addActionListener(event -> chooseProject(session, displayedProject));
        var moveOut = menu.add("Move out of Project");
        moveOut.setEnabled(!displayedProject.isEmpty());
        moveOut.addActionListener(event -> moveChat(session, ""));
        menu.add(session.archived() ? "Restore" : "Archive").addActionListener(event -> archive(session));
        menu.add("Delete").addActionListener(event -> delete(session));
        if (!enabled) {
            for (var item : menu.getComponents()) {
                item.setEnabled(false);
            }
        }
        return menu;
    }

    private void chooseProject(CodexHistory.Session session, String displayedProject) {
        var destinations = projects.stream().filter(entry -> !entry.id().equals(displayedProject)).toList();
        if (destinations.isEmpty()) {
            return;
        }
        var choices = destinations.stream().map(entry -> entry.roots().isEmpty() ? entry.name()
                : entry.name() + " — " + entry.roots().getFirst()).toArray(String[]::new);
        int selected = chooseOption("Choose the destination project.", "Move to Project", choices);
        if (selected >= 0) {
            moveChat(session, destinations.get(selected).id());
        }
    }

    private void moveChat(CodexHistory.Session session, String destination) {
        if (isDisposed() || busy) {
            return;
        }
        run("Moving Codex chat…", false, indicator -> CodexHistory.moveChat(projectDir, session, destination), changed -> {
            PropertiesComponent.getInstance().setValue(MOVED_CHAT_PREFIX + changed.id(), true, false);
            sessions = sessions.stream().map(entry -> entry.id().equals(changed.id()) ? changed : entry).toList();
            finish(destination.isEmpty() ? "Chat moved to Other sessions." : "Chat moved to the selected project.");
        });
    }

    private void renameChat(CodexHistory.Session session) {
        var name = requestName("Rename Codex Chat", session.title());
        if (name != null) {
            run("Renaming Codex chat…", false, indicator -> CodexHistory.renameChat(projectDir, session, name), changed -> {
                sessions = sessions.stream().map(entry -> entry.id().equals(changed.id()) ? changed : entry).toList();
                finish("Chat renamed.");
            });
        }
    }

    private String requestName(String title, String currentName) {
        var name = Messages.showInputDialog(project, "Enter a new name.", title, Messages.getQuestionIcon(), currentName, null);
        if (name == null) {
            return null;
        }
        name = name.strip();
        return name.isEmpty() || name.equals(currentName) ? null : name;
    }

    private static ActionButton iconButton(Icon icon, String label, boolean enabled, Runnable perform) {
        var action = DumbAwareAction.create(label, icon, event -> perform.run());
        var presentation = action.getTemplatePresentation().clone();
        presentation.setEnabled(enabled);
        presentation.putClientProperty(ActionButton.CUSTOM_HELP_TOOLTIP,
                new HelpTooltip().setTitle(label).setNeverHideOnTimeout(true));
        var button = new ActionButton(action, presentation, ActionPlaces.TOOLWINDOW_TITLE, ActionToolbar.DEFAULT_MINIMUM_BUTTON_SIZE);
        button.setFocusable(true);
        return button;
    }

    private MouseAdapter makeSelectable(JPanel row, RowSelection selection, String name, Runnable activate,
                                        Supplier<JPopupMenu> contextMenu) {
        var clicks = rowClicks(row, selection, activate, contextMenu);
        row.setFocusable(true);
        row.getAccessibleContext().setAccessibleName(name);
        row.addMouseListener(clicks);
        row.addFocusListener(new FocusAdapter() {
            @Override
            public void focusGained(FocusEvent event) {
                selectRow(row, selection);
            }
        });
        if (activate != null) {
            row.registerKeyboardAction(event -> {
                if (!busy) {
                    activate.run();
                }
            }, KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), JComponent.WHEN_FOCUSED);
        }
        row.setOpaque(false);
        if (selection.equals(selected)) {
            selectRow(row, selection);
        }
        return clicks;
    }

    private MouseAdapter rowClicks(JPanel row, RowSelection selection, Runnable activate, Supplier<JPopupMenu> contextMenu) {
        return new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent event) {
                if (row == selectedRow) return;
                row.setBackground(ColorUtil.mix(rows.getBackground(), ROW_SELECTION, 0.5));
                row.setOpaque(true);
                row.repaint();
            }

            @Override
            public void mouseExited(MouseEvent event) {
                if (row == selectedRow) return;
                var point = SwingUtilities.convertPoint(event.getComponent(), event.getPoint(), row);
                if (row.contains(point) && row.getVisibleRect().contains(point)) return;
                row.setOpaque(false);
                row.repaint();
            }

            @Override
            public void mousePressed(MouseEvent event) {
                showContextMenu(event);
            }

            @Override
            public void mouseReleased(MouseEvent event) {
                showContextMenu(event);
            }

            private void showContextMenu(MouseEvent event) {
                if (event.isPopupTrigger() && !busy) {
                    selectRow(row, selection);
                    row.requestFocusInWindow();
                    contextMenu.get().show(event.getComponent(), event.getX(), event.getY());
                    event.consume();
                }
            }

            @Override
            public void mouseClicked(MouseEvent event) {
                if (SwingUtilities.isLeftMouseButton(event)) {
                    selectRow(row, selection);
                    row.requestFocusInWindow();
                    if (event.getClickCount() == 2 && !busy && activate != null) {
                        activate.run();
                    }
                }
            }
        };
    }

    private void selectRow(JPanel row, RowSelection selection) {
        if (selectedRow == row) {
            return;
        }
        if (selectedRow != null) {
            selectedRow.setOpaque(false);
            rows.repaint(selectedRow.getBounds());
        }
        selected = selection;
        selectedRow = row;
        row.setBackground(ROW_SELECTION);
        row.setOpaque(true);
        row.repaint();
    }

    private record RowSelection(String id, boolean project) {}

    private String movedProject(CodexHistory.Session session) {
        if (!PropertiesComponent.getInstance().getBoolean(MOVED_CHAT_PREFIX + session.id())) {
            return null;
        }
        return projects.stream().anyMatch(entry -> entry.id().equals(session.projectId())) ? session.projectId() : "";
    }

    private String currentProject(CodexHistory.Session session) {
        var moved = movedProject(session);
        return moved == null ? CodexSessionTree.projectFor(session, projects) : moved;
    }

    private String displayProject(CodexHistory.Session session) {
        if (session.parentId().isEmpty()) {
            return currentProject(session);
        }
        var tree = new CodexSessionTree(sessions);
        var grouped = CodexSessionTree.groupByProject(tree.visible("", session.archived()), projects, this::movedProject);
        return grouped.entrySet().stream()
                .filter(entry -> entry.getValue().stream().anyMatch(row -> session.id().equals(row.session().id())))
                .map(Map.Entry::getKey).findFirst().orElseGet(() -> currentProject(session));
    }

    private ChatDetails chatDetails(CodexHistory.Session session, Path directory) {
        var projectId = displayProject(session);
        var name = projects.stream().filter(entry -> entry.id().equals(projectId))
                .map(CodexHistory.ProjectGroup::name).findFirst().orElse("");
        return new ChatDetails(session, name, directory);
    }

    private void refreshActiveChat() {
        var id = activeThreadId.get();
        if (id == null) {
            return;
        }
        sessions.stream().filter(session -> id.equals(session.id())).findFirst().ifPresent(session -> {
            var assignment = chatFolders.get(id);
            var directory = assignment == null ? CodexChatFolders.absolutePath(session.cwd()) : assignment.folder();
            updateActiveChat.accept(chatDetails(session, directory));
        });
    }

    private CodexHistory.ProjectGroup sourceProject(CodexHistory.Session session) {
        var projectId = currentProject(session);
        return projects.stream().filter(entry -> entry.id().equals(projectId)).findFirst().orElse(null);
    }

    private String displayDirectory(CodexHistory.Session session) {
        var folder = resolveFolder(session, sourceProject(session), chatFolders.get(session.id())).folder();
        return folder == null ? session.cwd() : folder.toString();
    }

    private static CodexChatFolders.Assignment resolveFolder(CodexHistory.Session session, CodexHistory.ProjectGroup project,
                                                               CodexChatFolders.Assignment saved) {
        if (saved != null && saved.explicit()) {
            return saved;
        }
        var folder = saved == null ? CodexChatFolders.absolutePath(session.cwd()) : saved.folder();
        return new CodexChatFolders.Assignment(project == null ? folder : project.relocate(folder), false);
    }

    private void changeChatFolder(CodexHistory.Session session) {
        var directory = displayDirectory(session);
        var selected = chooseFolder("Codex Chat Working Folder", "Choose a working folder for “" + summary(session.title(), 100)
                + "”.\n\n" + directory);
        if (selected != null) {
            saveChatFolder(session, new CodexChatFolders.Assignment(selected, true), () -> finish("Chat working folder saved."));
        }
    }

    private void open(CodexHistory.Session session) {
        var source = sourceProject(session);
        run("Checking the chat's account and working folder…", true,
                indicator -> new CheckedChat(CodexAccountScope.belongsToAnotherAccount(session.rolloutPath()), workingFolder(session, source)), checked -> {
                    if (isDisposed() || (checked.fork() && !confirmAccountFork(project))) {
                        return;
                    }
                    openCheckedChat(session, checked.fork(), source, checked.folder());
                });
    }

    private static WorkingFolder workingFolder(CodexHistory.Session session, CodexHistory.ProjectGroup project) throws IOException {
        var assignment = resolveFolder(session, project, CodexChatFolders.assignment(session.id(), session.cwd()));
        var folder = assignment.folder();
        var root = project == null || assignment.explicit() ? null : project.rootFor(folder);
        return new WorkingFolder(assignment, root != null && project.roots().contains(root) && !CodexChatFolders.available(root) ? root : null,
                CodexChatFolders.available(folder));
    }

    private void openCheckedChat(CodexHistory.Session session, boolean fork, CodexHistory.ProjectGroup source, WorkingFolder folder) {
        if (isDisposed()) {
            return;
        }
        if (folder.available()) {
            openInFolder(session, fork, folder.assignment());
        } else if (!folder.assignment().explicit() && source != null && (source.roots().isEmpty() || folder.missingRoot() != null)) {
            replaceFolder(source, folder.missingRoot(), true, (changed, replacement) -> {
                if (folder.missingRoot() == null) {
                    openInFolder(session, fork, new CodexChatFolders.Assignment(replacement, false));
                } else {
                    run("Checking the chat's working folder…", true, indicator -> workingFolder(session, changed),
                            checked -> openCheckedChat(session, fork, changed, checked));
                }
            });
        } else {
            var original = folder.assignment().folder() == null ? session.cwd() : folder.assignment().folder().toString();
            var name = source == null ? "this chat" : "this chat in “" + source.name() + "”";
            var message = "The working folder for " + name + " is unavailable. Choose a folder for this chat.\n\n" + original;
            var title = "Codex Chat Working Folder";
            if (!confirmFolderChoice(title, message)) {
                return;
            }
            var selected = chooseFolder(title, message);
            if (selected != null) {
                openInFolder(session, fork, new CodexChatFolders.Assignment(selected, true));
            }
        }
    }

    private void openInFolder(CodexHistory.Session session, boolean fork, CodexChatFolders.Assignment folder) {
        saveChatFolder(session, folder, () -> {
            if (openChat.test(chatDetails(session, folder.folder()), fork)) {
                close(OK_EXIT_CODE);
            } else {
                finish("Wait for the current Codex operation to finish.");
            }
        });
    }

    private void saveChatFolder(CodexHistory.Session session, CodexChatFolders.Assignment folder, Runnable afterSave) {
        run("Preparing the chat's working folder…", false, indicator -> {
            CodexChatFolders.remember(session.id(), session.cwd(), folder);
            return folder;
        }, saved -> {
            if (!isDisposed()) {
                chatFolders.put(session.id(), saved);
                afterSave.run();
            }
        });
    }

    record ChatDetails(CodexHistory.Session session, String projectName, Path directory) {}

    private record WorkingFolder(CodexChatFolders.Assignment assignment, Path missingRoot, boolean available) {}

    private record CheckedChat(boolean fork, WorkingFolder folder) {}

    static boolean confirmAccountFork(Project project) {
        return Messages.showYesNoDialog(project,
                "This chat was created under a different Codex account or workspace.\n\n"
                        + "To continue here, Codex will try to create a branch under the current account. "
                        + "The branch will share its earlier history with the original chat.",
                "Different Codex Account", "Fork Chat", "Cancel", Messages.getQuestionIcon()) == Messages.YES;
    }

    private void showExportMenu(JComponent anchor, CodexHistory.Session session) {
        var menu = new JPopupMenu();
        menu.add("TXT — Transcript").addActionListener(event -> export(session, CodexSessionExport.Format.TXT));
        menu.add("ZIP — Full Session").addActionListener(event -> export(session, CodexSessionExport.Format.ZIP));
        menu.show(anchor, 0, anchor.getHeight());
    }

    private void export(CodexHistory.Session session, CodexSessionExport.Format format) {
        if (busy || isDisposed()) return;
        var chooser = new JFileChooser();
        chooser.setDialogTitle("Export Codex Session as " + format);
        var extension = format.extension();
        chooser.setFileFilter(new FileNameExtensionFilter(format + " files", extension.substring(1)));
        chooser.setSelectedFile(Path.of("Codex - " + CodexSessionExport.safeName(session.title()) + extension).toFile());
        if (chooser.showSaveDialog(getContentPane()) != JFileChooser.APPROVE_OPTION) return;

        var selectedFile = chooser.getSelectedFile().toPath().toAbsolutePath().normalize();
        var fileName = selectedFile.getFileName();
        if (fileName == null) return;
        var destination = fileName.toString().toLowerCase(Locale.ROOT).endsWith(extension) ? selectedFile
                : selectedFile.resolveSibling(fileName + extension);
        boolean replace = Files.exists(destination);
        if (replace && Messages.showYesNoDialog(project, "Replace “" + destination.getFileName() + "”?",
                "Export Codex Session", Messages.getWarningIcon()) != Messages.YES) return;

        run("Exporting Codex session…", true, indicator -> {
            CodexSessionExport.save(projectDir, session, destination, format, replace, indicator);
            return destination.getFileName();
        }, saved -> finish("Exported " + saved));
    }

    private void archive(CodexHistory.Session session) {
        run(session.archived() ? "Restoring session…" : "Archiving session…", false, indicator -> {
            CodexHistory.setArchived(projectDir, session);
            return session.withArchived(!session.archived());
        }, changed -> {
            sessions = sessions.stream().map(entry -> entry.id().equals(changed.id()) ? changed : entry).toList();
            render();
        });
    }

    private void delete(CodexHistory.Session session) {
        run("Finding sessions in this branch…", true, indicator -> CodexHistory.deletePlan(projectDir, session.id(), indicator), plan -> {
            if (isDisposed() || !confirmDelete(plan)) {
                return;
            }
            run("Deleting Codex sessions…", false,
                    indicator -> CodexHistory.deleteBranch(projectDir, plan, releaseLocalWriter, indicator), result -> {
                        result.deletedIds().forEach(forgetLocalChat);
                        result.deletedIds().forEach(chatFolders::remove);
                        var properties = PropertiesComponent.getInstance();
                        result.deletedIds().forEach(id -> properties.unsetValue(MOVED_CHAT_PREFIX + id));
                        sessions = sessions.stream().filter(entry -> !result.deletedIds().contains(entry.id())).toList();
                        var count = result.deletedIds().size();
                        finish(result.error() == null ? "Deleted " + count + (count == 1 ? " session." : " sessions.")
                                : "Deleted " + count + " of " + plan.size() + ". " + result.error());
                    });
        });
    }

    private boolean confirmDelete(List<CodexHistory.Session> plan) {
        var title = summary(plan.getFirst().title(), 110);
        if (plan.size() == 1) {
            return Messages.showYesNoDialog(project, "Permanently delete this session from Codex?\n\n" + title
                            + "\n\nAny active turn for this session in Codex ACP will stop.",
                    "Delete Codex Session", "Delete Permanently", "Cancel", Messages.getWarningIcon()) == Messages.YES;
        }
        var dialog = new DialogWrapper(project) {
            {
                setTitle("Delete Codex Branch");
                setOKButtonText("Delete Permanently");
                init();
            }

            @Override
            protected JComponent createCenterPanel() {
                var sessionsText = plan.stream().map(entry -> summary(entry.title(), 120)
                        + "  ·  " + DATE.format(entry.updatedAt()) + "  ·  " + entry.id()
                        + (entry.archived() ? "  ·  Archived" : "")).toList();
                var list = new JBTextArea(String.join("\n", sessionsText));
                list.setEditable(false);
                list.setLineWrap(true);
                list.setWrapStyleWord(true);
                list.setCaretPosition(0);
                var scroll = new JBScrollPane(list);
                scroll.setPreferredSize(new Dimension(JBUI.scale(540), JBUI.scale(175)));
                var panel = new JPanel(new BorderLayout(0, JBUI.scale(8)));
                var descendants = plan.size() - 1;
                panel.add(new JBLabel("Permanently delete the selected session and " + descendants
                        + (descendants == 1 ? " descendant?" : " descendants?")), BorderLayout.NORTH);
                panel.add(scroll, BorderLayout.CENTER);
                panel.add(new JBLabel("Active turns for these sessions in Codex ACP will stop."), BorderLayout.SOUTH);
                return panel;
            }
        };
        return dialog.showAndGet();
    }

    private <T> void run(String message, boolean cancellable, Operation<T> operation, Consumer<T> success) {
        busy = true;
        refresh.getPresentation().setEnabled(false);
        showStatus(message);
        render();
        new Task.Backgroundable(project, "Codex History", cancellable) {
            private T result;

            @Override
            public void run(ProgressIndicator indicator) {
                try {
                    result = operation.run(indicator);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }

            @Override
            public void onSuccess() {
                finish("");
                success.accept(result);
                if (!isDisposed()) {
                    refreshActiveChat();
                }
            }

            @Override
            public void onCancel() {
                finish("Canceled.");
            }

            @Override
            public void onThrowable(Throwable error) {
                LOG.warn("Could not complete the Codex history operation", error);
                var cause = error instanceof UncheckedIOException ? error.getCause() : error;
                var detail = cause.getMessage();
                finish(detail == null ? "The operation failed." : "Codex history error · " + detail);
            }
        }.queue();
    }

    private void finish(String message) {
        if (!isDisposed()) {
            busy = false;
            refresh.getPresentation().setEnabled(true);
            showStatus(message);
            render();
        }
    }

    private void showStatus(String message) {
        status.setText(message);
        AcpTooltip.set(status, message);
        status.setVisible(!message.isBlank());
    }

    private static String summary(String text, int limit) {
        var line = text.replaceAll("\\s+", " ").strip();
        return line.length() <= limit ? line : line.substring(0, limit - 1) + "…";
    }

    @FunctionalInterface
    private interface Operation<T> {
        T run(ProgressIndicator indicator) throws IOException;
    }
}
