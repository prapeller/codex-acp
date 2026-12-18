package io.github.prapeller.codexacp;

import static io.github.prapeller.codexacp.AcpSettingsLanguage.message;
import static io.github.prapeller.codexacp.AcpSettingsLanguage.tr;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.intellij.diff.DiffContentFactory;
import com.intellij.diff.editor.SimpleDiffVirtualFile;
import com.intellij.diff.requests.SimpleDiffRequest;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.util.Key;
import com.intellij.testFramework.LightVirtualFile;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.ui.components.panels.VerticalLayout;
import com.intellij.util.ui.JBUI;

import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JOptionPane;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.event.DocumentEvent;
import javax.swing.event.DocumentListener;
import javax.swing.text.JTextComponent;
import java.awt.BorderLayout;
import java.awt.CardLayout;
import java.awt.Component;
import java.awt.FlowLayout;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.github.prapeller.codexacp.AcpSession.array;
import static io.github.prapeller.codexacp.AcpSession.object;

final class AcpContextSettings {
    private static final String PREFIX = "codexAcp.context.";
    private static final String ENV = "CODEX_ACP_JETBRAINS_CONTEXT";
    private static final String PENDING_UPDATE = PREFIX + "pendingInstructions.";
    private static final Key<Map<String, JsonObject>> ONE_TURN = Key.create("codex.acp.context.oneTurn");
    private static final Pattern MCP_NAME = Pattern.compile("[a-zA-Z0-9_.-]+(?:/[a-zA-Z0-9_.-]+)?");
    private static final Pattern REQUEST = Pattern.compile(
            "(?im)^\\h*(?:\\*\\*)?Request access:\\h*(Workspace tools|Shell commands|File edits with apply_patch|Read workspace images|Web search|Plugins|MCP)(?:\\*\\*)?\\h*\\.?\\h*$");
    private static final String AUTOMATIC = "Automatic";
    private static final String MAXIMUM = "Reported model maximum";
    private static final String CUSTOM = "Custom";
    private static final String OPENAI_CONTEXT_HELP =
            "Codex builds the OpenAI request. See Requests for the context it actually sent.";

    private enum Section {
        TOOLS("Tools and integrations"), INSTRUCTIONS("Instructions"), CONVERSATION("Conversation data");

        final String label;

        Section(String label) { this.label = label; }
    }

    private record Option(String key, String label, Section section, boolean ollamaOnly, boolean enabledByDefault,
                          String help) {}

    private static final List<Option> OPTIONS = List.of(
            new Option("base", "Bundled Codex instructions", Section.INSTRUCTIONS, true, true,
                    "Codex supplies a long general prompt explaining how to approach coding tasks, inspect a project and " +
                    "report results. Turn this on for coding guidance. Turning it off removes the bundled prompt while " +
                    "keeping your own instructions."),
            new Option("style", "Writing style from bundled instructions", Section.INSTRUCTIONS, true, false,
                    "With bundled instructions enabled, keep the sections on tone, progress updates and final answers. Turn " +
                    "this off if you prefer to describe your own response style in Your instructions."),
            new Option("other", "Unclassified system and developer messages", Section.INSTRUCTIONS, true, false,
                    "Codex can add hidden messages with the role developer or system. This switch sends text left over " +
                    "after the plugin recognizes project rules, permissions, skills and other named sections. It can " +
                    "include extra guidance from the client or new message formats the plugin has yet to recognize. Leave " +
                    "it off unless you need that guidance. Look for other under inputPartBytes in the preview and inspect " +
                    "the developer messages below it."),
            new Option("project", "Project rules (AGENTS.md)", Section.INSTRUCTIONS, false, true,
                    "Codex collects rules from AGENTS.md files, for example which commands require approval or how to " +
                    "format code. The model sees their contents and can follow them. Enabling workspace tools also requests " +
                    "these rules, even with this box cleared."),
            new Option("environment", "Environment and permissions", Section.INSTRUCTIONS, true, false,
                    "Shares the working folder, operating environment, sandbox rules and instructions for requesting " +
                    "approval. These can reveal local paths. Workspace tools include this information automatically. Actual " +
                    "permissions remain controlled by the chat mode."),
            new Option("skills", "Skill catalog", Section.INSTRUCTIONS, true, false,
                    "Shares the names and locations of available workflows, such as document editing, so the model can " +
                    "decide when to read their instructions. A long catalog adds text even on a greeting. Leave this off " +
                    "for ordinary conversation."),
            new Option("collaboration", "Collaboration and subagents", Section.INSTRUCTIONS, true, false,
                    "Includes directions about planning together and assigning work to other agents. Enable this when using " +
                    "collaboration features. The ability to start agents also depends on the tools available in this chat."),
            new Option("history", "Earlier conversation messages", Section.CONVERSATION, true, true,
                    "Resends earlier user messages and assistant replies so references like ‘fix the second one’ make " +
                    "sense. Clear this to focus on the latest question. Previous tool output and compressed history have " +
                    "their own switches below."),
            new Option("summaries", "Compacted conversation summaries", Section.CONVERSATION, true, false,
                    "After Codex shortens a long chat, a summary may be the only remaining record of early decisions. " +
                    "Include it to retain that context. It may mention files and tool results. Requires earlier " +
                    "conversation messages."),
            new Option("toolResults", "Earlier tool calls and results", Section.CONVERSATION, true, false,
                    "Resends previous commands, their arguments and output, which may contain source code or long logs. " +
                    "Enable this when the next question depends on earlier results. Tools can still return their results " +
                    "during the current turn."),
            new Option("attachments", "Attachments", Section.CONVERSATION, true, true,
                    "Allows you to send files and screenshots with a message. When disabled, the plugin asks you to remove " +
                    "attachments before sending. Reading images directly from disk is a separate tool."),
            new Option("commands", "Shell commands", Section.TOOLS, false, true,
                    "Offers command execution tools so the model can search files, read code and run programs. Their " +
                    "descriptions take space before the first command runs. The chat permission mode controls which " +
                    "commands require approval."),
            new Option("patch", "File edits with apply_patch", Section.TOOLS, false, true,
                    "Offers the apply_patch tool so the assistant can propose changes as a diff in the IDE. Enable this for " +
                    "editing tasks. Shell commands may also modify files when permitted by the chat mode."),
            new Option("images", "Read workspace images", Section.TOOLS, false, false,
                    "Offers view_image so the assistant can inspect an image by path inside the workspace. Use this for " +
                    "screenshots or design files already on disk. Sending a screenshot yourself uses Attachments."),
            new Option("plugins", "Plugins and Apps", Section.TOOLS, false, true,
                    "Allows connected apps, plugins and their tool descriptions."),
            new Option("webSearch", "Web search", Section.TOOLS, false, true,
                    "Allows the built-in web search tool when available."),
            new Option("offer", "Let the assistant request a capability", Section.TOOLS, false, true,
                    "Adds a short request to the model on every regular turn. If it needs a disabled capability it can ask " +
                    "for access. Use the review button in the chat to grant access for one turn or decline. Clear this box " +
                    "to omit that request."));

    private static final Map<String, String> MODES = new LinkedHashMap<>();
    static {
        MODES.put("read-only", "Read-only");
        MODES.put("workspace-write", "Workspace access");
        MODES.put("agent", "Auto review");
        MODES.put("agent-full-access", "Full access");
    }

    private static final List<Option> RULES = List.of(
            new Option("patchOnlyEdits", "Edit code with apply_patch", Section.INSTRUCTIONS, false, true,
                    "Use apply_patch to edit text files. Make one apply_patch call per file."),
            new Option("approveShell", "Confirm shell commands", Section.INSTRUCTIONS, false, false,
                    "Ask the user for confirmation before running any shell command."),
            new Option("approveWebSearch", "Confirm web searches", Section.INSTRUCTIONS, false, false,
                    "Show the planned search query in chat and wait for approval before searching."));

    enum Capability {
        WORKSPACE("Workspace tools", ""), SHELL("Shell commands", "commands"),
        PATCH("File edits with apply_patch", "patch"), IMAGES("Read workspace images", "images"),
        WEB_SEARCH("Web search", "webSearch"), PLUGINS("Plugins", "plugins"), MCP("MCP", "mcp");

        final String label;
        final String key;

        Capability(String label, String key) {
            this.label = label;
            this.key = key;
        }
    }

    record Profile(JsonObject values, boolean oneTurn) {
        void addEnvironment(Map<String, String> environment) {
            environment.put(ENV, values.toString());
        }
    }

    static void addPendingUpdate(Map<String, String> environment, AcpChat.Provider provider, String sessionId) {
        if (provider == AcpChat.Provider.CODEX && !sessionId.isBlank()
                && PropertiesComponent.getInstance().getBoolean(PENDING_UPDATE + sessionId, false)) {
            environment.put("CODEX_ACP_REFRESH_INSTRUCTIONS", sessionId);
        }
    }

    static void instructionsApplied(String sessionId) {
        PropertiesComponent.getInstance().unsetValue(PENDING_UPDATE + sessionId);
    }

    static Capability requestedCapability(String message) {
        var matches = REQUEST.matcher(message);
        Capability requested = null;
        while (matches.find()) {
            for (var option : Capability.values()) {
                if (option.label.equalsIgnoreCase(matches.group(1))) requested = option;
            }
        }
        return requested;
    }

    private static JsonObject read(AcpChat.Provider provider) {
        var profile = new JsonObject();
        for (var option : OPTIONS) profile.addProperty(option.key(), option.enabledByDefault());
        var stored = PropertiesComponent.getInstance().getValue(PREFIX + provider.id());
        try {
            if (stored != null && JsonParser.parseString(stored) instanceof JsonObject data) {
                for (var entry : data.entrySet()) profile.add(entry.getKey(), entry.getValue());
                if (!data.has("webSearch")) profile.addProperty("webSearch", enabled(profile, "plugins"));
            }
        } catch (JsonParseException ignored) {
            // Use the built-in defaults for an unreadable profile.
        }
        for (String mode : MODES.keySet()) {
            boolean readOnly = mode.equals("read-only");
            boolean confirmByDefault = readOnly || mode.equals("workspace-write");
            for (var rule : RULES) {
                var key = mode + "." + rule.key();
                if (profile.has(key)) continue;
                boolean selected = switch (rule.key()) {
                    case "approveShell" -> profile.has("noShellFileWrites")
                            ? enabled(profile, "noShellFileWrites") || readOnly && enabled(profile, "approveShellInReadOnly")
                            : confirmByDefault;
                    case "approveWebSearch" -> readOnly && profile.has("approveWebSearchInReadOnly")
                            ? enabled(profile, "approveWebSearchInReadOnly") : confirmByDefault;
                    default -> profile.has(rule.key()) ? enabled(profile, rule.key()) : rule.enabledByDefault();
                };
                profile.addProperty(key, selected);
            }
        }
        for (var key : List.of("patchOnlyEdits", "noShellFileWrites", "oneFilePerPatch",
                "approveShellInReadOnly", "approveWebSearchInReadOnly")) profile.remove(key);
        return profile;
    }

    static Profile open(Project project, AcpChat.Provider provider, String sessionId) {
        var pending = project.getUserData(ONE_TURN);
        var oneTurn = pending == null ? null : pending.remove(provider.id() + "." + sessionId);
        return new Profile(oneTurn == null ? read(provider) : oneTurn, oneTurn != null);
    }

    private static boolean enabled(JsonObject values, String name) {
        var value = values.get(name);
        return value != null && value.isJsonPrimitive() && value.getAsBoolean();
    }

    private static String value(JsonObject values, String name) {
        var value = values.get(name);
        return value != null && value.isJsonPrimitive() ? value.getAsString() : "";
    }

    private static String mcpText(JsonObject values) {
        return mcpText(array(values, "mcp"));
    }

    private static String mcpText(JsonArray values) {
        var names = new ArrayList<String>();
        for (var name : values) names.add(name.getAsString());
        return String.join(", ", names);
    }

    private static JsonArray mcpSelection(String text) {
        var result = new JsonArray();
        for (var name : text.strip().split("[,\\s]+")) {
            if (name.isBlank()) continue;
            if (!MCP_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("Use an MCP server name or server/tool.");
            }
            if (!result.contains(new JsonPrimitive(name))) result.add(name);
        }
        return result;
    }

    private static Integer parseLimit(String text, String label) {
        if (text.isBlank()) return null;
        try {
            var parsed = Integer.parseInt(text.strip().replace("_", "").replace(" ", ""));
            if (parsed > 0) return parsed;
        } catch (NumberFormatException ignored) {
            // Report the field name below.
        }
        throw new IllegalArgumentException(tr("Enter a positive token count for %s.").formatted(tr(label)));
    }

    static JComponent panel(Project project, AcpChat chat, BooleanSupplier reconnect, Runnable revealEditor) {
        var providers = new JComboBox<>(AcpChat.Provider.values());
        providers.setSelectedItem(chat == null ? AcpChat.Provider.preferred() : chat.provider());
        var layout = new CardLayout();
        var forms = new JPanel(layout);
        for (var provider : AcpChat.Provider.values()) {
            forms.add(profilePanel(project, chat, provider, reconnect, revealEditor), provider.id());
        }
        Runnable select = () -> {
            if (providers.getSelectedItem() instanceof AcpChat.Provider provider) layout.show(forms, provider.id());
        };
        providers.addActionListener(event -> select.run());
        select.run();
        var panel = new JPanel(new BorderLayout());
        panel.add(row(new JBLabel("Provider"), providers), BorderLayout.NORTH);
        panel.add(forms, BorderLayout.CENTER);
        return panel;
    }

    private static JComponent profilePanel(Project project, AcpChat chat, AcpChat.Provider provider,
                                           BooleanSupplier reconnect, Runnable revealEditor) {
        var form = new JPanel(new VerticalLayout(JBUI.scale(7)));
        form.setBorder(JBUI.Borders.empty(10));
        var ollama = provider == AcpChat.Provider.OLLAMA;
        var current = chat != null && chat.provider() == provider;
        var values = read(provider);
        var boxes = new LinkedHashMap<Option, JCheckBox>();
        var sections = new LinkedHashMap<Section, JPanel>();
        for (var section : Section.values()) {
            if (!ollama && section == Section.CONVERSATION) continue;
            var group = section(section.label);
            sections.put(section, group);
            form.add(group);
        }
        for (var option : OPTIONS) {
            if (!ollama && option.ollamaOnly()) continue;
            var box = new JCheckBox(option.label(), enabled(values, option.key()));
            AcpTooltip.set(box, option.help());
            boxes.put(option, box);
            sections.get(option.section()).add(row(box));
        }
        var toolBoxes = new LinkedHashMap<String, JCheckBox>();
        boxes.forEach((option, box) -> toolBoxes.put(option.key(), box));
        var ruleTools = Map.of("patchOnlyEdits", "patch", "approveShell", "commands", "approveWebSearch", "webSearch");
        JCheckBox base = null;
        JCheckBox style = null;
        for (var entry : boxes.entrySet()) {
            if ("base".equals(entry.getKey().key())) base = entry.getValue();
            if ("style".equals(entry.getKey().key())) style = entry.getValue();
        }
        if (ollama && base != null && style != null) {
            var baseBox = base;
            var styleBox = style;
            styleBox.setEnabled(baseBox.isSelected());
            baseBox.addActionListener(event -> styleBox.setEnabled(baseBox.isSelected()));
        }
        if (ollama) {
            sections.get(Section.TOOLS).add(note("Enabling an Ollama workspace tool also includes project rules and permission context when available."));
        }
        var custom = new JBTextArea(value(values, "custom"), 3, 54);
        custom.setLineWrap(true);
        custom.setWrapStyleWord(true);
        var instructions = sections.get(Section.INSTRUCTIONS);
        var grid = new JPanel(new java.awt.GridLayout(0, RULES.size() + 1, JBUI.scale(6), JBUI.scale(2)));
        var modeHeader = new JBLabel("Mode");
        AcpTooltip.set(modeHeader, "These rules are sent to the assistant. The chat mode controls tool permissions.");
        grid.add(modeHeader);
        for (var rule : RULES) {
            var header = new JBLabel(rule.label());
            AcpTooltip.set(header, rule.help());
            grid.add(header);
        }
        MODES.forEach((mode, label) -> {
            grid.add(new JBLabel(label));
            for (var rule : RULES) {
                var option = new Option(mode + "." + rule.key(), rule.label(), rule.section(), false,
                        rule.enabledByDefault(), rule.help());
                var box = new JCheckBox();
                box.setSelected(enabled(values, option.key()));
                box.getAccessibleContext().setAccessibleName(label + " · " + rule.label());
                AcpTooltip.set(box, rule.help());
                var toolBox = toolBoxes.get(ruleTools.get(rule.key()));
                box.setEnabled(toolBox.isSelected());
                toolBox.addItemListener(event -> box.setEnabled(toolBox.isSelected()));
                boxes.put(option, box);
                grid.add(box);
            }
        });
        instructions.add(grid);
        var customLabel = new JBLabel("Your instructions");
        var customHelp = "Optional guidance to send to the model. For example, “Answer in Russian.”";
        AcpTooltip.set(customLabel, customHelp);
        AcpTooltip.set(custom, customHelp);
        instructions.add(customLabel);
        instructions.add(new JBScrollPane(custom));
        var mcp = new JBTextField(mcpText(values), 44);
        var externalTools = section("External tools (MCP)");
        externalTools.add(mcpPicker(chat, mcp));
        form.add(externalTools);
        var limits = section("Context budget");
        form.add(limits);
        var mode = new JComboBox<>(ollama
                ? new String[] { AUTOMATIC, MAXIMUM, CUSTOM } : new String[] { AUTOMATIC, CUSTOM });
        mode.setRenderer(new javax.swing.DefaultListCellRenderer() {
            @Override public Component getListCellRendererComponent(javax.swing.JList<?> list, Object value,
                    int index, boolean selected, boolean focus) {
                return super.getListCellRendererComponent(list, tr((String) value), index, selected, focus);
            }
        });
        var savedWindow = value(values, "window");
        mode.setSelectedItem(savedWindow.isBlank() ? AUTOMATIC : "maximum".equals(savedWindow) ? MAXIMUM : CUSTOM);
        var window = new JBTextField(mode.getSelectedItem().equals(CUSTOM) ? savedWindow : "", 10);
        var windowHelp = ollama
                ? "The window is the model's total budget for input and reply. Use the reported model maximum or enter a limit in tokens."
                : "The window is the model's total budget for input and reply. Automatic uses Codex's model setting.";
        var windowLabel = new JBLabel("Context window");
        AcpTooltip.set(windowLabel, windowHelp);
        AcpTooltip.set(mode, windowHelp);
        AcpTooltip.set(window, windowHelp);
        var reportedWindow = new JBLabel();
        var budget = new JsonObject[] { new JsonObject() };
        var windowUnits = new JBLabel("tokens");
        Runnable updateWindow = () -> {
            var customWindow = CUSTOM.equals(mode.getSelectedItem());
            window.setVisible(customWindow);
            var reported = value(budget[0], MAXIMUM.equals(mode.getSelectedItem()) ? "maximum" : "automatic");
            if (reported.isBlank() && AUTOMATIC.equals(mode.getSelectedItem())) reported = value(budget[0], "maximum");
            reportedWindow.setText(reported.isBlank() ? tr("Unavailable") : reported);
            reportedWindow.setVisible(!customWindow);
            windowUnits.setVisible(customWindow || !reported.isBlank());
        };
        mode.addActionListener(event -> updateWindow.run());
        updateWindow.run();
        limits.add(row(windowLabel, mode, window, reportedWindow, windowUnits));
        var compact = new JBTextField(value(values, "compactAt"), 10);
        var compactLabel = new JBLabel("Summarize older messages at");
        var compactHelp = "Summarizing frees room inside the window and can lose details from older messages. Leave blank for the Codex default.";
        AcpTooltip.set(compactLabel, compactHelp);
        AcpTooltip.set(compact, compactHelp);
        limits.add(row(compactLabel, compact, new JBLabel("tokens")));
        var warning = new JBTextField(value(values, "warnAt"), 10);
        var warningLabel = new JBLabel("Input-token warning at");
        var warningHelp = "Adds a notice in Requests when reported input reaches this threshold. Leave blank to disable the warning.";
        AcpTooltip.set(warningLabel, warningHelp);
        AcpTooltip.set(warning, warningHelp);
        limits.add(row(warningLabel, warning, new JBLabel("tokens")));
        var compactRange = new JBLabel();
        var warningRange = new JBLabel();
        ((JPanel) compact.getParent()).add(compactRange);
        ((JPanel) warning.getParent()).add(warningRange);
        Runnable updateRanges = () -> {
            Integer effective = null;
            try {
                var selected = mode.getSelectedItem();
                effective = CUSTOM.equals(selected) ? parseLimit(window.getText(), "Context window")
                        : parseLimit(value(budget[0], MAXIMUM.equals(selected) ? "maximum" : "automatic"), "Context window");
            } catch (IllegalArgumentException ignored) {
                // Apply shows the input error.
            }
            compactRange.setText(effective == null ? "(≥ 1)" : "(1 ≤ n < " + effective + ")");
            warningRange.setText(effective == null ? "(≥ 1)" : "(1–" + effective + ")");
        };
        mode.addActionListener(event -> updateRanges.run());
        onTextChange(window, updateRanges);
        updateRanges.run();
        if (current && !chat.sessionId().isBlank()) {
            var sessionId = chat.sessionId();
            var params = new JsonObject();
            params.addProperty("sessionId", sessionId);
            chat.settingsRequest("_codex_acp/context_budget", params).thenAccept(result ->
                    SwingUtilities.invokeLater(() -> {
                        if (result == null || project.isDisposed() || !sessionId.equals(chat.sessionId())) return;
                        budget[0] = result;
                        updateWindow.run();
                        updateRanges.run();
                    }));
        }

        Supplier<JsonObject> readForm = () -> {
            var profile = new JsonObject();
            for (var option : OPTIONS) {
                if (!boxes.containsKey(option)) profile.addProperty(option.key(), enabled(values, option.key()));
            }
            boxes.forEach((option, box) -> profile.addProperty(option.key(), box.isSelected()));
            profile.addProperty("custom", custom.getText());
            profile.add("mcp", mcpSelection(mcp.getText()));
            return profile;
        };
        var requestSection = section("Request example");
        var openJson = new JButton("Open latest request JSON");
        openJson.setEnabled(current);
        var diff = new JButton("Diff");
        diff.setVisible(false);
        var requestStatus = new JBLabel();
        requestSection.add(row(openJson, diff, requestStatus));
        if (!current) requestSection.add(note("Open a chat with this provider to inspect its requests."));
        form.add(requestSection);
        if (current) {
            var selectedRecording = new AtomicReference<String>();
            Consumer<Boolean> load = compare -> {
                var params = new JsonObject();
                try {
                    if (compare) {
                        params.add("draft", readForm.get());
                        if (selectedRecording.get() != null) params.addProperty("id", selectedRecording.get());
                    }
                } catch (IllegalArgumentException error) {
                    message(requestStatus, error.getMessage());
                    return;
                }
                openJson.setEnabled(false);
                diff.setEnabled(false);
                message(requestStatus, "Reading recording…");
                chat.settingsRequest("_codex_acp/request_example", params).whenComplete((result, failure) ->
                        SwingUtilities.invokeLater(() -> {
                            openJson.setEnabled(true);
                            diff.setEnabled(true);
                            if (project.isDisposed() || !form.isShowing()) return;
                            if (failure != null) {
                                message(requestStatus, "Could not read the recorded request. Check the connection and retry.");
                                return;
                            }
                            var id = result == null ? "" : value(result, "id");
                            if (id.isEmpty()) {
                                message(requestStatus, selectedRecording.get() == null
                                        ? "Record a chat request in ACP before opening an example."
                                        : "Recording unavailable. Open the latest request JSON again.");
                                return;
                            }
                            selectedRecording.set(id);
                            var before = value(result, "before");
                            var after = value(result, "after");
                            if (compare && before.equals(after)) {
                                message(requestStatus, "No changes in this recording.");
                                return;
                            }
                            message(requestStatus, "");
                            openRequestEditor(project, value(result, "json"), before, after, compare);
                            revealEditor.run();
                        }));
            };
            Runnable updateDiff = () -> diff.setVisible(boxes.entrySet().stream().anyMatch(entry ->
                    entry.getValue().isSelected() != enabled(values, entry.getKey().key()))
                    || !custom.getText().equals(value(values, "custom")) || !mcp.getText().equals(mcpText(values)));
            openJson.addActionListener(event -> load.accept(false));
            diff.addActionListener(event -> load.accept(true));
            boxes.values().forEach(box -> box.addItemListener(event -> updateDiff.run()));
            onTextChange(custom, updateDiff);
            onTextChange(mcp, updateDiff);
        }

        var apply = new JButton("Apply");
        var applyHelp = current ? "Apply saves these settings across projects and reconnects the current chat."
                : "Apply saves these settings across projects for this provider. Other chats pick them up when opened or reconnected.";
        AcpTooltip.set(apply, ollama ? applyHelp : applyHelp + "\n" + OPENAI_CONTEXT_HELP);
        var status = new JBLabel();
        var actions = row(apply);
        var settings = PropertiesComponent.getInstance();
        actions.add(status);
        apply.addActionListener(event -> {
            JsonObject next;
            try {
                next = readForm.get();
                var context = CUSTOM.equals(mode.getSelectedItem()) ? parseLimit(window.getText(), "Context window") : null;
                var compactAt = parseLimit(compact.getText(), "Compaction threshold");
                var warnAt = parseLimit(warning.getText(), "Input-token warning");
                if (CUSTOM.equals(mode.getSelectedItem()) && context == null) {
                    throw new IllegalArgumentException("Enter a custom context window.");
                }
                var maximum = parseLimit(value(budget[0], "maximum"), "Context window");
                if (context != null && maximum != null && context > maximum) {
                    throw new IllegalArgumentException(tr("Context window must be at most %s tokens.").formatted(maximum));
                }
                var effectiveWindow = context != null ? context : MAXIMUM.equals(mode.getSelectedItem()) ? maximum
                        : parseLimit(value(budget[0], "automatic"), "Context window");
                if (effectiveWindow != null && compactAt != null && compactAt >= effectiveWindow) {
                    throw new IllegalArgumentException("Compaction must start before the context window fills.");
                }
                if (effectiveWindow != null && warnAt != null && warnAt > effectiveWindow) {
                    throw new IllegalArgumentException("Input-token warning must fit within the context window.");
                }
                if (context != null) next.addProperty("window", context);
                else if (MAXIMUM.equals(mode.getSelectedItem())) next.addProperty("window", "maximum");
                if (compactAt != null) next.addProperty("compactAt", compactAt);
                if (warnAt != null) next.addProperty("warnAt", warnAt);
            } catch (IllegalArgumentException error) {
                message(status, error.getMessage());
                return;
            }
            if (current && !chat.isIdle()) {
                message(status, "Wait for the current turn to finish.");
                return;
            }
            var id = PREFIX + provider.id();
            var previous = settings.getValue(id);
            settings.setValue(id, next.toString());
            if (!current) {
                AcpSettingsLanguage.dynamic(status, () -> tr("Saved across projects for %s.").formatted(provider));
            } else {
                var pendingKey = PENDING_UPDATE + chat.sessionId();
                var pending = settings.getValue(pendingKey);
                if (!ollama && !chat.sessionId().isBlank()) settings.setValue(pendingKey, "true");
                if (!reconnect.getAsBoolean()) {
                    restore(settings, pendingKey, pending);
                    restore(settings, id, previous);
                    message(status, "The chat could not reconnect.");
                }
            }
        });
        var result = new JPanel(new BorderLayout());
        var scroll = new JBScrollPane(form);
        scroll.getVerticalScrollBar().setUnitIncrement(JBUI.scale(20));
        result.add(scroll, BorderLayout.CENTER);
        result.add(actions, BorderLayout.SOUTH);
        return result;
    }

    private static void openRequestEditor(Project project, String json, String before, String after, boolean compare) {
        var filename = "codex-request.json";
        var fileType = FileTypeManager.getInstance().getFileTypeByFileName(filename);
        var editor = FileEditorManager.getInstance(project);
        if (compare) {
            var factory = DiffContentFactory.getInstance();
            var request = new SimpleDiffRequest(filename, factory.create(project, before, fileType),
                    factory.create(project, after, fileType), tr("Applied settings"), tr("Edited settings"));
            editor.openFile(new SimpleDiffVirtualFile(request), true);
        } else {
            var file = new LightVirtualFile(filename, fileType, json);
            file.setWritable(false);
            editor.openFile(file, true);
        }
    }


    private static void onTextChange(JTextComponent field, Runnable update) {
        field.getDocument().addDocumentListener(new DocumentListener() {
            @Override public void insertUpdate(DocumentEvent event) { update.run(); }
            @Override public void removeUpdate(DocumentEvent event) { update.run(); }
            @Override public void changedUpdate(DocumentEvent event) { update.run(); }
        });
    }

    private static JPanel section(String title) {
        var group = new JPanel(new VerticalLayout(JBUI.scale(3)));
        group.setBorder(javax.swing.BorderFactory.createTitledBorder(title));
        return group;
    }

    private static JBTextArea note(String text) {
        var note = new JBTextArea(text);
        note.setEditable(false);
        note.setFocusable(false);
        note.setOpaque(false);
        note.setLineWrap(true);
        note.setWrapStyleWord(true);
        note.setFont(JBUI.Fonts.smallFont());
        return note;
    }

    static boolean showOffer(Project project, AcpChat chat, Capability capability, Component parent,
                             BooleanSupplier reconnect) {
        if (!chat.isIdle() || chat.sessionId().isBlank()) return false;
        var id = chat.provider().id() + "." + chat.sessionId();
        var selection = read(chat.provider());
        if (!enabled(selection, "offer") || (!capability.key.isEmpty() && enabled(selection, capability.key))) return false;
        JComponent question;
        JBTextField tools = null;
        var workspace = new LinkedHashMap<Option, JCheckBox>();
        if (capability == Capability.MCP) {
            tools = new JBTextField(mcpText(selection), 36);
            question = mcpPicker(chat, tools);
        } else if (capability == Capability.WORKSPACE) {
            var available = new JPanel(new VerticalLayout(JBUI.scale(4)));
            for (var option : OPTIONS) {
                if (!List.of("commands", "patch", "images").contains(option.key())) continue;
                var box = new JCheckBox(option.label(), enabled(selection, option.key()));
                workspace.put(option, box);
                available.add(box);
            }
            question = available;
        } else {
            question = new JBLabel("Allow " + capability.label + " for one continuation of this request?");
        }
        var choices = new String[] { "Allow and Continue", "Decline" };
        var choice = JOptionPane.showOptionDialog(parent, question, "Requested Capability",
                JOptionPane.DEFAULT_OPTION, JOptionPane.QUESTION_MESSAGE, null, choices, choices[1]);
        if (choice != 0) return false;
        if (tools != null) {
            try {
                var allowed = mcpSelection(tools.getText());
                if (allowed.isEmpty()) throw new IllegalArgumentException("Choose at least one configured MCP server or tool.");
                selection.add("mcp", allowed);
            } catch (IllegalArgumentException error) {
                JOptionPane.showMessageDialog(parent, error.getMessage(), "MCP Selection", JOptionPane.WARNING_MESSAGE);
                return false;
            }
        } else if (capability == Capability.WORKSPACE) {
            if (workspace.values().stream().noneMatch(JCheckBox::isSelected)) return false;
            workspace.forEach((option, box) -> selection.addProperty(option.key(), box.isSelected()));
        } else {
            selection.addProperty(capability.key, true);
        }
        var pending = project.getUserData(ONE_TURN);
        if (pending == null) {
            pending = new HashMap<>();
            project.putUserData(ONE_TURN, pending);
        }
        pending.put(id, selection);
        if (reconnect.getAsBoolean()) return true;
        pending.remove(id);
        return false;
    }

    private static void restore(PropertiesComponent properties, String key, String value) {
        if (value == null) properties.unsetValue(key);
        else properties.setValue(key, value);
    }

    private static JComponent mcpPicker(AcpChat chat, JBTextField selection) {
        var picker = new JPanel(new VerticalLayout(JBUI.scale(4)));
        var label = new JBLabel("Allowed servers or tools");
        var help = "MCP connects the assistant to tools supplied by other programs. " +
                "Enter a server name such as docs to allow its tools, or docs/search to allow only search. " +
                "Separate multiple entries with commas. Leave blank to send no MCP tools.";
        AcpTooltip.set(label, help);
        AcpTooltip.set(selection, help);
        picker.add(row(label, selection));
        var choices = new JComboBox<String>();
        choices.setVisible(false);
        var add = new JButton("Add");
        add.setVisible(false);
        add.addActionListener(event -> {
            if (choices.getSelectedItem() instanceof String name) {
                var existing = selection.getText().strip();
                selection.setText(existing.isBlank() ? name : existing + ", " + name);
            }
        });
        var load = new JButton("List Configured MCP");
        load.setEnabled(chat != null);
        AcpTooltip.set(load, chat == null ? "Open a chat to list connections from its Codex configuration."
                : "Lists configured connections and explicitly allowed tool names.");
        var notice = new JBLabel();
        load.addActionListener(event -> {
            load.setEnabled(false);
            message(notice, "");
            var params = new JsonObject();
            params.addProperty("cwd", chat.settingsDirectory().toString());
            chat.settingsRequest("_codex_acp/settings_read", params).whenComplete((result, failure) ->
                    SwingUtilities.invokeLater(() -> {
                        load.setEnabled(true);
                        if (failure != null) {
                            message(notice, "MCP settings are unavailable.");
                            return;
                        }
                        var layers = object(result, "configuration");
                        var names = new TreeSet<String>();
                        addMcpOptions(names, object(layers, "config"));
                        for (var layer : array(layers, "layers")) {
                            if (layer instanceof JsonObject data) addMcpOptions(names, object(data, "config"));
                        }
                        choices.removeAllItems();
                        names.forEach(choices::addItem);
                        choices.setVisible(!names.isEmpty());
                        add.setVisible(!names.isEmpty());
                        if (names.isEmpty()) message(notice, "No configured MCP servers were reported.");
                    }));
        });
        picker.add(row(load, choices, add, notice));
        return picker;
    }

    private static void addMcpOptions(TreeSet<String> names, JsonObject config) {
        var servers = object(config, "mcp_servers");
        if (servers == null) return;
        for (var server : servers.entrySet()) {
            if (!MCP_NAME.matcher(server.getKey()).matches()) continue;
            names.add(server.getKey());
            if (server.getValue() instanceof JsonObject data) {
                for (var tool : array(data, "enabled_tools")) {
                    if (tool instanceof JsonPrimitive name && name.isString()) {
                        var entry = server.getKey() + "/" + name.getAsString();
                        if (MCP_NAME.matcher(entry).matches()) names.add(entry);
                    }
                }
            }
        }
    }

    private static JPanel row(Component... components) {
        var row = new JPanel(new FlowLayout(FlowLayout.LEADING, JBUI.scale(5), 0));
        for (var component : components) row.add(component);
        return row;
    }
}
