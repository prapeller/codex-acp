package io.github.prapeller.codexacp;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import static io.github.prapeller.codexacp.AcpSettingsLanguage.message;
import static io.github.prapeller.codexacp.AcpSettingsLanguage.tr;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.JsonPrimitive;
import com.google.gson.Strictness;
import com.intellij.icons.AllIcons;
import com.intellij.ide.IdeTooltip;
import com.intellij.ide.IdeTooltipManager;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.fileEditor.FileEditorManager;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.wm.WindowManager;
import com.intellij.openapi.ui.popup.Balloon;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.ui.ActiveComponent;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.ui.components.JBTextField;
import com.intellij.ui.components.panels.VerticalLayout;
import com.intellij.ui.table.JBTable;
import com.intellij.ui.treeStructure.Tree;
import com.intellij.util.ui.JBUI;

import javax.swing.Icon;
import javax.swing.DefaultComboBoxModel;
import javax.swing.JButton;
import javax.swing.JCheckBox;
import javax.swing.JComboBox;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JSplitPane;
import javax.swing.JTabbedPane;
import javax.swing.JTable;
import javax.swing.JTree;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.table.AbstractTableModel;
import javax.swing.table.DefaultTableCellRenderer;
import javax.swing.text.JTextComponent;
import javax.swing.tree.DefaultMutableTreeNode;
import javax.swing.tree.DefaultTreeCellRenderer;
import javax.swing.tree.DefaultTreeModel;
import javax.swing.tree.TreePath;
import javax.swing.tree.TreeSelectionModel;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.FlowLayout;
import java.awt.Font;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.text.NumberFormat;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.github.prapeller.codexacp.AcpSession.array;
import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

final class AcpSettingsPopup {
    private static final String TITLE_KEY = "codexAcp.settings.generateTitle";
    private static final String SUGGESTIONS_KEY = "codexAcp.settings.suggestNextMessage";
    private static final String CAPTURE_KEY = "codexAcp.settings.captureRequests";
    private static final String TITLE_ENV = "CODEX_ACP_JETBRAINS_GENERATE_TITLES";
    private static final String SUGGESTIONS_ENV = "CODEX_ACP_PROMPT_SUGGESTIONS";
    static final String CAPTURE_ENV = "CODEX_ACP_JETBRAINS_CAPTURE_REQUESTS";
    private static final Gson JSON = new GsonBuilder().setPrettyPrinting().disableHtmlEscaping().create();
    private static final Gson COMPACT_JSON = new GsonBuilder().disableHtmlEscaping().create();
    private static final Gson CONFIG_VALUE_JSON = new GsonBuilder().setStrictness(Strictness.STRICT).create();
    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm:ss")
            .withZone(ZoneId.systemDefault());

    record Preferences(boolean titles, boolean suggestions, boolean capture) {
        static Preferences load() {
            var properties = PropertiesComponent.getInstance();
            return new Preferences(
                    properties.getBoolean(TITLE_KEY, envEnabled(TITLE_ENV, true)),
                    properties.getBoolean(SUGGESTIONS_KEY, envEnabled(SUGGESTIONS_ENV, false)),
                    properties.getBoolean(CAPTURE_KEY, "true".equals(System.getenv(CAPTURE_ENV))));
        }

        private static boolean envEnabled(String key, boolean defaultValue) {
            var value = System.getenv(key);
            return value == null ? defaultValue : value.strip().equalsIgnoreCase("true");
        }

        void save() {
            var properties = PropertiesComponent.getInstance();
            properties.setValue(TITLE_KEY, Boolean.toString(titles));
            properties.setValue(SUGGESTIONS_KEY, Boolean.toString(suggestions));
            properties.setValue(CAPTURE_KEY, Boolean.toString(capture));
        }

        void addEnvironment(Map<String, String> environment) {
            environment.put(TITLE_ENV, Boolean.toString(titles));
            environment.put(SUGGESTIONS_ENV, Boolean.toString(suggestions));
            environment.put(CAPTURE_ENV, Boolean.toString(capture));
        }

        JsonObject toJson() {
            var result = new JsonObject();
            result.addProperty("titles", titles);
            result.addProperty("suggestions", suggestions);
            result.addProperty("capture", capture);
            return result;
        }
    }

    private record SettingView(String label, JsonElement value, String file, boolean userLayer) {
        SettingView(String label, JsonElement value, String file) {
            this(label, value, file, false);
        }

        @Override public String toString() { return tr(label); }
    }

    private record ConfigEntry(List<Object> path, JsonElement value) {
        @Override public String toString() { return name(); }

        String name() {
            if (path.isEmpty()) return "";
            return path.getLast() instanceof Integer index ? "[" + index + "]" : path.getLast().toString();
        }

        String key() {
            var key = new StringBuilder();
            for (var part : path) {
                if (part instanceof Integer index) {
                    key.append('[').append(index).append(']');
                } else {
                    if (!key.isEmpty()) key.append('.');
                    key.append(part);
                }
            }
            return key.toString();
        }

        boolean writable() {
            return path.stream().allMatch(part -> part instanceof String key
                    && !key.isBlank() && !key.contains("."));
        }
    }

    private record Choice(String value, String label) {
        @Override public String toString() { return tr(label); }
    }

    private record RequestRow(JsonObject data) {
        String id() { return string(data, "id"); }

        AcpRequestUsage usage() { return AcpRequestUsage.read(object(data, "usage")); }

        long time(String field) {
            return data.get(field) instanceof JsonPrimitive value && value.isNumber() ? value.getAsLong() : 0;
        }
    }

    private record RequestEvent(RequestRow request, boolean response) {}

    private enum RequestColumn {
        DIRECTION("↔", 34), TIME("Time", 67), MODEL("Model", 92), PURPOSE("Purpose", 83), STATUS("Status", 76),
        INPUT("Input", 70), UNCACHED_INPUT("Uncached input", 106), CACHED_INPUT("Cached input", 94),
        OUTPUT("Output", 65), COST("Estimate", 79);

        private final String label;
        private final int width;

        RequestColumn(String label, int width) {
            this.label = label;
            this.width = width;
        }
    }

    private final class RequestTableModel extends AbstractTableModel {
        private final RequestColumn[] columns = RequestColumn.values();
        private List<RequestRow> requests = List.of();
        private List<RequestEvent> events = List.of();

        void replace(List<RequestRow> rows) {
            requests = List.copyOf(rows);
            var events = new ArrayList<RequestEvent>();
            for (var row : requests) {
                events.add(new RequestEvent(row, false));
                if (row.time("receivedAt") > 0) events.add(new RequestEvent(row, true));
            }
            this.events = List.copyOf(events);
            fireTableDataChanged();
        }

        @Override public int getRowCount() { return events.size(); }
        @Override public int getColumnCount() { return columns.length; }
        @Override public String getColumnName(int column) { return tr(columns[column].label); }

        @Override public Object getValueAt(int index, int column) {
            var event = events.get(index);
            var row = event.request();
            return switch (columns[column]) {
                case DIRECTION -> event.response() ? "←" : "→";
                case TIME -> {
                    long time = row.time(event.response() ? "receivedAt" : "startedAt");
                    yield time == 0 ? "" : CLOCK.format(Instant.ofEpochMilli(time));
                }
                case MODEL -> string(row.data(), "model");
                case PURPOSE -> {
                    var purpose = string(row.data(), "purpose");
                    yield tr(purpose.isBlank() ? "Conversation" : purpose);
                }
                case STATUS -> tr(string(row.data(), "status"));
                case INPUT -> event.response() ? tokenCount(row.usage().input()) : "";
                case UNCACHED_INPUT -> event.response() ? tokenCount(row.usage().uncachedInput()) : "";
                case OUTPUT -> event.response() ? tokenCount(row.usage().output()) : "";
                case CACHED_INPUT -> event.response() ? tokenCount(row.usage().cachedInput()) : "";
                case COST -> event.response() ? formatEstimate(requestEstimate(row)) : "";
            };
        }
    }

    private static String tokenCount(Long count) {
        return count == null ? "—" : NumberFormat.getIntegerInstance().format(count);
    }

    private static final class TokenTotal {
        private long sum;
        private int reported;

        void add(Long value) {
            if (value == null) return;
            sum += value;
            reported++;
        }

        String display(int count) {
            if (reported == 0) return "—";
            return (reported < count ? "≥" : "") + NumberFormat.getIntegerInstance().format(sum);
        }
    }

    private final Project project;
    private final AcpChat chat;
    private final Consumer<Preferences> applyPreferences;
    private final BooleanSupplier reconnectChat;
    private final JTabbedPane tabs = new JTabbedPane();
    private final JBLabel codexStatus = label("");
    private final JBLabel acpStatus = label("");
    private final JBLabel requestStatus = label("");
    private final JComboBox<SettingView> settingViews = new JComboBox<>();
    private final JBLabel configHelp = label("");
    private final Tree configTree = new Tree(new DefaultTreeModel(new DefaultMutableTreeNode()));
    private final JBScrollPane configScroll = new JBScrollPane(configTree);
    private String displayedConfigView;
    private final JPanel configEditor = new JPanel(new BorderLayout(JBUI.scale(8), 0));
    private final JButton saveSelectedConfig = new JButton();
    private final JButton refreshConfigButton = new JButton("Refresh");
    private final Map<String, String> featureHelp = new HashMap<>();
    private JsonObject configOrigins;
    private JsonObject configRequirements;
    private JsonObject chatConfigOptions;
    private IdeTooltip configHoverTooltip;
    private TreePath configHoverPath;
    private Supplier<JsonElement> selectedConfigInput;
    private final JBTextField configKey = new JBTextField();
    private final JBTextField configValue = new JBTextField();
    private final JComboBox<String> features = new JComboBox<>();
    private final JButton writeConfig = new JButton("Save to User Config");
    private final JButton openConfig = new JButton("Open Source File");
    private final RequestTableModel requestModel = new RequestTableModel();
    private final JBTable requestTable = new JBTable(requestModel) {
        @Override public String getToolTipText(MouseEvent event) {
            int row = rowAtPoint(event.getPoint());
            int column = columnAtPoint(event.getPoint());
            if (row < 0 || column < 0) return null;
            if (convertColumnIndexToModel(column) == RequestColumn.DIRECTION.ordinal()) {
                return tr(requestModel.events.get(convertRowIndexToModel(row)).response()
                        ? "Incoming response" : "Outgoing request");
            }
            return Objects.toString(getValueAt(row, column), "");
        }
    };
    private final JBTextArea requestText = textArea();
    private final JBTextArea requestMetadata = textArea();
    private final JBLabel requestBodyLabel = label("Request body");
    private final JComboBox<Choice> requestView = new JComboBox<>(new Choice[]{
            new Choice("wire", "Outgoing request"),
            new Choice("prepared", "Prepared prompt"),
            new Choice("warmup", "WebSocket warmup context")
    });
    private final JButton previousPage = new JButton("Previous");
    private final JButton nextPage = new JButton("Next");
    private final JBLabel pageInfo = label("");
    private String recordedBody;
    private String formattedBody;
    private String bodyText = "";
    private int bodyPage;
    private static final int PAGE_SIZE = 32_768;
    private final JCheckBox rawBody = new JCheckBox("Raw formatting");
    private final JButton refreshRequests = new JButton("Refresh");
    private final JButton clearRequests = new JButton("Clear List");
    private final javax.swing.table.DefaultTableModel requestTotals =
            new javax.swing.table.DefaultTableModel(1, RequestColumn.values().length);
    private AcpRequestPricing.Catalog prices;
    private AcpRequestPricing.OllamaCatalog ollamaPrices;
    private boolean openAiRequests;
    private boolean ollamaRequests;
    private List<String> cloudModels = List.of();
    private boolean loadingPrices;
    private String userConfigVersion;
    private int requestSelection;
    private boolean loadingRequests;
    private JBPopup popup;
    private Rectangle restoredBounds;

    AcpSettingsPopup(Project project, AcpChat chat, Consumer<Preferences> applyPreferences, BooleanSupplier reconnectChat) {
        this.project = project;
        this.chat = chat;
        this.applyPreferences = applyPreferences;
        this.reconnectChat = reconnectChat;
    }

    void show() {
        BooleanSupplier applyContext = () -> {
            if (!reconnectChat.getAsBoolean()) return false;
            close();
            return true;
        };
        var configuration = codexPanel();
        var requestsPanel = requestPanel();
        tabs.addTab("ACP", acpPanel());
        tabs.addTab("Codex", configuration);
        tabs.addTab("Context", AcpContextSettings.panel(project, chat, applyContext, () -> {
            var settingsWindow = SwingUtilities.getWindowAncestor(tabs);
            var editorWindow = WindowManager.getInstance().getFrame(project);
            if (settingsWindow != null && settingsWindow != editorWindow) settingsWindow.toBack();
            if (editorWindow != null) editorWindow.toFront();
        }));
        tabs.addTab("Requests", requestsPanel);
        tabs.addChangeListener(event -> {
            if (tabs.getSelectedComponent() == configuration) refreshConfig();
            else hideConfigTooltip();
            if (tabs.getSelectedComponent() == requestsPanel) refreshRequests();
        });
        var frame = WindowManager.getInstance().getFrame(project);
        var size = JBUI.size(900, 590);
        if (frame != null && frame.isShowing()) {
            size.width = Math.max(size.width, Math.round(frame.getWidth() * 0.75f));
            size.height = Math.max(size.height, Math.round(frame.getHeight() * 0.86f) - JBUI.scale(28));
        }
        tabs.setPreferredSize(size);
        var fullScreen = titleButton(AllIcons.Windows.MaximizeSmall, "Maximize Settings");
        fullScreen.addActionListener(event -> toggleFullScreen(fullScreen));
        var close = titleButton(AllIcons.Windows.CloseSmall, "Close Settings");
        close.addActionListener(event -> close());
        var controls = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(2), 0));
        controls.setOpaque(false);
        var language = new AcpSettingsLanguage();
        language.bind(tabs);
        Runnable localize = () -> {
            tabs.setTitleAt(2, tr("Context"));
            tabs.setTitleAt(3, tr("Requests"));
            requestTable.getEmptyText().setText(tr("Nothing to show"));
            var columns = requestTable.getColumnModel();
            for (int i = 0; i < columns.getColumnCount(); i++) {
                var column = columns.getColumn(i);
                column.setHeaderValue(requestModel.getColumnName(column.getModelIndex()));
            }
            requestTable.getTableHeader().repaint();
            showConfigView();
            configKey.getEmptyText().setText(tr("Key path"));
            configValue.getEmptyText().setText(tr("JSON value"));
            updateTitleButton(close, close.getIcon(), "Close Settings");
            updateTitleButton(fullScreen, fullScreen.getIcon(),
                    restoredBounds == null ? "Maximize Settings" : "Restore Settings Size");
            if (popup != null) popup.setCaption(tr("Codex ACP Settings"));
            tabs.revalidate();
            tabs.repaint();
        };
        localize.run();
        controls.add(language.selector(localize));
        controls.add(fullScreen);
        controls.add(close);
        popup = JBPopupFactory.getInstance().createComponentPopupBuilder(tabs, null)
                .setTitle(tr("Codex ACP Settings"))
                .setProject(project)
                .setCommandButton(new ActiveComponent() {
                    @Override public JComponent getComponent() { return controls; }

                    @Override public void setActive(boolean active) { }
                })
                .setResizable(true)
                .setMovable(true)
                .setRequestFocus(true)
                .setCancelOnClickOutside(false)
                .setCancelOnWindowDeactivation(false)
                .setCancelOnOtherWindowOpen(false)
                .setNormalWindowLevel(true)
                .setLocateByContent(false)
                .createPopup();
        popup.showCenteredInCurrentWindow(project);
    }

    boolean visible() { return popup != null && popup.isVisible(); }

    void bringToFront() {
        var window = SwingUtilities.getWindowAncestor(tabs);
        if (window != null) {
            window.toFront();
            window.requestFocus();
        }
    }

    void close() {
        hideConfigTooltip();
        if (popup != null && !popup.isDisposed()) popup.cancel();
    }

    private void toggleFullScreen(JButton button) {
        var window = SwingUtilities.getWindowAncestor(tabs);
        if (window == null || !visible()) return;
        if (restoredBounds == null) {
            restoredBounds = window.getBounds();
            popup.setBounds(window.getGraphicsConfiguration().getBounds());
            updateTitleButton(button, AllIcons.Windows.RestoreSmall, "Restore Settings Size");
        } else {
            popup.setBounds(restoredBounds);
            popup.moveToFitScreen();
            restoredBounds = null;
            updateTitleButton(button, AllIcons.Windows.MaximizeSmall, "Maximize Settings");
        }
    }

    private static JButton titleButton(Icon icon, String name) {
        var button = new JButton();
        button.setContentAreaFilled(false);
        button.setBorder(JBUI.Borders.empty(2, 4));
        button.setPreferredSize(JBUI.size(24, 24));
        updateTitleButton(button, icon, name);
        return button;
    }

    private static void updateTitleButton(JButton button, Icon icon, String name) {
        button.setIcon(icon);
        AcpTooltip.set(button, tr(name));
        button.getAccessibleContext().setAccessibleName(tr(name));
    }

    private JPanel acpPanel() {
        var saved = Preferences.load();
        var title = new JCheckBox("Generate chat titles with the model", saved.titles());
        var suggest = new JCheckBox("Ask the model for next-message suggestions", saved.suggestions());
        var capture = new JCheckBox("Record model requests and responses", saved.capture());
        AcpTooltip.set(title, "An extra model request names a new chat. With this off, the title comes from the first message.");
        AcpTooltip.set(suggest, "An extra model request suggests what you could ask next.");
        AcpTooltip.set(capture, String.join("\n",
                "• After sending a message, open Requests to see what was sent to the model and the reported token count.",
                "• Recordings are stored locally. They can contain instructions, file contents, attachments and tool output.",
                "• Context. Open the latest recorded request as JSON. Change options and click Diff to compare with the applied settings.",
                "• OpenAI. If you change this option, Apply reconnects the current chat and clears its request log."));
        var apply = new JButton("Apply");
        var form = new JPanel(new VerticalLayout(JBUI.scale(6)));
        form.add(title);
        form.add(suggest);
        form.add(capture);
        form.add(row(apply));
        form.add(acpStatus);
        apply.addActionListener(event -> {
            var preferences = new Preferences(title.isSelected(), suggest.isSelected(), capture.isSelected());
            preferences.save();
            applyPreferences.accept(preferences);
            if (chat != null && chat.needsRecordingReconnect(preferences)) {
                if (reconnectChat.getAsBoolean()) close();
                else message(acpStatus, "Preferences saved. Click Apply again when the chat is idle to reconnect.");
            } else {
                message(acpStatus, "Preferences saved.");
            }
        });
        form.setBorder(JBUI.Borders.empty(8));
        return form;
    }

    private JPanel codexPanel() {
        refreshConfigButton.addActionListener(event -> refreshConfig());
        setupConfigTree();
        configEditor.setVisible(false);
        settingViews.setPrototypeDisplayValue(new SettingView(tr("Effective Codex configuration") + "      ", null, null));
        settingViews.addActionListener(event -> {
            if (settingViews.getSelectedItem() instanceof SettingView selected) {
                showConfigView();
                openConfig.setEnabled(selected.file() != null);
            }
        });
        openConfig.setEnabled(false);
        openConfig.addActionListener(event -> {
            if (settingViews.getSelectedItem() instanceof SettingView selected && selected.file() != null) {
                var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(Path.of(selected.file()));
                if (file != null) {
                    close();
                    FileEditorManager.getInstance(project).openFile(file, true);
                } else {
                    message(codexStatus, "Config file unavailable.");
                }
            }
        });
        features.addActionListener(event -> {
            var feature = features.getSelectedItem();
            if (feature instanceof String name && !name.isBlank()) {
                configKey.setText("features." + name);
                configValue.selectAll();
                configValue.requestFocusInWindow();
            }
        });
        configKey.setColumns(22);
        configValue.setColumns(20);
        writeConfig.setEnabled(false);
        writeConfig.addActionListener(event -> saveConfig());
        var edit = new JPanel(new VerticalLayout(JBUI.scale(4)));
        edit.add(configEditor);
        edit.add(row(label("Feature"), features));
        edit.add(row(configKey, configValue, writeConfig));
        edit.add(codexStatus);
        var openUserConfig = new JButton("Open User Config");
        openUserConfig.addActionListener(event -> {
            var home = System.getenv("CODEX_HOME");
            var config = home == null || home.isBlank() ? Path.of(System.getProperty("user.home"), ".codex", "config.toml")
                    : Path.of(home, "config.toml");
            var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(config);
            if (file != null) {
                close();
                FileEditorManager.getInstance(project).openFile(file, true);
            } else {
                message(codexStatus, "User config file unavailable.");
            }
        });
        var header = new JPanel(new VerticalLayout(JBUI.scale(4)));
        header.add(row(settingViews, refreshConfigButton, openConfig, openUserConfig));
        header.add(configHelp);
        return panel(header, configScroll, edit);
    }

    private void showConfigView() {
        if (!(settingViews.getSelectedItem() instanceof SettingView view)) return;
        AcpTooltip.set(settingViews, view.toString());
        message(configHelp, view.userLayer() ? "Select a value under config to edit it." : switch (view.label()) {
            case "Effective Codex configuration" -> "Expand branches and select a key to edit its value.";
            case "Setting origins" -> "Shows where each effective value comes from.";
            case "Available features" -> "Features reported by Codex and their current status.";
            case "Managed requirements" -> "Restrictions imposed by your administrator.";
            case "ACP session overrides" -> "Overrides passed by ACP when starting Codex.";
            case "Current chat controls" -> "Settings selected for the current chat.";
            default -> "Values and metadata from this configuration layer.";
        });
        hideConfigTooltip();
        boolean sameView = view.label().equals(displayedConfigView);
        displayedConfigView = view.label();
        var position = sameView ? configScroll.getViewport().getViewPosition() : new Point();
        updateConfigTree(view.value() == null ? com.google.gson.JsonNull.INSTANCE : view.value(), sameView);
        configScroll.getViewport().setViewPosition(position);
        showConfigEditor();
    }

    private void setupConfigTree() {
        configTree.setRootVisible(true);
        configTree.setFont(new Font(Font.MONOSPACED, Font.PLAIN, configTree.getFont().getSize()));
        configTree.setShowsRootHandles(true);
        configTree.getSelectionModel().setSelectionMode(TreeSelectionModel.SINGLE_TREE_SELECTION);
        configTree.setCellRenderer(new DefaultTreeCellRenderer() {
            @Override
            public Component getTreeCellRendererComponent(JTree tree, Object node, boolean selected,
                                                          boolean expanded, boolean leaf, int row, boolean focused) {
                super.getTreeCellRendererComponent(tree, node, selected, expanded, leaf, row, focused);
                putClientProperty("html.disable", true);
                setIcon(null);
                if (node instanceof DefaultMutableTreeNode item && item.getUserObject() instanceof ConfigEntry entry) {
                    var value = entry.value();
                    var prefix = !entry.path().isEmpty() && entry.path().getLast() instanceof String key
                            ? new JsonPrimitive(key) + ": " : "";
                    var preview = value.isJsonObject() ? (leaf ? "{}" : expanded ? "{" : "{ … }")
                            : value.isJsonArray() ? (leaf ? "[]" : expanded ? "[" : "[ … ]")
                            : value.toString();
                    if (!expanded && value instanceof JsonObject obj && obj.get("name") instanceof JsonPrimitive name
                            && entry.path().size() == 1 && entry.path().getFirst() instanceof Integer) {
                        preview = "{ \"name\": " + name + ", … }";
                    }
                    setText(prefix + preview + (leaf || !expanded ? comma(item) : ""));
                } else if (node instanceof DefaultMutableTreeNode end && end.getParent() instanceof DefaultMutableTreeNode parent) {
                    setText(end.toString() + comma(parent));
                }
                return this;
            }
        });
        configTree.addTreeSelectionListener(event -> showConfigEditor());
        var hover = new MouseAdapter() {
            @Override public void mouseEntered(MouseEvent event) { showConfigTooltip(event); }
            @Override public void mouseMoved(MouseEvent event) { showConfigTooltip(event); }
            @Override public void mouseExited(MouseEvent event) { hideConfigTooltip(); }
            @Override public void mousePressed(MouseEvent event) { hideConfigTooltip(); }
        };
        configTree.addMouseListener(hover);
        configTree.addMouseMotionListener(hover);
        configScroll.getViewport().addChangeListener(event -> hideConfigTooltip());
        saveSelectedConfig.addActionListener(event -> saveSelectedConfig());
    }

    private static String comma(DefaultMutableTreeNode node) {
        // The last child of each non-empty container is its closing delimiter.
        return node.getNextSibling() != null && node.getNextSibling().getUserObject() instanceof ConfigEntry ? "," : "";
    }

    private void updateConfigTree(JsonElement data, boolean sameView) {
        var rootPath = new TreePath(configTree.getModel().getRoot());
        var expanded = configTree.getExpandedDescendants(rootPath);
        var expandedPaths = new ArrayList<List<Object>>();
        while (sameView && expanded != null && expanded.hasMoreElements()) {
            var entry = configEntry(expanded.nextElement());
            if (entry != null) expandedPaths.add(entry.path());
        }
        var selected = configEntry(configTree.getSelectionPath());
        var root = new DefaultMutableTreeNode(new ConfigEntry(List.of(), data));
        var paths = new HashMap<List<Object>, TreePath>();
        addConfigChildren(root, data, List.of(), new TreePath(root), paths);
        configTree.setModel(new DefaultTreeModel(root));
        configTree.expandPath(new TreePath(root));
        if (!sameView && data instanceof JsonObject layer && layer.has("config") && layer.has("name")) {
            configTree.expandPath(paths.get(List.of("config")));
        }
        expandedPaths.stream().map(paths::get).filter(Objects::nonNull).forEach(configTree::expandPath);
        if (sameView && selected != null && !selected.path().isEmpty()) configTree.setSelectionPath(paths.get(selected.path()));
    }

    private static void addConfigChildren(DefaultMutableTreeNode parent, JsonElement value, List<Object> parts,
                                          TreePath parentPath, Map<List<Object>, TreePath> paths) {
        if (value instanceof JsonObject group) {
            group.entrySet().forEach(entry -> addConfigNode(parent, entry.getKey(), entry.getValue(), parts, parentPath, paths));
        } else if (value instanceof JsonArray items) {
            for (int i = 0; i < items.size(); i++) {
                addConfigNode(parent, i, items.get(i), parts, parentPath, paths);
            }
        }
        if (parent.getChildCount() > 0) {
            parent.add(new DefaultMutableTreeNode(value.isJsonArray() ? "]" : "}"));
        }
    }

    private static void addConfigNode(DefaultMutableTreeNode parent, Object part, JsonElement value, List<Object> parts,
                                      TreePath parentPath, Map<List<Object>, TreePath> paths) {
        var path = new ArrayList<>(parts);
        path.add(part);
        var entry = new ConfigEntry(List.copyOf(path), value);
        var node = new DefaultMutableTreeNode(entry);
        parent.add(node);
        var treePath = parentPath.pathByAddingChild(node);
        paths.put(entry.path(), treePath);
        addConfigChildren(node, value, entry.path(), treePath, paths);
    }

    private static ConfigEntry configEntry(TreePath path) {
        return path != null && path.getLastPathComponent() instanceof DefaultMutableTreeNode node
                && node.getUserObject() instanceof ConfigEntry entry ? entry : null;
    }

    private ConfigEntry configTarget(TreePath path) {
        var entry = configEntry(path);
        if (entry == null || entry.path().isEmpty()
                || !(settingViews.getSelectedItem() instanceof SettingView view)) return null;
        var parts = entry.path();
        if ("Effective Codex configuration".equals(view.label())) return entry;
        if ("Available features".equals(view.label()) && parts.size() == 2
                && parts.getFirst() instanceof Integer index && "enabled".equals(parts.getLast())
                && view.value() instanceof JsonArray features && index < features.size()
                && features.get(index) instanceof JsonObject feature && !"removed".equals(string(feature, "stage"))) {
            return new ConfigEntry(List.of("features", string(feature, "name")), entry.value());
        }
        if (view.userLayer()
                && parts.size() > 1 && "config".equals(parts.getFirst())) {
            return new ConfigEntry(parts.subList(1, parts.size()), entry.value());
        }
        return null;
    }

    private void showConfigTooltip(MouseEvent event) {
        var path = configTree.getPathForLocation(event.getX(), event.getY());
        if (Objects.equals(path, configHoverPath)) return;
        hideConfigTooltip();
        var entry = configTarget(path);
        if (entry == null) return;
        var bounds = configTree.getPathBounds(path);
        if (bounds == null) return;
        var key = entry.key();
        var source = object(object(configOrigins, key), "name");
        var file = string(source, "file");
        var description = configDescription(key) + (file.isBlank() ? "" : "\n" + file);
        var content = new JBLabel("<html><div style='width:" + JBUI.scale(250) + "px'><b>"
                + StringUtil.escapeXmlEntities(key) + "</b><br>"
                + StringUtil.escapeXmlEntities(description).replace("\n", "<br>") + "</div></html>");
        configHoverPath = path;
        configHoverTooltip = new IdeTooltip(configTree, new Point(event.getX(), bounds.y + bounds.height), content) {
            @Override public boolean canBeDismissedOnTimeout() { return false; }
        }.setPreferredPosition(Balloon.Position.below);
        IdeTooltipManager.getInstance().show(configHoverTooltip, false, false);
    }

    private void hideConfigTooltip() {
        if (configHoverTooltip != null) configHoverTooltip.hide();
        configHoverTooltip = null;
        configHoverPath = null;
    }

    private void showConfigEditor() {
        configEditor.removeAll();
        selectedConfigInput = null;
        var entry = configTarget(configTree.getSelectionPath());
        if (entry == null || !entry.writable() || entry.value() instanceof JsonObject group && !group.isEmpty()) {
            configEditor.setVisible(false);
            return;
        }
        var key = entry.key();
        var name = label(key);
        AcpTooltip.set(name, configDescription(key));
        configEditor.add(name, BorderLayout.WEST);
        var value = entry.value();
        var choices = configChoices(entry);
        if (choices != null) {
            var select = new JComboBox<>(choices.toArray(String[]::new));
            select.setEditable("model".equals(key) || "review_model".equals(key));
            var current = value instanceof JsonPrimitive primitive ? primitive.getAsString() : null;
            select.setSelectedItem(current);
            name.setLabelFor(select);
            configEditor.add(select, BorderLayout.CENTER);
            selectedConfigInput = () -> {
                var selectedValue = select.isEditable() ? select.getEditor().getItem() : select.getSelectedItem();
                if (!(selectedValue instanceof String selected) || selected.isBlank()) return null;
                return value instanceof JsonPrimitive primitive && primitive.isBoolean()
                        ? new JsonPrimitive(Boolean.parseBoolean(selected)) : new JsonPrimitive(selected);
            };
        } else {
            var primitive = value instanceof JsonPrimitive scalar ? scalar : null;
            var input = primitive != null ? primitive.getAsString() : value.isJsonNull() ? "" : JSON.toJson(value);
            JTextComponent field;
            if (input.indexOf('\n') >= 0) {
                var area = new JBTextArea(input, 3, 28);
                field = area;
                configEditor.add(new JBScrollPane(area), BorderLayout.CENTER);
            } else {
                var text = new JBTextField(input, 28);
                text.addActionListener(event -> saveSelectedConfig());
                if (value.isJsonNull()) text.getEmptyText().setText(tr("JSON value"));
                field = text;
                configEditor.add(text, BorderLayout.CENTER);
            }
            name.setLabelFor(field);
            selectedConfigInput = () -> {
                if (primitive != null && primitive.isString()) return new JsonPrimitive(field.getText());
                var parsed = CONFIG_VALUE_JSON.fromJson(field.getText(), JsonElement.class);
                if (parsed == null || parsed.isJsonNull()) return null;
                if (primitive != null && (!parsed.isJsonPrimitive() || !parsed.getAsJsonPrimitive().isNumber())
                        || value.isJsonArray() && !parsed.isJsonArray()
                        || value.isJsonObject() && !parsed.isJsonObject()) {
                    throw new JsonParseException("Unexpected configuration value type");
                }
                return parsed;
            };
        }
        saveSelectedConfig.setText(tr("Save"));
        saveSelectedConfig.setEnabled(writeConfig.isEnabled());
        AcpTooltip.set(saveSelectedConfig, tr("Save to User Config"));
        configEditor.add(row(saveSelectedConfig), BorderLayout.EAST);
        configEditor.setVisible(true);
        configEditor.revalidate();
        configEditor.repaint();
    }

    private void saveSelectedConfig() {
        var entry = configTarget(configTree.getSelectionPath());
        if (entry == null || selectedConfigInput == null || !writeConfig.isEnabled()) return;
        try {
            var value = selectedConfigInput.get();
            if (value == null) {
                message(codexStatus, "Enter a valid JSON value.");
            } else if (!value.equals(entry.value())) {
                saveConfig(entry.key(), value);
            }
        } catch (JsonParseException invalid) {
            message(codexStatus, "Enter a valid JSON value.");
        }
    }

    private List<String> configChoices(ConfigEntry entry) {
        var key = entry.key();
        var value = entry.value();
        if (value instanceof JsonPrimitive primitive && primitive.isBoolean()) return List.of("true", "false");
        if (!value.isJsonNull() && !(value instanceof JsonPrimitive primitive && primitive.isString())) return null;
        var choices = new ArrayList<>(switch (key) {
            case "approval_policy" -> List.of("on-request", "never");
            case "approvals_reviewer" -> List.of("user", "auto_review");
            case "forced_login_method" -> List.of("chatgpt", "api");
            case "sandbox_mode" -> List.of("read-only", "workspace-write", "danger-full-access");
            case "web_search" -> List.of("disabled", "cached", "indexed", "live");
            case "model_reasoning_summary" -> List.of("auto", "concise", "detailed", "none");
            case "model_verbosity" -> List.of("low", "medium", "high");
            case "model", "review_model" -> chatConfigChoices("model");
            case "model_reasoning_effort", "plan_mode_reasoning_effort" -> reasoningChoices();
            default -> List.<String>of();
        });
        if (choices.isEmpty()) return null;
        var restriction = switch (key) {
            case "approval_policy" -> "allowedApprovalPolicies";
            case "approvals_reviewer" -> "allowedApprovalsReviewers";
            case "forced_login_method" -> "allowedLoginMethods";
            case "sandbox_mode" -> "allowedSandboxModes";
            case "web_search" -> "allowedWebSearchModes";
            default -> "";
        };
        if (configRequirements != null && configRequirements.get(restriction) instanceof JsonArray allowed) {
            choices.removeIf(choice -> !allowed.contains(new JsonPrimitive(choice))
                    && !("web_search".equals(key) && "disabled".equals(choice)));
        }
        if (value instanceof JsonPrimitive current && !choices.contains(current.getAsString())) {
            choices.addFirst(current.getAsString());
        }
        return choices;
    }

    private List<String> reasoningChoices() {
        if (!(settingViews.getSelectedItem() instanceof SettingView view)
                || !(view.value() instanceof JsonObject data)) return List.of();
        if (view.userLayer()) data = object(data, "config");
        for (var item : array(chatConfigOptions, "options")) {
            if (item instanceof JsonObject option && "model".equals(string(option, "id"))
                    && string(data, "model").equals(string(option, "current"))) {
                return chatConfigChoices("reasoning_effort");
            }
        }
        return List.of();
    }

    private List<String> chatConfigChoices(String id) {
        if (!"codex".equals(string(chatConfigOptions, "provider"))) return List.of();
        var values = new ArrayList<String>();
        for (var item : array(chatConfigOptions, "options")) {
            if (item instanceof JsonObject option && id.equals(string(option, "id"))) {
                for (var choice : array(option, "choices")) {
                    if (choice instanceof JsonObject data) {
                        var value = string(data, "value");
                        if (!value.isBlank()) values.add(value);
                    }
                }
            }
        }
        return values;
    }

    private String configDescription(String key) {
        var feature = key.startsWith("features.") ? featureHelp.get(key.substring("features.".length())) : null;
        if (feature != null && !feature.isBlank()) return feature;
        return tr(switch (key) {
            case "model" -> "Default model for new sessions.";
            case "approval_policy" -> "When Codex asks for approval to run a command.";
            case "model_reasoning_effort" -> "How much reasoning the model uses by default.";
            case "features" -> "Flags that enable or disable Codex capabilities.";
            case "features.memories" -> "Controls whether Codex can use memories from previous sessions.";
            case "desktop" -> "Appearance and behavior of the Codex desktop app.";
            case "history.persistence" -> "Controls whether Codex saves prompt history.";
            case "project_root_markers" -> "Files and directories Codex uses to locate the project root.";
            default -> "Description unavailable for this key.";
        });
    }

    private void refreshConfig() {
        if (refreshConfigButton.isEnabled()) loadConfig();
    }

    private void loadConfig() {
        if (chat == null) {
            message(codexStatus, "Open a chat to read its Codex configuration.");
            return;
        }
        setConfigBusy(true);
        message(codexStatus, "Reading Codex configuration…");
        rpc("_codex_acp/settings_read", object("cwd", chat.settingsDirectory().toString()), codexStatus, result -> {
            String selected = settingViews.getSelectedItem() instanceof SettingView view ? view.label() : "";
            var views = new ArrayList<SettingView>();
            var configuration = object(result, "configuration");
            configOrigins = object(configuration, "origins");
            configRequirements = object(result, "requirements");
            chatConfigOptions = chat.settingsSummary();
            featureHelp.clear();
            for (var feature : array(result, "features")) {
                if (feature instanceof JsonObject entry) {
                    var help = string(entry, "description");
                    if (help.isBlank()) help = string(entry, "announcement");
                    featureHelp.put(string(entry, "name"), help);
                }
            }
            userConfigVersion = null;
            if (configuration != null) {
                views.add(new SettingView("Effective Codex configuration", configuration.get("config"), null));
                views.add(new SettingView("Setting origins", configuration.get("origins"), null));
                for (var entry : array(configuration, "layers")) {
                    if (!(entry instanceof JsonObject layer)) continue;
                    var source = object(layer, "name");
                    var type = string(source, "type");
                    var file = string(source, "file");
                    if (file.isBlank() && "project".equals(type) && !string(source, "dotCodexFolder").isBlank()) {
                        file = Path.of(string(source, "dotCodexFolder"), "config.toml").toString();
                    }
                    boolean userLayer = "user".equals(type) && string(source, "profile").isBlank();
                    if (userLayer) {
                        userConfigVersion = string(layer, "version");
                    }
                    var label = file.isBlank() ? type : type + " · " + file;
                    views.add(new SettingView(label, layer, file.isBlank() ? null : file, userLayer));
                }
            }
            views.add(new SettingView("Available features", result.get("features"), null));
            views.add(new SettingView("Managed requirements", result.get("requirements"), null));
            views.add(new SettingView("ACP session overrides", result.get("sessionOverrides"), null));
            views.add(new SettingView("Current chat controls", chatConfigOptions, null));
            var viewModel = new DefaultComboBoxModel<>(views.toArray(SettingView[]::new));
            views.stream().filter(view -> view.label().equals(selected)).findFirst().ifPresent(viewModel::setSelectedItem);
            settingViews.setModel(viewModel);
            openConfig.setEnabled(settingViews.getSelectedItem() instanceof SettingView view && view.file() != null);
            showConfigView();
            features.removeAllItems();
            features.addItem("");
            for (var feature : array(result, "features")) {
                if (feature instanceof JsonObject entry && !"removed".equals(string(entry, "stage"))) {
                    features.addItem(string(entry, "name"));
                }
            }
            setConfigBusy(false);
            message(codexStatus, "Changes target the user config. Workspace overrides and managed requirements can take precedence.");
        }).whenComplete((result, failure) -> {
            if (failure != null) SwingUtilities.invokeLater(() -> setConfigBusy(false));
        });
    }

    private void setConfigBusy(boolean busy) {
        refreshConfigButton.setEnabled(!busy);
        writeConfig.setEnabled(!busy && settingViews.getItemCount() > 0);
        saveSelectedConfig.setEnabled(writeConfig.isEnabled());
    }

    private void saveConfig() {
        var key = configKey.getText().strip();
        var value = configValue.getText();
        if (key.isEmpty() || value.isBlank()) {
            message(codexStatus, "Enter a key path and a JSON value.");
            return;
        }
        try {
            saveConfig(key, JsonParser.parseString(value));
        } catch (JsonParseException invalid) {
            message(codexStatus, "Enter a valid JSON value.");
        }
    }

    private void saveConfig(String key, JsonElement value) {
        if (!writeConfig.isEnabled()) return;
        var params = object("keyPath", key);
        params.add("value", value);
        if (userConfigVersion != null && !userConfigVersion.isBlank()) params.addProperty("expectedVersion", userConfigVersion);
        setConfigBusy(true);
        message(codexStatus, "Saving configuration…");
        rpc("_codex_acp/config_write", params, codexStatus, result -> {
            var version = string(result, "version");
            if (!version.isBlank()) userConfigVersion = version;
            loadConfig();
        })
                .whenComplete((result, failure) -> {
                    if (failure != null) SwingUtilities.invokeLater(() -> setConfigBusy(false));
                });
    }

    private JPanel requestPanel() {
        requestTable.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        requestTable.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        var alignRight = new DefaultTableCellRenderer();
        alignRight.setHorizontalAlignment(JBLabel.RIGHT);
        var alignCenter = new DefaultTableCellRenderer();
        alignCenter.setHorizontalAlignment(JBLabel.CENTER);
        int columnsWidth = 0;
        for (var column : RequestColumn.values()) {
            var viewColumn = requestTable.getColumnModel().getColumn(column.ordinal());
            int width = JBUI.scale(column.width);
            viewColumn.setPreferredWidth(width);
            columnsWidth += width;
            if (column.ordinal() >= RequestColumn.INPUT.ordinal()) viewColumn.setCellRenderer(alignRight);
            if (column == RequestColumn.DIRECTION) viewColumn.setCellRenderer(alignCenter);
        }
        requestTable.getSelectionModel().addListSelectionListener(event -> {
            if (!event.getValueIsAdjusting()) showRequest();
        });
        refreshRequests.addActionListener(event -> refreshRequests());
        clearRequests.setEnabled(chat != null);
        clearRequests.addActionListener(event -> {
            setRequestsLoading(true);
            rpc("_codex_acp/requests_clear", new JsonObject(), requestStatus, ignored -> {
                replaceRequests(List.of());
                updateRequestTotals();
                setRequestsLoading(false);
                refreshRequests();
            }).whenComplete((result, failure) -> {
                if (failure != null) SwingUtilities.invokeLater(() -> setRequestsLoading(false));
            });
        });
        requestView.setEnabled(false);
        requestView.addActionListener(event -> showRequest());
        rawBody.addActionListener(event -> displayBody());
        previousPage.addActionListener(event -> showBodyPage(bodyPage - 1));
        nextPage.addActionListener(event -> showBodyPage(bodyPage + 1));
        setBody("");
        var metadata = new JPanel(new BorderLayout());
        metadata.add(row(label("Request metadata and token usage")), BorderLayout.NORTH);
        metadata.add(new JBScrollPane(requestMetadata), BorderLayout.CENTER);
        var body = new JPanel(new BorderLayout());
        body.add(row(requestBodyLabel, requestView, rawBody), BorderLayout.NORTH);
        body.add(row(previousPage, pageInfo, nextPage), BorderLayout.SOUTH);
        requestText.setLineWrap(true);
        requestText.setWrapStyleWord(true);
        body.add(new JBScrollPane(requestText), BorderLayout.CENTER);
        metadata.setMinimumSize(JBUI.size(0, 40));
        body.setMinimumSize(JBUI.size(0, 40));
        var details = new JSplitPane(JSplitPane.VERTICAL_SPLIT, metadata, body);
        details.setContinuousLayout(true);
        details.setDividerLocation(JBUI.scale(140));
        var list = new JBScrollPane(requestTable);
        list.setMinimumSize(JBUI.size(180, 0));
        var columns = requestTable.getColumnModel();
        requestTable.setTableHeader(new javax.swing.table.JTableHeader(columns) {
            @Override public String getToolTipText(MouseEvent event) {
                int view = columnAtPoint(event.getPoint());
                if (view < 0) return null;
                var column = RequestColumn.values()[columns.getColumn(view).getModelIndex()];
                return switch (column) {
                    case UNCACHED_INPUT -> tr("Uncached input includes tokens written to the prompt cache.");
                    case OUTPUT -> tr("Reasoning tokens are part of output. OpenAI reports cache hits for input.");
                    case COST -> tr(openAiRequests
                            ? "Uses current Standard API token rates in USD. Subscription charges and tool fees are outside this estimate."
                            : "Local Ollama models have no Ollama token fee. Cloud estimates use published USD rates. ≤ marks an upper bound when cache usage is unavailable.");
                    default -> tr(column.label);
                };
            }
        });
        var totals = new JBTable(requestTotals, columns) {
            @Override public boolean isCellEditable(int row, int column) { return false; }
            @Override public String getToolTipText(MouseEvent event) {
                int column = columnAtPoint(event.getPoint());
                return column < 0 ? null : Objects.toString(getValueAt(0, column), "");
            }
        };
        totals.setAutoResizeMode(JTable.AUTO_RESIZE_OFF);
        totals.setFocusable(false);
        totals.setRowSelectionAllowed(false);
        var totalsViewport = new javax.swing.JViewport();
        totalsViewport.setView(totals);
        totalsViewport.setPreferredSize(JBUI.size(0, totals.getRowHeight() + 2));
        list.getViewport().addChangeListener(event -> totalsViewport.setViewPosition(
                new java.awt.Point(list.getViewport().getViewPosition().x, 0)));
        var requests = new JPanel(new BorderLayout());
        requests.add(list, BorderLayout.CENTER);
        requests.add(totalsViewport, BorderLayout.SOUTH);
        var split = new JSplitPane(JSplitPane.HORIZONTAL_SPLIT, requests, details);
        split.setContinuousLayout(true);
        var listInsets = list.getInsets();
        var viewportBorder = list.getViewportBorder();
        var viewportInsets = viewportBorder == null ? JBUI.emptyInsets() : viewportBorder.getBorderInsets(list);
        int listWidth = columnsWidth + listInsets.left + listInsets.right + viewportInsets.left + viewportInsets.right
                + list.getVerticalScrollBar().getPreferredSize().width;
        split.setDividerLocation(split.getInsets().left + listWidth);
        split.setResizeWeight(0.35);
        updateRequestTotals();
        return panel(row(refreshRequests, clearRequests), split, requestStatus);
    }

    private void updateRequestTotals() {
        var input = new TokenTotal();
        var uncached = new TokenTotal();
        var cached = new TokenTotal();
        var output = new TokenTotal();
        var models = new java.util.LinkedHashSet<String>();
        var cost = BigDecimal.ZERO;
        int priced = 0;
        boolean upperBound = false;
        int count = requestModel.requests.size();
        for (var request : requestModel.requests) {
            var usage = request.usage();
            input.add(usage.input());
            uncached.add(usage.uncachedInput());
            cached.add(usage.cachedInput());
            output.add(usage.output());
            var model = string(request.data(), "model");
            if (!model.isBlank()) models.add(model);
            var estimate = requestEstimate(request);
            if (estimate != null) {
                cost = cost.add(estimate.usd());
                upperBound |= estimate.upperBound();
                priced++;
            }
        }
        var values = new Object[]{"", tokenCount((long) count), models.isEmpty() ? "—" : String.join(", ", models),
                "—", "—", input.display(count), uncached.display(count), cached.display(count), output.display(count),
                priced == 0 ? "—" : formatEstimate(new AcpRequestPricing.Estimate(cost, upperBound))};
        for (int column = 0; column < values.length; column++) {
            requestTotals.setValueAt(values[column], 0, column);
        }
    }

    private AcpRequestPricing.Estimate requestEstimate(RequestRow row) {
        if (openAiRequests) {
            var amount = prices == null ? null : prices.estimate(string(row.data(), "model"), row.usage());
            return amount == null ? null : new AcpRequestPricing.Estimate(amount, false);
        }
        if (bool(row.data(), "ollamaLocalModel")) return new AcpRequestPricing.Estimate(BigDecimal.ZERO, false);
        var model = string(row.data(), "ollamaCloudModel");
        return model.isBlank() || ollamaPrices == null ? null
                : ollamaPrices.estimate(model, row.time("startedAt"), row.usage());
    }

    private static String formatEstimate(AcpRequestPricing.Estimate estimate) {
        if (estimate == null) return "—";
        var currency = NumberFormat.getCurrencyInstance(Locale.US);
        currency.setMaximumFractionDigits(4);
        if (estimate.upperBound()) currency.setRoundingMode(RoundingMode.CEILING);
        return (estimate.upperBound() ? "≤" : "") + currency.format(estimate.usd());
    }

    private record PricingCatalogs(AcpRequestPricing.Catalog openAi, AcpRequestPricing.OllamaCatalog ollama) {}

    private void refreshRequestPrices() {
        if (loadingPrices || (!openAiRequests && cloudModels.isEmpty()) || requestModel.requests.isEmpty()) return;
        boolean forOpenAi = openAiRequests;
        var models = cloudModels;
        loadingPrices = true;
        CompletableFuture.supplyAsync(() -> {
            try {
                return forOpenAi ? new PricingCatalogs(AcpRequestPricing.load(), null)
                        : new PricingCatalogs(null, AcpRequestPricing.loadOllama(models));
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, com.intellij.util.concurrency.AppExecutorUtil.getAppExecutorService()).whenComplete((loaded, failure) ->
                SwingUtilities.invokeLater(() -> {
                    loadingPrices = false;
                    if (popup == null || popup.isDisposed()) return;
                    if (failure == null) {
                        prices = loaded.openAi();
                        ollamaPrices = loaded.ollama();
                    }
                    if (requestModel.getRowCount() > 0) {
                        requestModel.fireTableRowsUpdated(0, requestModel.getRowCount() - 1);
                    }
                    updateRequestTotals();
                }));
    }

    private void setRequestsLoading(boolean loading) {
        loadingRequests = loading;
        refreshRequests.setEnabled(!loading);
        clearRequests.setEnabled(chat != null && !loading);
    }

    private void refreshRequests() {
        if (loadingRequests || chat == null) {
            if (chat == null) message(requestStatus, "Open a chat to view its model requests.");
            return;
        }
        setRequestsLoading(true);
        rpc("_codex_acp/requests_list", new JsonObject(), requestStatus, result -> {
            var requests = new ArrayList<RequestRow>();
            for (var entry : array(result, "requests")) {
                if (entry instanceof JsonObject data) requests.add(new RequestRow(data));
            }
            openAiRequests = bool(result, "openAiTrace");
            ollamaRequests = bool(result, "ollama");
            replaceRequests(requests);
            refreshRequestPrices();
            updateRequestTotals();
            var acp = object(result, "acp");
            if (openAiRequests) {
                message(requestStatus, bool(acp, "capture")
                        ? "OpenAI trace active. Closing the chat connection removes its temporary files."
                        : "This OpenAI connection still records. Reconnect from ACP to stop and remove its temporary files.");
            } else if (ollamaRequests) {
                message(requestStatus, bool(acp, "capture") ? "Ollama recording active." : "Ollama recording is off.");
            } else {
                message(requestStatus, "Enable recording in ACP and click Apply when the chat is idle.");
            }
        }).whenComplete((result, failure) -> SwingUtilities.invokeLater(() -> setRequestsLoading(false)));
    }

    private RequestEvent selectedRequest() {
        int index = requestTable.getSelectedRow();
        return index < 0 ? null : requestModel.events.get(requestTable.convertRowIndexToModel(index));
    }

    private void replaceRequests(List<RequestRow> requests) {
        var selected = selectedRequest();
        cloudModels = requests.stream().map(row -> string(row.data(), "ollamaCloudModel"))
                .filter(model -> !model.isBlank()).distinct().toList();
        var selection = requestTable.getSelectionModel();
        selection.setValueIsAdjusting(true);
        try {
            requestModel.replace(requests);
            if (requestModel.events.isEmpty()) return;
            int index = 0;
            if (selected != null) {
                for (int i = 0; i < requestModel.events.size(); i++) {
                    var event = requestModel.events.get(i);
                    if (event.response() == selected.response() && event.request().id().equals(selected.request().id())) {
                        index = i;
                        break;
                    }
                }
            }
            int viewIndex = requestTable.convertRowIndexToView(index);
            requestTable.setRowSelectionInterval(viewIndex, viewIndex);
            var visible = requestTable.getCellRect(viewIndex, 0, true);
            visible.x = requestTable.getVisibleRect().x;
            visible.width = 1;
            requestTable.scrollRectToVisible(visible);
        } finally {
            selection.setValueIsAdjusting(false);
        }
    }

    private void showRequest() {
        int selection = ++requestSelection;
        recordedBody = formattedBody = null;
        var event = selectedRequest();
        boolean isResponse = event != null && event.response();
        message(requestBodyLabel, isResponse ? "Response body" : "Request body");
        requestView.setVisible(!isResponse);
        if (event == null) {
            requestView.setEnabled(false);
            showText(requestMetadata, "");
            setBody("");
            return;
        }
        var row = event.request();
        var details = row.data().deepCopy();
        requestView.setEnabled(bool(details, "preparedAvailable") || bool(details, "warmupAvailable"));
        var view = isResponse ? "response" : requestView.isEnabled() && requestView.getSelectedItem() instanceof Choice choice
                ? choice.value() : "wire";
        showText(requestMetadata, JSON.toJson(details));
        bodyMessage(isResponse ? "Loading response body…" : "Loading request body…");
        var params = object("id", row.id(), "view", view);
        rpc("_codex_acp/request_read", params, requestStatus, result -> {
            if (selection != requestSelection) return;
            if (result.has("usage") && !result.get("usage").isJsonNull()) details.add("usage", result.get("usage"));
            var usage = object(result, "usage");
            var input = usage == null ? null : usage.get("input_tokens");
            var warning = chat.inputTokenWarning();
            if (warning != null && input instanceof JsonPrimitive count && count.isNumber() && count.getAsLong() >= warning) {
                details.addProperty("inputTokenWarning", tr("Reported input reached the configured threshold of %s tokens.").formatted(warning));
            }
            if (!string(result, "purpose").isBlank()) details.addProperty("purpose", string(result, "purpose"));
            var body = result.get("body");
            if (body != null && !body.isJsonNull()) {
                var raw = body.getAsString();
                if (raw.isBlank()) {
                    bodyMessage(isResponse ? "The recorded response body is empty." : "The recorded request body is empty.");
                    showText(requestMetadata, JSON.toJson(details));
                    return;
                }
                CompletableFuture.supplyAsync(() -> {
                    if (!isResponse) describeBody(details, raw);
                    return isResponse ? prettyResponseBody(raw) : prettyBody(raw);
                }).whenComplete((text, error) -> SwingUtilities.invokeLater(() -> {
                    if (selection != requestSelection || popup == null || popup.isDisposed()) return;
                    recordedBody = raw;
                    formattedBody = error == null ? text : raw;
                    displayBody();
                    showText(requestMetadata, JSON.toJson(details));
                }));
                return;
            } else {
                bodyMessage("The body is unavailable or exceeded the capture limit.");
            }
            showText(requestMetadata, JSON.toJson(details));
        }).whenComplete((result, failure) -> {
            if (failure != null) SwingUtilities.invokeLater(() -> {
                if (selection == requestSelection) bodyMessage("Could not read the recorded body.");
            });
        });
    }

    private void displayBody() {
        if (recordedBody != null) setBody(rawBody.isSelected() ? recordedBody : formattedBody);
    }

    private void bodyMessage(String source) {
        setBody("");
        message(requestText, source);
    }

    private void setBody(String text) {
        requestText.putClientProperty("codexAcp.message", null);
        bodyText = text;
        showBodyPage(0);
    }

    private void showBodyPage(int page) {
        bodyPage = page;
        int pages = Math.max(1, (bodyText.length() + PAGE_SIZE - 1) / PAGE_SIZE);
        previousPage.setVisible(pages > 1);
        nextPage.setVisible(pages > 1);
        previousPage.setEnabled(page > 0);
        nextPage.setEnabled(page + 1 < pages);
        pageInfo.setText(pages > 1 ? (page + 1) + " / " + pages : "");
        showText(requestText, bodyText.substring(pageOffset(page), pageOffset(page + 1)));
    }

    private int pageOffset(int page) {
        int offset = Math.min(page * PAGE_SIZE, bodyText.length());
        if (offset > 0 && offset < bodyText.length() && Character.isLowSurrogate(bodyText.charAt(offset))) offset--;
        return offset;
    }

    private static String prettyBody(String raw) {
        try {
            return JSON.toJson(preview(JsonParser.parseString(raw)));
        } catch (JsonParseException ignored) {
            return raw;
        }
    }

    private static String prettyResponseBody(String raw) {
        if (raw.startsWith("data:") || raw.startsWith("event:") || raw.startsWith(":")) {
            for (var line : raw.lines().toList().reversed()) {
                if (!line.startsWith("data:") || !line.contains("\"response.")) continue;
                try {
                    if (!(JsonParser.parseString(line.substring(5).strip()) instanceof JsonObject event)) continue;
                    var type = string(event, "type");
                    if (!List.of("response.completed", "response.failed", "response.incomplete", "response.cancelled")
                            .contains(type)) continue;
                    var response = object(event, "response");
                    if (response != null) return JSON.toJson(preview(response));
                } catch (JsonParseException ignored) {
                    // Raw formatting still shows the captured event stream.
                }
            }
            return raw;
        }
        return prettyBody(raw);
    }

    private static JsonElement preview(JsonElement value) {
        if (value instanceof JsonObject object) {
            for (var entry : object.entrySet()) entry.setValue(preview(entry.getValue()));
        } else if (value instanceof JsonArray array) {
            for (int i = 0; i < array.size(); i++) array.set(i, preview(array.get(i)));
        } else if (value instanceof JsonPrimitive primitive && primitive.isString()) {
            var text = primitive.getAsString();
            if (text.length() > PAGE_SIZE) {
                return new JsonPrimitive(text.substring(0, 256) + "… ["
                        + tr("%d characters, select Raw formatting for full text").formatted(text.length()) + "]");
            }
        }
        return value;
    }

    private static void describeBody(JsonObject details, String raw) {
        if (raw.length() > 2_000_000) return;
        try {
            if (!(JsonParser.parseString(raw) instanceof JsonObject request)) return;
            var nested = object(request, "request");
            if (nested != null) request = nested;
            var instructions = string(request, "instructions");
            if (instructions.isEmpty()) instructions = string(request, "base_instructions");
            details.addProperty("instructionsCharacters", instructions.length());
            var input = array(request, "input");
            var tools = array(request, "tools");
            details.addProperty("inputItems", input.size());
            details.addProperty("tools", tools.size());
            var previous = string(request, "previous_response_id");
            if (!previous.isBlank()) details.addProperty("previousResponseId", previous);

            var fieldBytes = new JsonObject();
            for (var field : request.entrySet()) {
                fieldBytes.addProperty(field.getKey(), jsonBytes(field.getValue()));
            }
            var inputBytes = new JsonObject();
            var contextBytes = new JsonObject();
            for (var item : input) {
                var kind = "unknown";
                if (item instanceof JsonObject data) {
                    var role = string(data, "role");
                    var type = string(data, "type");
                    if (!role.isBlank()) kind = role;
                    else if (!type.isBlank()) kind = type;
                    var message = data.get("content");
                    if (message instanceof JsonArray parts) {
                        for (var part : parts) {
                            if (part instanceof JsonObject content) {
                                addJsonBytes(contextBytes,
                                        contextSection(string(content, "text"), string(content, "type"), kind), part);
                            }
                        }
                    } else if (message instanceof JsonPrimitive content && content.isString()) {
                        addJsonBytes(contextBytes, contextSection(content.getAsString(), "text", kind), message);
                    }
                }
                addJsonBytes(inputBytes, kind, item);
            }
            var toolSchemas = new JsonArray();
            for (var tool : tools) {
                if (tool instanceof JsonObject data) toolSchemas.add(describeToolSchema(data));
            }
            var breakdown = new JsonObject();
            breakdown.addProperty("capturedBodyBytes", raw.getBytes(StandardCharsets.UTF_8).length);
            breakdown.add("compactJsonValueBytesByField", fieldBytes);
            breakdown.add("compactJsonItemBytesByInputKind", inputBytes);
            breakdown.add("compactJsonPartBytesByContextSection", contextBytes);
            breakdown.add("toolSchemas", toolSchemas);
            details.add("requestBreakdown", breakdown);
        } catch (JsonParseException ignored) {
            // Some supported transports retain a body that is not JSON.
        }
    }

    private static int jsonBytes(JsonElement value) {
        return COMPACT_JSON.toJson(value).getBytes(StandardCharsets.UTF_8).length;
    }

    private static void addJsonBytes(JsonObject totals, String name, JsonElement value) {
        var previous = totals.get(name);
        totals.addProperty(name, jsonBytes(value) + (previous == null ? 0 : previous.getAsInt()));
    }

    private static String contextSection(String text, String type, String role) {
        var start = text.stripLeading();
        if (start.startsWith("<skills_instructions>")) return "skills";
        if (start.startsWith("<permissions instructions>")) return "permissions";
        if (start.startsWith("<environment_context>")) return "environment";
        if (start.startsWith("# AGENTS.md instructions") || start.startsWith("<agents_md>") ||
                start.startsWith("<user_instructions>")) return "project";
        if (start.startsWith("<multi_agent") || start.startsWith("<collaboration_mode>")) return "collaboration";
        if (start.startsWith("<plugins_instructions>") || start.startsWith("<apps_instructions>")) return "plugins";
        if ("input_image".equals(type) || "input_file".equals(type) || "input_audio".equals(type)) return "attachments";
        return role;
    }

    private static JsonObject describeToolSchema(JsonObject tool) {
        var result = new JsonObject();
        var type = string(tool, "type");
        var function = object(tool, "function");
        var name = string(function == null ? tool : function, "name");
        if (name.isBlank()) name = string(tool, "namespace");
        if (!type.isBlank()) result.addProperty("type", type);
        if (!name.isBlank()) result.addProperty("name", name);
        result.addProperty("compactJsonBytes", jsonBytes(tool));
        var members = new JsonArray();
        for (var member : array(tool, "tools")) {
            if (member instanceof JsonObject data) members.add(describeToolSchema(data));
        }
        if (!members.isEmpty()) result.add("tools", members);
        return result;
    }

    private CompletableFuture<JsonObject> rpc(String method, JsonObject params, JBLabel status, Consumer<JsonObject> success) {
        if (chat == null) return CompletableFuture.completedFuture(new JsonObject());
        var result = chat.settingsRequest(method, params);
        result.whenComplete((data, failure) -> SwingUtilities.invokeLater(() -> {
            if (popup == null || popup.isDisposed()) return;
            if (failure == null) {
                success.accept(data);
            } else {
                var cause = failure.getCause() == null ? failure : failure.getCause();
                message(status, cause.getMessage() == null ? "Codex request failed." : cause.getMessage());
            }
        }));
        return result;
    }

    private static boolean bool(JsonObject data, String key) {
        return data != null && data.has(key) && !data.get(key).isJsonNull() && data.get(key).getAsBoolean();
    }

    private static JBTextArea textArea() {
        var area = new JBTextArea();
        area.setEditable(false);
        area.setFont(new Font(Font.MONOSPACED, Font.PLAIN, area.getFont().getSize()));
        return area;
    }

    private static void showText(JBTextArea area, String value) {
        area.setText(value);
        area.setCaretPosition(0);
    }

    private static JBLabel label(String text) {
        var label = new JBLabel(text);
        label.putClientProperty("html.disable", true);
        return label;
    }

    private static JPanel row(JComponent... elements) {
        var row = new JPanel(new FlowLayout(FlowLayout.LEADING, JBUI.scale(6), JBUI.scale(2)));
        for (var element : elements) row.add(element);
        return row;
    }

    private static JPanel panel(JComponent north, JComponent center, JComponent south) {
        var panel = new JPanel(new BorderLayout(0, JBUI.scale(6)));
        panel.setBorder(JBUI.Borders.empty(8));
        panel.add(north, BorderLayout.NORTH);
        panel.add(center, BorderLayout.CENTER);
        if (south != null) panel.add(south, BorderLayout.SOUTH);
        return panel;
    }
}
