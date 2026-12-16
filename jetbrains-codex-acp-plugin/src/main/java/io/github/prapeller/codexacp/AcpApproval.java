package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;

import javax.swing.Action;
import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.event.ActionEvent;
import java.awt.event.ActionListener;
import java.awt.event.HierarchyEvent;
import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

import static io.github.prapeller.codexacp.AcpSession.array;
import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

final class AcpApproval {
    private static final Logger LOG = Logger.getInstance(AcpApproval.class);
    private static final String PERMISSION = "session/request_permission";
    private static final JBColor APPROVE_BACKGROUND = new JBColor(0x2d6dc5, 0x3e76c4);
    private final Project project;
    private final Supplier<Path> sourceDirectory;
    private final BiConsumer<String, AcpDiff> publishDiff;
    private final JPanel inline = new JPanel(new BorderLayout(0, JBUI.scale(4)));
    private final ArrayDeque<Request> waiting = new ArrayDeque<>();
    private final HashMap<String, Path> approvedNewFiles = new HashMap<>();
    private boolean closed;
    private Request active;
    private DialogWrapper dialog;
    private Runnable previewOnShow;

    AcpApproval(Project project, Supplier<Path> sourceDirectory, BiConsumer<String, AcpDiff> publishDiff) {
        this.project = project;
        this.sourceDirectory = sourceDirectory;
        this.publishDiff = publishDiff;
        inline.setOpaque(false);
        inline.setBorder(BorderFactory.createCompoundBorder(JBUI.Borders.empty(4, 5), AcpTranscript.cardBorder()));
        inline.setVisible(false);
        inline.addHierarchyListener(event -> {
            if ((event.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0) {
                openPendingPreview();
            }
        });
    }

    private record Request(String method, JsonObject params, CompletableFuture<JsonObject> response) {}
    private record Choice(String value, String label, boolean approve) {
        Choice(String value, String label) { this(value, label, false); }
    }

    JComponent component() {
        return inline;
    }

    CompletableFuture<JsonObject> request(String method, JsonObject params) {
        if (!PERMISSION.equals(method) && !"elicitation/create".equals(method)
                && !"_elicitation/create".equals(method)) {
            return null;
        }
        var result = new CompletableFuture<JsonObject>();
        SwingUtilities.invokeLater(() -> {
            if (closed || project.isDisposed()) {
                result.complete(cancel(method));
            } else {
                waiting.add(new Request(method, params, result));
                showNext();
            }
        });
        return result;
    }

    private void showNext() {
        if (active != null || waiting.isEmpty() || closed) {
            return;
        }
        var request = waiting.removeFirst();
        active = request;
        try {
            if (PERMISSION.equals(request.method())) {
                showPermission(request);
            } else {
                finish(request, elicit(request.params()));
            }
        } catch (RuntimeException error) {
            LOG.debug("Could not show a Codex request", error);
            finish(request, cancel(request.method()));
        }
    }

    private void finish(Request request, JsonObject response) {
        if (active != request) {
            return;
        }
        active = null;
        dialog = null;
        previewOnShow = null;
        inline.setVisible(false);
        inline.removeAll();
        refreshPanel();
        request.response().complete(response);
        if (!waiting.isEmpty()) {
            SwingUtilities.invokeLater(this::showNext);
        }
    }

    void cancelPermissions() {
        waiting.removeIf(request -> {
            if (!PERMISSION.equals(request.method())) {
                return false;
            }
            request.response().complete(cancel(request.method()));
            return true;
        });
        if (active != null && PERMISSION.equals(active.method())) {
            finish(active, cancel(active.method()));
        }
    }

    void close() {
        closed = true;
        approvedNewFiles.clear();
        for (var request : waiting) {
            request.response().complete(cancel(request.method()));
        }
        waiting.clear();
        var currentDialog = dialog;
        if (active != null) {
            finish(active, cancel(active.method()));
        }
        if (currentDialog != null && !currentDialog.isDisposed()) {
            currentDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
        }
    }

    private static JsonObject cancel(String method) {
        return PERMISSION.equals(method) ? permissionResult("") : object("action", "cancel");
    }

    private static JsonObject permissionResult(String optionId) {
        var result = new JsonObject();
        result.add("outcome", optionId.isEmpty() ? object("outcome", "cancelled")
                : object("outcome", "selected", "optionId", optionId));
        return result;
    }

    private void showPermission(Request request) {
        var params = request.params();
        var call = object(params, "toolCall");
        var meta = object(object(object(object(params, "_meta"), "jetbrains"), "air"), "permission");
        var title = string(meta, "title");
        var callTitle = string(call, "title");
        var judgment = array(call, "content");
        var hasDiff = judgment.asList().stream().anyMatch(value -> value instanceof JsonObject item
                && "diff".equals(string(item, "type")));
        var fileEdit = hasDiff || "edit".equals(string(call, "kind"))
                || "Edit files".equalsIgnoreCase(callTitle) || "Editing files".equalsIgnoreCase(callTitle);
        var diff = fileEdit ? fullDiff(judgment) : null;
        var toolCallId = string(call, "toolCallId");
        if (diff != null && !toolCallId.isBlank()) {
            publishDiff.accept(toolCallId, diff);
        }

        var choices = new ArrayList<Choice>();
        for (var item : array(params, "options")) {
            if (!(item instanceof JsonObject option)) {
                continue;
            }
            var value = string(option, "optionId");
            var kind = string(option, "kind");
            if (value.isEmpty() || fileEdit && "allow_always".equals(kind)) {
                continue;
            }
            var label = switch (value) {
                case "allow_once" -> "Approve";
                case "cancel" -> "Reject";
                case "decline" -> "Skip";
                case "allow_for_session", "allow_session" -> "Allow for Session";
                default -> string(option, "name");
            };
            choices.add(new Choice(value, label.isBlank() ? value : label, "allow_once".equals(kind)));
        }
        if (choices.isEmpty()) {
            finish(request, permissionResult(""));
            return;
        }

        var raw = object(call, "rawInput");
        var command = string(raw, "command");
        var details = new StringBuilder();
        if (command.isBlank() && !callTitle.isBlank() && !callTitle.equals(title) && !fileEdit) {
            details.append(callTitle).append('\n');
        }
        var description = string(meta, "description");
        if (!description.isBlank()) {
            details.append(description).append('\n');
        }
        var url = string(raw, "url");
        if (!url.isBlank()) {
            details.append(url).append('\n');
        }
        var workingDirectory = string(raw, "cwd");
        if (!workingDirectory.isBlank()) {
            details.append("Working directory ").append(workingDirectory).append('\n');
        }
        for (var item : judgment) {
            if (item instanceof JsonObject entry && "content".equals(string(entry, "type"))) {
                details.append(string(object(entry, "content"), "text")).append('\n');
            }
        }
        var approveButtons = new ArrayList<JButton>();
        if (diff != null) {
            var directory = sourceDirectory.get();
            var retryPreview = new ActionLink("Could not open diff. Click to retry.");
            retryPreview.setVisible(false);
            inline.add(retryPreview, BorderLayout.NORTH);
            previewOnShow = () -> {
                boolean opened = false;
                try {
                    opened = diff.open(project, directory);
                } catch (RuntimeException error) {
                    LOG.debug("Could not open the Codex file preview", error);
                }
                if (active == request) {
                    retryPreview.setVisible(!opened);
                    for (var button : approveButtons) {
                        button.setEnabled(opened);
                    }
                    refreshPanel();
                }
            };
            var openPreview = previewOnShow;
            retryPreview.addActionListener(event -> openPreview.run());
        } else {
            var fallbackTitle = command.isBlank() ? "Codex Permission Request" : "Run command?";
            var label = new JBLabel(fileEdit ? "Full diff unavailable" : title.isBlank() ? fallbackTitle : title);
            label.putClientProperty("html.disable", true);
            label.setFont(JBUI.Fonts.label().deriveFont(Font.BOLD));
            inline.add(label, BorderLayout.NORTH);
        }
        var detailsPanel = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        detailsPanel.setOpaque(false);
        if (!command.isBlank()) {
            var code = detailsArea(command, 4);
            AcpTranscript.styleCommandText(code);
            code.getAccessibleContext().setAccessibleName("Command to approve");
            detailsPanel.add(approvalTextScroll(code), BorderLayout.NORTH);
        }
        if (!details.toString().isBlank()) {
            var text = detailsArea(details.toString().strip(), 3);
            text.setFont(JBUI.Fonts.label());
            text.setOpaque(false);
            detailsPanel.add(approvalTextScroll(text), BorderLayout.CENTER);
        }
        if (detailsPanel.getComponentCount() != 0) {
            inline.add(detailsPanel, BorderLayout.CENTER);
        }
        var grid = new GridLayout(0, 3, JBUI.scale(5), JBUI.scale(4));
        var controls = new JPanel(grid) {
            @Override public Dimension getPreferredSize() {
                var parent = inline.getParent();
                int width = parent == null ? 0 : parent.getWidth();
                if (width > 0) {
                    int columns = Math.clamp((width - JBUI.scale(26)) / JBUI.scale(112), 1, 3);
                    grid.setColumns(Math.min(columns, Math.max(1, getComponentCount())));
                }
                return super.getPreferredSize();
            }
        };
        controls.setOpaque(false);
        for (var choice : choices) {
            var button = new JButton(choice.label());
            button.setToolTipText(choice.label());
            boolean approve = choice.approve();
            if (approve) {
                button.setBackground(APPROVE_BACKGROUND);
                button.setForeground(JBColor.WHITE);
                button.putClientProperty("JButton.backgroundColor", APPROVE_BACKGROUND);
                button.putClientProperty("JButton.borderColor", APPROVE_BACKGROUND);
                button.putClientProperty("JButton.textColor", JBColor.WHITE);
                if (fileEdit) {
                    button.setEnabled(false);
                    approveButtons.add(button);
                }
            }
            button.addActionListener(event -> {
                if (active == request && approve && diff != null && !toolCallId.isBlank()
                        && LocalFileSystem.getInstance().findFileByNioFile(diff.path()) == null) {
                    approvedNewFiles.put(toolCallId, diff.path());
                }
                finish(request, permissionResult(choice.value()));
            });
            controls.add(button);
        }
        var cancel = new JButton("Cancel");
        cancel.addActionListener(event -> finish(request, permissionResult("")));
        controls.add(cancel);
        inline.add(controls, BorderLayout.SOUTH);
        inline.setVisible(true);
        refreshPanel();
        openPendingPreview();
    }

    private static JBScrollPane approvalTextScroll(JBTextArea text) {
        var scroll = new JBScrollPane(text, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(JBUI.Borders.empty());
        scroll.setOpaque(false);
        scroll.getViewport().setOpaque(false);
        return scroll;
    }

    private void refreshPanel() {
        if (inline.getParent() instanceof JComponent parent) {
            parent.revalidate();
            parent.repaint();
        }
    }

    private void openPendingPreview() {
        var open = previewOnShow;
        if (open != null && inline.isShowing()) {
            SwingUtilities.invokeLater(() -> {
                if (previewOnShow == open && inline.isShowing()) {
                    previewOnShow = null;
                    open.run();
                }
            });
        }
    }

    void toolUpdated(JsonObject update, boolean showing) {
        var status = string(update, "status");
        if ("completed".equals(status) || "failed".equals(status)) {
            var path = approvedNewFiles.remove(string(update, "toolCallId"));
            if (path != null && showing && "completed".equals(status)) {
                AcpProjectFiles.reveal(project, sourceDirectory.get(), path);
            }
        }
    }

    private AcpDiff fullDiff(JsonArray content) {
        AcpDiff result = null;
        for (var item : content) {
            if (!(item instanceof JsonObject diff) || !"diff".equals(string(diff, "type"))) {
                continue;
            }
            var path = string(diff, "path");
            try {
                if (result != null || !Path.of(path).isAbsolute()) {
                    return null;
                }
                result = AcpDiff.fromContent(diff, sourceDirectory.get());
                if (result == null || !result.isFull()) {
                    return null;
                }
            } catch (InvalidPathException invalid) {
                return null;
            }
        }
        return result;
    }

    private JsonObject elicit(JsonObject params) {
        var message = string(params, "message");
        return switch (string(params, "mode")) {
            case "url" -> {
                var url = URI.create(string(params, "url"));
                if (!"https".equalsIgnoreCase(url.getScheme()) && !"http".equalsIgnoreCase(url.getScheme())) {
                    yield object("action", "decline");
                }
                var answer = new DecisionDialog("Codex Sign-in or Authorization", message + "\n\n" + url,
                        List.of(new Choice("accept", "Open Browser"), new Choice("decline", "Decline")), null);
                dialog = answer;
                if (answer.showAndGet() && "accept".equals(answer.selected)) {
                    BrowserUtil.browse(url);
                    yield object("action", "accept");
                }
                yield object("action", "decline");
            }
            case "form" -> form(params, message);
            default -> object("action", "decline");
        };
    }

    private JsonObject form(JsonObject params, String message) {
        var schema = object(params, "requestedSchema");
        var properties = object(schema, "properties");
        var values = new JsonObject();
        var components = new JPanel();
        components.setLayout(new BoxLayout(components, BoxLayout.Y_AXIS));
        var readFields = new ArrayList<Runnable>();
        if (properties != null) {
            for (var entry : properties.entrySet()) {
                if (entry.getValue() instanceof JsonObject field) {
                    var name = entry.getKey();
                    var row = new JPanel(new BorderLayout(JBUI.scale(8), JBUI.scale(2)));
                    var title = string(field, "title");
                    var label = new JBLabel(title.isBlank() ? name : title);
                    label.putClientProperty("html.disable", true);
                    row.add(label, BorderLayout.NORTH);
                    var description = string(field, "description");
                    if (!description.isBlank()) {
                        label.setToolTipText(description);
                    }
                    var allowed = array(field, "enum");
                    JComponent control;
                    if (!allowed.isEmpty()) {
                        var choices = new JComboBox<>(allowed.asList().stream().map(value -> value.getAsString()).toArray(String[]::new));
                        readFields.add(() -> values.addProperty(name, (String) choices.getSelectedItem()));
                        control = choices;
                    } else if ("boolean".equals(string(field, "type"))) {
                        var check = new JBCheckBox(title.isBlank() ? name : title);
                        readFields.add(() -> values.addProperty(name, check.isSelected()));
                        control = check;
                    } else {
                        var input = new JBTextField(string(field, "default"), 30);
                        readFields.add(() -> {
                            var text = input.getText();
                            if ("integer".equals(string(field, "type"))) {
                                values.addProperty(name, Long.parseLong(text));
                            } else if ("number".equals(string(field, "type"))) {
                                values.addProperty(name, Double.parseDouble(text));
                            } else {
                                values.addProperty(name, text);
                            }
                        });
                        control = input;
                    }
                    label.setLabelFor(control);
                    row.add(control, BorderLayout.CENTER);
                    components.add(row);
                }
            }
        }
        var answer = new DecisionDialog("Codex Needs Your Input", message,
                List.of(new Choice("accept", "Submit"), new Choice("decline", "Skip")), () -> components);
        dialog = answer;
        if (!answer.showAndGet() || !"accept".equals(answer.selected)) {
            return object("action", "decline");
        }
        readFields.forEach(Runnable::run);
        var result = object("action", "accept");
        result.add("content", values);
        return result;
    }

    private static JBTextArea detailsArea(String details, int maxRows) {
        var text = new JBTextArea(details, Math.min(maxRows, (int) details.lines().count() + 1), 54);
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        return text;
    }

    private final class DecisionDialog extends DialogWrapper {
        private final String details;
        private final List<Choice> choices;
        private final Supplier<JComponent> extra;
        private String selected = "";

        DecisionDialog(String title, String details, List<Choice> choices, Supplier<JComponent> extra) {
            super(project);
            this.details = details;
            this.choices = choices;
            this.extra = extra;
            setTitle(title);
            init();
        }

        @Override
        protected Action[] createActions() {
            var actions = new ArrayList<Action>();
            for (var choice : choices) {
                actions.add(new DialogWrapperAction(choice.label()) {
                    @Override
                    protected void doAction(ActionEvent event) {
                        selected = choice.value();
                        close(OK_EXIT_CODE);
                    }
                });
            }
            actions.add(getCancelAction());
            return actions.toArray(Action[]::new);
        }

        @Override
        protected JComponent createCenterPanel() {
            var panel = new JPanel(new BorderLayout(0, JBUI.scale(8)));
            if (!details.isBlank()) {
                panel.add(new JBScrollPane(detailsArea(details, 7)), BorderLayout.NORTH);
            }
            if (extra != null) {
                panel.add(extra.get(), BorderLayout.CENTER);
            }
            return panel;
        }
    }
}
