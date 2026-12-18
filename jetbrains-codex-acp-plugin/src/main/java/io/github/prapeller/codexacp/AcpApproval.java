package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBCheckBox;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBPasswordField;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.util.ui.JBUI;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JComboBox;
import javax.swing.DefaultListCellRenderer;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JScrollPane;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;
import javax.swing.text.View;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Font;
import java.awt.GridLayout;
import java.awt.Rectangle;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.HierarchyEvent;
import java.math.BigDecimal;
import java.net.URI;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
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
    private final JComponent chat;
    private final Supplier<Path> sourceDirectory;
    private final BiConsumer<String, AcpDiff> publishDiff;
    private final JPanel inline = new JPanel(new BorderLayout(0, JBUI.scale(4))) {
        @Override public Dimension getPreferredSize() {
            var size = super.getPreferredSize();
            int height = chat.getHeight();
            if (requestScroll != null && height > 0) {
                int limit = Math.max(getMinimumSize().height, height * 7 / 10);
                size.height = Math.min(size.height, limit);
            }
            return size;
        }
    };
    private final ArrayDeque<Request> waiting = new ArrayDeque<>();
    private final HashMap<String, Path> approvedNewFiles = new HashMap<>();
    private boolean closed;
    private Request active;
    private Runnable previewOnShow;
    private JBScrollPane requestScroll;

    AcpApproval(Project project, JComponent chat, Supplier<Path> sourceDirectory, BiConsumer<String, AcpDiff> publishDiff) {
        this.project = project;
        this.chat = chat;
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
        chat.addComponentListener(new ComponentAdapter() {
            @Override public void componentResized(ComponentEvent event) {
                if (requestScroll != null) {
                    requestScroll.getViewport().getView().invalidate();
                    requestScroll.invalidate();
                    refreshPanel();
                }
            }
        });
    }

    private record Request(String method, JsonObject params, CompletableFuture<JsonObject> response) {}
    private record Choice(String value, String label, boolean approve) {}
    private record FormOption(String value, String label) {
        @Override public String toString() { return label; }
    }
    private record FormInput(JComponent component, Supplier<JsonElement> read) {}

    JComponent component() {
        return inline;
    }

    CompletableFuture<JsonObject> request(String method, JsonObject params) {
        if (!PERMISSION.equals(method) && !"elicitation/create".equals(method)
                && !"_elicitation/create".equals(method)) {
            return null;
        }
        var result = new CompletableFuture<JsonObject>();
        var request = new Request(method, params, result);
        result.whenComplete((response, failure) -> {
            if (result.isCancelled()) {
                SwingUtilities.invokeLater(() -> {
                    if (active == request) {
                        finish(request, cancel(method));
                    } else {
                        waiting.remove(request);
                    }
                });
            }
        });
        SwingUtilities.invokeLater(() -> {
            if (result.isDone()) {
                return;
            }
            if (closed || project.isDisposed()) {
                result.complete(cancel(method));
            } else {
                waiting.add(request);
                showNext();
            }
        });
        return result;
    }

    private void showNext() {
        if (active != null || closed) {
            return;
        }
        while (!waiting.isEmpty() && waiting.peekFirst().response().isDone()) {
            waiting.removeFirst();
        }
        if (waiting.isEmpty()) {
            return;
        }
        var request = waiting.removeFirst();
        active = request;
        try {
            if (PERMISSION.equals(request.method())) {
                showPermission(request);
            } else {
                showElicitation(request);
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
        previewOnShow = null;
        requestScroll = null;
        inline.setVisible(false);
        inline.removeAll();
        refreshPanel();
        request.response().complete(response);
        if (!waiting.isEmpty()) {
            SwingUtilities.invokeLater(this::showNext);
        }
    }

    void cancelRequests() {
        for (var request : waiting) {
            request.response().complete(cancel(request.method()));
        }
        waiting.clear();
        if (active != null) {
            finish(active, cancel(active.method()));
        }
    }

    void close() {
        closed = true;
        approvedNewFiles.clear();
        cancelRequests();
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
            addTitle(fileEdit ? "Full diff unavailable" : title.isBlank() ? fallbackTitle : title);
        }
        var detailsPanel = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        detailsPanel.setOpaque(false);
        if (!command.isBlank()) {
            var code = wrappedText(command);
            AcpTranscript.styleCommandText(code);
            code.setOpaque(true);
            code.getAccessibleContext().setAccessibleName("Command to approve");
            requestScroll = approvalScroll(code);
            detailsPanel.add(requestScroll, BorderLayout.CENTER);
        }
        if (!details.toString().isBlank()) {
            var text = detailsArea(details.toString().strip(), 3);
            text.setFont(JBUI.Fonts.label());
            text.setOpaque(false);
            detailsPanel.add(approvalScroll(text), requestScroll == null ? BorderLayout.CENTER : BorderLayout.SOUTH);
        }
        if (detailsPanel.getComponentCount() != 0) {
            inline.add(detailsPanel, BorderLayout.CENTER);
        }
        var controls = requestButtons();
        for (var choice : choices) {
            boolean approve = choice.approve();
            var button = approve ? primaryButton(choice.label()) : new JButton(choice.label());
            AcpTooltip.set(button, choice.label());
            if (approve && fileEdit) {
                button.setEnabled(false);
                approveButtons.add(button);
            }
            button.addActionListener(event -> {
                if (active != request || request.response().isDone()) {
                    return;
                }
                if (approve && diff != null && !toolCallId.isBlank()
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

    private void addTitle(String title) {
        var label = new JBLabel(title);
        label.putClientProperty("html.disable", true);
        label.setFont(JBUI.Fonts.label().deriveFont(Font.BOLD));
        inline.add(label, BorderLayout.NORTH);
    }

    private JPanel requestButtons() {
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
        return controls;
    }

    private static JButton primaryButton(String label) {
        var button = new JButton(label);
        button.setBackground(APPROVE_BACKGROUND);
        button.setForeground(JBColor.WHITE);
        button.putClientProperty("JButton.backgroundColor", APPROVE_BACKGROUND);
        button.putClientProperty("JButton.borderColor", APPROVE_BACKGROUND);
        button.putClientProperty("JButton.textColor", JBColor.WHITE);
        return button;
    }

    private JBTextArea wrappedText(String text) {
        var area = new JBTextArea(text, 0, 54) {
            @Override public Dimension getPreferredSize() {
                var size = super.getPreferredSize();
                var chatInsets = chat.getInsets();
                var approvalInsets = inline.getInsets();
                var textInsets = getInsets();
                int width = chat.getWidth() - chatInsets.left - chatInsets.right - approvalInsets.left
                        - approvalInsets.right - textInsets.left - textInsets.right;
                if (width > 0) {
                    var view = getUI().getRootView(this);
                    view.setSize(width, Integer.MAX_VALUE);
                    size.height = (int) Math.ceil(view.getPreferredSpan(View.Y_AXIS)) + textInsets.top + textInsets.bottom;
                }
                return size;
            }
        };
        area.setEditable(false);
        area.setLineWrap(true);
        area.setWrapStyleWord(true);
        area.setFont(JBUI.Fonts.label());
        area.setOpaque(false);
        area.setCaretPosition(0);
        return area;
    }

    private static JBScrollPane approvalScroll(JComponent content) {
        var scroll = new JBScrollPane(content, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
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

    private void showElicitation(Request request) {
        var params = request.params();
        var message = string(params, "message");
        switch (string(params, "mode")) {
            case "url" -> {
                var url = URI.create(string(params, "url"));
                if (!"https".equalsIgnoreCase(url.getScheme()) && !"http".equalsIgnoreCase(url.getScheme())) {
                    finish(request, object("action", "decline"));
                    return;
                }
                var description = wrappedText(message.isBlank() ? url.toString() : message + "\n\n" + url);
                showDecision(request, "Codex Sign-in or Authorization", description, "Open Browser", "Decline", () -> {
                    BrowserUtil.browse(url);
                    return object("action", "accept");
                });
            }
            case "form" -> showForm(request, message);
            default -> finish(request, object("action", "decline"));
        }
    }

    private void showForm(Request request, String message) {
        var schema = object(request.params(), "requestedSchema");
        var properties = object(schema, "properties");
        var components = new FormPanel();
        var inputs = new LinkedHashMap<String, FormInput>();
        boolean repeatedQuestion = properties != null && properties.asMap().values().stream()
                .anyMatch(field -> field instanceof JsonObject property && message.strip().equals(string(property, "title").strip()));
        if (!message.isBlank() && !repeatedQuestion) {
            var description = wrappedText(message);
            description.setAlignmentX(JComponent.LEFT_ALIGNMENT);
            components.add(description);
        }
        if (properties != null) {
            for (var entry : properties.entrySet()) {
                if (entry.getValue() instanceof JsonObject field) {
                    var name = entry.getKey();
                    var title = string(field, "title");
                    var question = title.isBlank() ? name : title;
                    var row = new JPanel(new BorderLayout(0, JBUI.scale(3)));
                    row.setOpaque(false);
                    row.setBorder(JBUI.Borders.emptyTop(5));
                    row.setAlignmentX(JComponent.LEFT_ALIGNMENT);
                    var label = wrappedText(question);
                    var description = string(field, "description");
                    if (!description.isBlank()) {
                        AcpTooltip.set(label, description);
                    }
                    var input = formInput(field);
                    input.component().getAccessibleContext().setAccessibleName(question);
                    inputs.put(name, input);
                    row.add(label, BorderLayout.NORTH);
                    row.add(input.component(), BorderLayout.CENTER);
                    components.add(row);
                }
            }
        }
        showDecision(request, "Codex Needs Your Input", components, "Submit", "Skip", () -> {
            var values = new JsonObject();
            inputs.forEach((name, input) -> {
                try {
                    var value = input.read().get();
                    if (value != null) {
                        values.add(name, value);
                    }
                } catch (NumberFormatException error) {
                    input.component().requestFocusInWindow();
                    throw new IllegalArgumentException("Enter a valid number.");
                }
            });
            var result = object("action", "accept");
            result.add("content", values);
            return result;
        });
    }

    private static FormInput formInput(JsonObject field) {
        var type = string(field, "type");
        var defaultValue = field.get("default");
        if ("array".equals(type)) {
            var options = formOptions(object(field, "items"), "anyOf");
            var defaults = array(field, "default");
            var panel = new JPanel();
            panel.setOpaque(false);
            panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
            var choices = new LinkedHashMap<String, JBCheckBox>();
            for (var option : options) {
                var check = new JBCheckBox(option.label(), defaults.contains(new JsonPrimitive(option.value())));
                check.putClientProperty("html.disable", true);
                check.setOpaque(false);
                choices.put(option.value(), check);
                panel.add(check);
            }
            return new FormInput(panel, () -> {
                var selected = new JsonArray();
                choices.forEach((value, check) -> {
                    if (check.isSelected()) {
                        selected.add(value);
                    }
                });
                return selected;
            });
        }
        var options = formOptions(field, "oneOf");
        if (!options.isEmpty()) {
            var choices = new JComboBox<>(options.toArray(FormOption[]::new));
            var renderer = new DefaultListCellRenderer();
            renderer.putClientProperty("html.disable", true);
            choices.setRenderer(renderer);
            choices.setSelectedItem(options.stream()
                    .filter(option -> new JsonPrimitive(option.value()).equals(defaultValue)).findFirst().orElse(null));
            return new FormInput(choices, () -> choices.getSelectedItem() instanceof FormOption option
                    ? new JsonPrimitive(option.value()) : null);
        }
        if ("boolean".equals(type)) {
            var check = new JBCheckBox("", new JsonPrimitive(true).equals(defaultValue));
            check.setOpaque(false);
            return new FormInput(check, () -> new JsonPrimitive(check.isSelected()));
        }
        var codexMetadata = object(object(field, "_meta"), "codex");
        if (codexMetadata != null && new JsonPrimitive(true).equals(codexMetadata.get("isSecret"))) {
            var input = new JBPasswordField();
            input.setColumns(30);
            return new FormInput(input, () -> {
                var password = input.getPassword();
                try {
                    return new JsonPrimitive(new String(password));
                } finally {
                    Arrays.fill(password, '\0');
                }
            });
        }
        var input = new JBTextField(defaultValue instanceof JsonPrimitive value ? value.getAsString() : "", 30);
        return new FormInput(input, () -> {
            var text = input.getText();
            return switch (type) {
                case "integer" -> text.isBlank() ? null : new JsonPrimitive(Long.parseLong(text.strip()));
                case "number" -> text.isBlank() ? null : new JsonPrimitive(new BigDecimal(text.strip()));
                default -> new JsonPrimitive(text);
            };
        });
    }

    private static List<FormOption> formOptions(JsonObject field, String key) {
        var options = new ArrayList<FormOption>();
        for (var entry : array(field, key)) {
            if (entry instanceof JsonObject option && option.get("const") instanceof JsonPrimitive value && value.isString()) {
                var label = string(option, "title");
                options.add(new FormOption(value.getAsString(), label.isBlank() ? value.getAsString() : label));
            }
        }
        if (options.isEmpty()) {
            for (var entry : array(field, "enum")) {
                if (entry instanceof JsonPrimitive value && value.isString()) {
                    options.add(new FormOption(value.getAsString(), value.getAsString()));
                }
            }
        }
        return options;
    }

    private void showDecision(Request request, String title, JComponent content,
                              String submitText, String declineText, Supplier<JsonObject> answer) {
        addTitle(title);
        requestScroll = approvalScroll(content);
        inline.add(requestScroll, BorderLayout.CENTER);

        var status = new JBLabel();
        status.putClientProperty("html.disable", true);
        status.setForeground(JBColor.namedColor("Component.errorFocusColor", new JBColor(0xa32a37, 0xf07681)));
        status.setVisible(false);
        var controls = requestButtons();
        var submit = primaryButton(submitText);
        submit.addActionListener(event -> {
            if (active != request || request.response().isDone()) {
                return;
            }
            try {
                finish(request, answer.get());
            } catch (IllegalArgumentException error) {
                status.setText(error.getMessage());
                status.setVisible(true);
                refreshPanel();
            }
        });
        controls.add(submit);
        var decline = new JButton(declineText);
        decline.addActionListener(event -> finish(request, object("action", "decline")));
        controls.add(decline);
        var cancel = new JButton("Cancel");
        cancel.addActionListener(event -> finish(request, cancel(request.method())));
        controls.add(cancel);
        var footer = new JPanel(new BorderLayout(0, JBUI.scale(3)));
        footer.setOpaque(false);
        footer.add(status, BorderLayout.NORTH);
        footer.add(controls, BorderLayout.CENTER);
        inline.add(footer, BorderLayout.SOUTH);
        inline.setVisible(true);
        refreshPanel();
    }

    private static JBTextArea detailsArea(String details, int maxRows) {
        var text = new JBTextArea(details, Math.min(maxRows, (int) details.lines().count() + 1), 54);
        text.setEditable(false);
        text.setLineWrap(true);
        text.setWrapStyleWord(true);
        return text;
    }

    private static final class FormPanel extends JPanel implements Scrollable {
        FormPanel() {
            setOpaque(false);
            setLayout(new BoxLayout(this, BoxLayout.Y_AXIS));
        }

        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }

        @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
            return JBUI.scale(18);
        }

        @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return Math.max(JBUI.scale(18), visible.height - JBUI.scale(18));
        }
    }
}
