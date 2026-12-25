package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import com.intellij.icons.AllIcons;
import com.intellij.ide.ActivityTracker;
import com.intellij.ide.IdeEventQueue;
import com.intellij.ide.PasteProvider;
import com.intellij.ide.util.PropertiesComponent;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionManager;
import com.intellij.openapi.actionSystem.ActionToolbar;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.DataContext;
import com.intellij.openapi.actionSystem.DataSink;
import com.intellij.openapi.actionSystem.DefaultActionGroup;
import com.intellij.openapi.actionSystem.PlatformDataKeys;
import com.intellij.openapi.actionSystem.UiDataProvider;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.fileChooser.FileChooser;
import com.intellij.openapi.fileChooser.FileChooserDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.progress.EmptyProgressIndicator;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.ProgressManager;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.ui.DocumentAdapter;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBPasswordField;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.concurrency.AppExecutorUtil;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.WrapLayout;

import javax.swing.AbstractAction;
import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.JFrame;
import javax.swing.JWindow;
import javax.swing.Timer;
import javax.swing.JScrollPane;
import javax.swing.KeyStroke;
import javax.swing.SwingConstants;
import javax.swing.SwingUtilities;
import javax.swing.TransferHandler;
import javax.swing.event.DocumentEvent;
import javax.swing.text.DefaultEditorKit;
import javax.swing.text.JTextComponent;
import java.awt.AWTEvent;
import java.awt.BorderLayout;
import java.awt.BasicStroke;
import java.awt.Component;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagLayout;
import java.awt.RenderingHints;
import java.awt.Rectangle;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.Toolkit;
import java.awt.datatransfer.Clipboard;
import java.awt.event.ActionEvent;
import java.awt.event.ComponentAdapter;
import java.awt.event.ComponentEvent;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.geom.Path2D;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;
import java.util.function.Predicate;

import static io.github.prapeller.codexacp.AcpSession.array;
import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

final class AcpChat implements Disposable, AcpSession.Client {
    private static final Logger LOG = Logger.getInstance(AcpChat.class);
    private static final String PREFERRED_MODEL = "codexAcp.plugin.model";
    private static final String PREFERRED_MODE = "codexAcp.plugin.mode";
    private static final String PREFERRED_PROVIDER = "codexAcp.plugin.provider";
    private static final String FAST_MODE = "fast-mode";
    private static final String ULTRAFAST_MODE = "ultrafast-mode";
    private static final String NORMAL_SPEED = "normal";
    private static final Icon SEND_ICON = new SendIcon();
    private static final int MIN_TRANSCRIPT_HEIGHT = 48;
    private static final long RECONNECT_IDLE_MS = TimeUnit.MINUTES.toMillis(15);
    private static final int FIRST_RESPONSE_WARNING_SECONDS = 45;
    private static final String VIDEO_SIGN_IN_NOTICE = ChatGptDictation.VIDEO_AUDIO_HINT
            + " Open an OpenAI chat and choose Status → Sign In. "
            + "Turn off Microphone to send a recording without audio or a ChatGPT sign-in.";

    private final Project project;
    private final Path directory;
    private Path sourceDirectory;
    private final String projectId;
    private final Provider provider;
    private final boolean openedSavedChat;
    private final Consumer<Provider> providerChanged;
    private final Consumer<String> titleChanged;
    private final Predicate<AcpChat> reconnectContext;
    private final AcpApproval approvals;
    private final AcpTranscript transcript;
    private final AcpSlashCommands slashCommands;
    private final Runnable openCli;
    private final JPanel root = new JPanel(new BorderLayout());
    private final PromptField prompt;
    private final JBLabel status = new JBLabel();
    private final EnumMap<Setting, JButton> selectors = new EnumMap<>(Setting.class);
    private final Map<String, Selection> selections = new HashMap<>();
    private final ActionToolbar sendToolbar;
    private final JButton attach = iconButton(AllIcons.General.Add, "Attach files");
    private final JButton screenshot = iconButton(new ScreenshotIcon(), "Take screenshot");
    private final JButton screencast = iconButton(new ScreenshotIcon(true), "Record screen area");
    private final JButton stopRecording = new JButton("Stop recording");
    private final JButton cancelVideo = new JButton("Cancel");
    private AcpScreenshotEditor screenshotEditor;
    private boolean capturingScreenshot;
    private boolean installingVideoTools;
    private EmptyProgressIndicator videoPreparation;
    private Recording recording;

    private static final class Recording {
        final EmptyProgressIndicator progress = new EmptyProgressIndicator();
        volatile boolean stop;
        volatile long started;
        JFrame controller;
        final List<JWindow> outline = new ArrayList<>();
        Timer timer;
    }
    private final JButton providerSelector;
    private final JButton contextOffer = new JButton();
    private JsonArray authMethods = new JsonArray();
    private volatile AcpSession connection;
    private boolean recordingAtLaunch;
    private volatile String sessionId;
    private volatile boolean disposed;
    private volatile boolean writer;
    private PromptTurn promptTurn;
    private long lastPromptFinished;
    private final Timer progressTimer = new Timer(1000, event -> updateWorkingIndicator());
    private AcpContextSettings.Profile contextProfile;
    private AcpContextSettings.Capability requestedCapability;
    private boolean oneTurnContextUsed;
    private boolean busy;
    private boolean prompting;
    private boolean opened;
    private boolean accountPromptShown;
    private boolean signInRequired;
    private String lastSessionFailureId = "";
    private String title = "";

    private record Choice(String value, String label) {
        @Override public String toString() { return label; }
    }

    private static final class PromptTurn {
        private final StringBuilder assistantTail = new StringBuilder();
        private final long started = System.nanoTime();
        private volatile long sentAt;
        private volatile boolean cancelled;
        private volatile boolean finished;
        private String retryCursor = "";
        private boolean retryRequested;
        private String activity = "";

        boolean waitingTooLong() {
            return sentAt != 0 && activity.isEmpty() && !cancelled && !finished &&
                    System.nanoTime() - sentAt >= TimeUnit.SECONDS.toNanos(FIRST_RESPONSE_WARNING_SECONDS);
        }
    }

    private record Selection(List<Choice> choices, String current, boolean booleanValue) {
        Choice selected() {
            return choices.stream().filter(choice -> choice.value().equals(current)).findFirst().orElse(null);
        }
    }

    enum Provider {
        CODEX("openai", "OpenAI"),
        OLLAMA("ollama", "Ollama");

        private final String id;
        private final String label;

        Provider(String id, String label) {
            this.id = id;
            this.label = label;
        }

        static Provider fromId(String id) { return OLLAMA.id.equals(id) ? OLLAMA : CODEX; }
        static Provider preferred() { return fromId(PropertiesComponent.getInstance().getValue(PREFERRED_PROVIDER)); }
        String id() { return id; }
        void remember() { PropertiesComponent.getInstance().setValue(PREFERRED_PROVIDER, id); }
        String modelPreference() { return this == CODEX ? PREFERRED_MODEL : PREFERRED_MODEL + "." + id; }
        @Override public String toString() { return label; }
    }

    private enum Setting {
        MODEL("model", "Model"),
        REASONING("reasoning_effort", "Reasoning"),
        MODE("mode", "Mode"),
        COLLABORATION("collaboration_mode", "Collaboration"),
        SPEED("speed", "Speed");

        private final String id;
        private final String label;

        Setting(String id, String label) {
            this.id = id;
            this.label = label;
        }
    }

    AcpChat(Project project, Path directory, String savedId, String projectId, Provider provider,
            Consumer<Provider> providerChanged, Consumer<String> titleChanged, Runnable openCli,
            Predicate<AcpChat> reconnectContext) {
        this.project = project;
        this.directory = directory;
        sourceDirectory = directory;
        this.sessionId = savedId;
        this.openedSavedChat = !savedId.isBlank();
        this.projectId = projectId;
        this.provider = provider;
        this.providerChanged = providerChanged;
        this.titleChanged = titleChanged;
        this.openCli = openCli;
        this.reconnectContext = reconnectContext;
        prompt = new PromptField(project, directory);
        slashCommands = new AcpSlashCommands(prompt);
        transcript = new AcpTranscript(project, directory, () -> sourceDirectory, this::rewind, this::restoreChanges,
                this::retryWaitingPrompt);
        approvals = new AcpApproval(project, root, () -> sourceDirectory, transcript::reviewDiff);
        root.setBorder(JBUI.Borders.empty(5));
        root.setBackground(AcpTranscript.CHAT_BACKGROUND);
        prompt.setBorder(JBUI.Borders.empty(4, 5));
        prompt.getAccessibleContext().setAccessibleName("Message to Codex");
        status.putClientProperty("html.disable", true);
        status.setFont(JBUI.Fonts.smallFont());
        status.setBorder(JBUI.Borders.empty(2, 4));

        var actions = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(3), 0));
        actions.setOpaque(false);
        actions.add(CodexDictation.install(project, prompt, this));
        sendToolbar = ActionManager.getInstance().createActionToolbar("CodexAcpPlugin.Send",
                new DefaultActionGroup(new SendAction()), true);
        sendToolbar.setTargetComponent(prompt);
        sendToolbar.setMinimumButtonSize(JBUI.size(28, 28));
        var sendComponent = sendToolbar.getComponent();
        sendComponent.setOpaque(false);
        sendComponent.setBorder(JBUI.Borders.empty());
        actions.add(sendComponent);

        var options = new JPanel(new WrapLayout(FlowLayout.LEADING, JBUI.scale(2), JBUI.scale(2)));
        options.setOpaque(false);
        options.add(attach);
        options.add(screenshot);
        options.add(screencast);
        options.add(stopRecording);
        options.add(cancelVideo);
        stopRecording.setVisible(false);
        cancelVideo.setVisible(false);
        providerSelector = selectorButton(provider.label, "Provider");
        AcpTooltip.set(providerSelector, "Provider · " + provider.label);
        providerSelector.addActionListener(event -> showProviders());
        options.add(providerSelector);
        contextOffer.setVisible(false);
        contextOffer.addActionListener(event -> applyRequestedCapability());
        options.add(contextOffer);
        for (var setting : Setting.values()) {
            var selector = selectorButton(setting.label, setting.label);
            selector.addActionListener(event -> showChoices(setting));
            selectors.put(setting, selector);
            options.add(selector);
        }
        var footer = new JPanel(new BorderLayout(JBUI.scale(3), 0));
        footer.setOpaque(false);
        footer.add(options, BorderLayout.CENTER);
        footer.add(actions, BorderLayout.EAST);

        var lower = new JPanel(new BorderLayout(0, JBUI.scale(4)));
        lower.setOpaque(false);
        lower.add(footer, BorderLayout.CENTER);
        lower.add(status, BorderLayout.SOUTH);
        var permissionPanel = approvals.component();
        var aboveComposer = new JPanel(new BorderLayout());
        aboveComposer.setOpaque(false);
        aboveComposer.add(permissionPanel, BorderLayout.NORTH);
        aboveComposer.add(slashCommands, BorderLayout.CENTER);
        permissionPanel.addComponentListener(new ComponentAdapter() {
            @Override public void componentShown(ComponentEvent event) {
                updateWorkingIndicator();
            }

            @Override public void componentHidden(ComponentEvent event) {
                updateWorkingIndicator();
            }
        });
        var composer = new JPanel(new BorderLayout(0, JBUI.scale(4))) {
            @Override public Dimension getPreferredSize() {
                var size = super.getPreferredSize();
                var insets = root.getInsets();
                int availableHeight = root.getHeight() - insets.top - insets.bottom;
                availableHeight -= aboveComposer.getPreferredSize().height;
                if (availableHeight > 0) {
                    int limit = Math.max(getMinimumSize().height, availableHeight - JBUI.scale(MIN_TRANSCRIPT_HEIGHT));
                    size.height = Math.min(size.height, limit);
                }
                return size;
            }
        };
        var background = JBColor.namedColor("TextField.background", new JBColor(0xffffff, 0x2b2d30));
        var outline = JBColor.namedColor("Component.borderColor", new JBColor(0xc9ccd1, 0x494b50));
        composer.setBackground(background);
        composer.setBorder(BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(outline),
                JBUI.Borders.empty(4)));
        prompt.setBackground(background);
        var editor = new JBScrollPane(prompt, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED,
                JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        editor.setBorder(JBUI.Borders.empty());
        composer.add(createResizeHandle(composer, editor), BorderLayout.NORTH);
        composer.add(editor, BorderLayout.CENTER);
        composer.add(lower, BorderLayout.SOUTH);
        var bottom = new JPanel(new BorderLayout());
        bottom.setOpaque(false);
        bottom.add(aboveComposer, BorderLayout.NORTH);
        bottom.add(composer, BorderLayout.CENTER);
        root.add(transcript, BorderLayout.CENTER);
        root.add(bottom, BorderLayout.SOUTH);

        prompt.getDocument().addDocumentListener(new DocumentAdapter() {
            @Override protected void textChanged(DocumentEvent event) {
                sendToolbar.updateActionsAsync();
                refreshSlashCommands();
                composer.revalidate();
            }
        });
        prompt.addComponentListener(new ComponentAdapter() {
            private int width;

            @Override public void componentResized(ComponentEvent event) {
                int newWidth = prompt.getWidth();
                if (width != newWidth) {
                    width = newWidth;
                    composer.revalidate();
                }
            }
        });
        prompt.getActionMap().put(DefaultEditorKit.pasteAction, new AbstractAction() {
            @Override public void actionPerformed(ActionEvent event) {
                prompt.paste();
            }
        });
        int pasteModifiers = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        IdeEventQueue.getInstance().addDispatcher((IdeEventQueue.NonLockedEventDispatcher) event ->
                dispatchPromptShortcut(event, pasteModifiers), this);
        prompt.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, 0), "codex.send");
        prompt.getInputMap().put(KeyStroke.getKeyStroke(KeyEvent.VK_ENTER, InputEvent.SHIFT_DOWN_MASK),
                DefaultEditorKit.insertBreakAction);
        prompt.getActionMap().put("codex.send", new AbstractAction() {
            @Override
            public void actionPerformed(ActionEvent event) {
                send();
            }
        });
        attach.addActionListener(event -> chooseAttachments());
        screenshot.addActionListener(event -> openScreenshotEditor(false));
        AcpTooltip.set(screencast, "Record screen area\n" + ChatGptDictation.VIDEO_AUDIO_HINT);
        AcpTooltip.set(stopRecording, "Stop recording\n" + ChatGptDictation.VIDEO_AUDIO_HINT);
        screencast.addActionListener(event -> requestRecordingArea());
        stopRecording.addActionListener(event -> finishRecording(false));
        cancelVideo.addActionListener(event -> {
            if (recording != null) finishRecording(true);
            if (videoPreparation != null) videoPreparation.cancel();
        });
        bindRecordingStop(root);
        updateControls();
    }

    private JPanel createResizeHandle(JPanel composer, JScrollPane editor) {
        var handle = new JPanel(new GridBagLayout());
        handle.setOpaque(false);
        handle.setPreferredSize(JBUI.size(32, 8));
        handle.setCursor(Cursor.getPredefinedCursor(Cursor.N_RESIZE_CURSOR));
        AcpTooltip.set(handle, "Drag to resize the message field");
        var line = new JPanel();
        line.setPreferredSize(JBUI.size(28, 2));
        line.setBackground(JBColor.namedColor("Label.disabledForeground", JBColor.GRAY));
        handle.add(line);

        var drag = new MouseAdapter() {
            private int startY;
            private int startHeight;
            private int maxHeight;

            @Override public void mousePressed(MouseEvent event) {
                if (SwingUtilities.isLeftMouseButton(event)) {
                    startY = event.getYOnScreen();
                    startHeight = editor.getHeight();
                    maxHeight = startHeight + Math.max(0, transcript.getHeight() - JBUI.scale(MIN_TRANSCRIPT_HEIGHT));
                }
            }

            @Override public void mouseDragged(MouseEvent event) {
                if ((event.getModifiersEx() & InputEvent.BUTTON1_DOWN_MASK) != 0) {
                    prompt.manualHeight = Math.clamp(startHeight + startY - event.getYOnScreen(), 0, maxHeight);
                    composer.revalidate();
                }
            }
        };
        handle.addMouseListener(drag);
        handle.addMouseMotionListener(drag);
        return handle;
    }

    private static JButton iconButton(Icon icon, String label) {
        var button = new JButton(icon);
        button.setMargin(JBUI.emptyInsets());
        var size = JBUI.size(25, 25);
        button.setMinimumSize(size);
        button.setPreferredSize(size);
        button.setRequestFocusEnabled(false);
        AcpTooltip.set(button, label);
        button.getAccessibleContext().setAccessibleName(label);
        return button;
    }

    private static JButton selectorButton(String text, String label) {
        var button = new JButton(text, AllIcons.General.ArrowDownSmall) {
            @Override public Dimension getPreferredSize() {
                var insets = getInsets();
                var metrics = getFontMetrics(getFont());
                var arrow = getIcon();
                int width = insets.left + metrics.stringWidth(getText()) + getIconTextGap()
                        + arrow.getIconWidth() + insets.right;
                int contentHeight = Math.max(metrics.getHeight(), arrow.getIconHeight());
                int height = Math.max(JBUI.scale(19), insets.top + contentHeight + insets.bottom);
                return new Dimension(width, height);
            }

            @Override public Dimension getMinimumSize() {
                return getPreferredSize();
            }
        };
        button.setHorizontalTextPosition(SwingConstants.LEADING);
        button.setIconTextGap(JBUI.scale(2));
        button.setMargin(JBUI.emptyInsets());
        button.setBorder(BorderFactory.createCompoundBorder(
                BorderFactory.createLineBorder(new JBColor(0xc0cad8, 0x555c69), JBUI.scale(1)), JBUI.Borders.empty(0, 3, 0, 1)));
        button.setBackground(new JBColor(0xf1f4f8, 0x353942));
        button.setContentAreaFilled(false);
        button.setOpaque(true);
        button.setFont(JBUI.Fonts.smallFont());
        button.putClientProperty("html.disable", true);
        button.getAccessibleContext().setAccessibleName(label);
        return button;
    }

    private final class PromptField extends AcpMessagePane implements UiDataProvider {
        private int manualHeight;
        private final PasteProvider pasteProvider = new PasteProvider() {
            @Override public ActionUpdateThread getActionUpdateThread() {
                return ActionUpdateThread.EDT;
            }

            @Override public boolean isPastePossible(DataContext context) {
                return isEditable() && isEnabled();
            }

            @Override public boolean isPasteEnabled(DataContext context) {
                return isPastePossible(context);
            }

            @Override public void performPaste(DataContext context) {
                paste();
            }
        };

        PromptField(Project project, Path directory) {
            super(project, directory, "Ask Codex…");
            var textTransfer = getTransferHandler();
            setTransferHandler(new TransferHandler() {
                @Override public boolean canImport(TransferSupport support) {
                    if (canDropAttachments(support)) {
                        support.setDropAction(COPY);
                        return true;
                    }
                    return textTransfer.canImport(support);
                }

                @Override public boolean importData(TransferSupport support) {
                    if (canDropAttachments(support)) {
                        try {
                            var attachments = AcpAttachment.fromTransferable(support.getTransferable());
                            if (attachments.stream().anyMatch(attachment -> switch (attachment) {
                                case AcpAttachment.ImageAttachment image -> true;
                                case AcpAttachment.LocalFile file -> AcpVideo.isMp4(file.name()) || file.isImage();
                                case AcpAttachment.LinkedResource link -> false;
                            })) {
                                var location = (JTextComponent.DropLocation) support.getDropLocation();
                                setCaretPosition(location.getIndex());
                                insertAttachments(attachments);
                                requestFocusInWindow();
                                return true;
                            }
                        } catch (IOException failure) {
                            LOG.debug("Could not read dropped Codex attachments", failure);
                        }
                    }
                    return textTransfer.importData(support);
                }

                @Override public int getSourceActions(JComponent component) {
                    return textTransfer.getSourceActions(component);
                }

                @Override public void exportToClipboard(JComponent component, Clipboard clipboard, int action) {
                    textTransfer.exportToClipboard(component, clipboard, action);
                }
            });
        }

        private boolean canDropAttachments(TransferHandler.TransferSupport support) {
            return isEditable() && isEnabled() && support.isDrop()
                    && (support.getSourceDropActions() & TransferHandler.COPY) != 0
                    && AcpAttachment.hasAttachmentFlavor(support.getDataFlavors());
        }

        @Override public Dimension getPreferredScrollableViewportSize() {
            var size = super.getPreferredScrollableViewportSize();
            int previousHeight = size.height;
            int autoHeight = Math.clamp(getPreferredSize().height, previousHeight * 2, previousHeight * 3);
            size.height = Math.max(autoHeight, manualHeight);
            return size;
        }

        @Override public void paste() {
            if (isEditable() && isEnabled() && !pasteAttachments()) {
                super.paste();
            }
        }

        @Override public void uiDataSnapshot(DataSink sink) {
            sink.set(PlatformDataKeys.PASTE_PROVIDER, pasteProvider);
        }
    }

    private final class SendAction extends DumbAwareAction {
        SendAction() {
            super("Send message", null, SEND_ICON);
        }

        @Override public ActionUpdateThread getActionUpdateThread() {
            return ActionUpdateThread.EDT;
        }

        @Override public void update(AnActionEvent event) {
            var presentation = event.getPresentation();
            presentation.setText(prompting ? "Stop response" : "Send message");
            presentation.setIcon(prompting ? AllIcons.Run.Stop : SEND_ICON);
            boolean hasMessage = !prompt.message().isEmpty();
            presentation.setEnabled(prompting ? promptTurn != null && !promptTurn.cancelled
                    : opened && !busy && recording == null && !installingVideoTools
                    && !signInRequired && !oneTurnContextUsed && hasMessage);
        }

        @Override public void actionPerformed(AnActionEvent event) {
            if (prompting) {
                stopPrompt();
            } else {
                send();
            }
        }
    }

    private static final class SendIcon implements Icon {
        @Override public int getIconWidth() { return JBUI.scale(16); }

        @Override public int getIconHeight() { return JBUI.scale(16); }

        @Override public void paintIcon(Component component, Graphics graphics, int x, int y) {
            var painter = (Graphics2D) graphics.create();
            try {
                painter.translate(x, y);
                painter.scale(getIconWidth() / 16.0, getIconHeight() / 16.0);
                painter.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                painter.setColor(JBColor.namedColor("Actions.Grey", new JBColor(0x6c707e, 0xced0d6)));
                painter.setStroke(new BasicStroke(1.15f, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND));
                var plane = new Path2D.Double();
                plane.moveTo(2.5, 2.5);
                plane.lineTo(13.5, 8);
                plane.lineTo(2.5, 13.5);
                plane.lineTo(4.5, 8);
                plane.closePath();
                plane.moveTo(4.5, 8);
                plane.lineTo(9, 8);
                painter.draw(plane);
            } finally {
                painter.dispose();
            }
        }
    }

    JComponent component() { return root; }
    String sessionId() { return sessionId; }
    String projectId() { return projectId; }
    Provider provider() { return provider; }
    boolean hasConversation() { return promptTurn != null || openedSavedChat; }
    String title() { return title; }
    Path settingsDirectory() { return sourceDirectory; }
    AcpMessage draft() { return prompt.message(); }
    void setDraft(AcpMessage draft) { prompt.setMessage(draft); }
    void focusPrompt() { prompt.requestFocusInWindow(); }
    void setSourceDirectory(Path directory) { sourceDirectory = directory == null ? this.directory : directory; }
    boolean isIdle() { return opened && !busy; }
    boolean canOpenCli() {
        return openCli != null && isIdle() && !signInRequired && !sessionId.isBlank()
                && (contextProfile == null || !contextProfile.oneTurn());
    }

    Long inputTokenWarning() {
        if (contextProfile == null) return null;
        var warning = contextProfile.values().get("warnAt");
        return warning instanceof JsonPrimitive value && value.isNumber() ? value.getAsLong() : null;
    }
    boolean isReadOnlyMode() { return "read-only".equals(selectedMode()); }

    CompletableFuture<JsonObject> settingsRequest(String method, JsonObject params) {
        var active = connection;
        if (active == null || disposed) {
            return CompletableFuture.failedFuture(new IOException("The chat is not connected."));
        }
        return active.request(method, params).orTimeout(30, TimeUnit.SECONDS);
    }

    void applyRuntimePreferences(AcpSettingsPopup.Preferences preferences) {
        if (connection != null && !disposed) {
            settingsRequest("_codex_acp/settings_write", preferences.toJson())
                    .exceptionally(failure -> {
                        LOG.debug("Could not update Codex ACP preferences", failure);
                        return null;
                    });
        }
    }

    JsonObject settingsSummary() {
        var result = object("provider", provider.id(), "cwd", sourceDirectory.toString(), "sessionId", sessionId);
        var options = new JsonArray();
        for (var setting : Setting.values()) {
            var selection = selectionFor(setting);
            if (selection == null) continue;
            var option = object("id", setting.id, "label", setting.label, "current", selection.current());
            var choices = new JsonArray();
            for (var choice : selection.choices()) choices.add(object("value", choice.value(), "label", choice.label()));
            option.add("choices", choices);
            options.add(option);
        }
        result.add("options", options);
        return result;
    }

    boolean needsRecordingReconnect(AcpSettingsPopup.Preferences preferences) {
        return provider == Provider.CODEX && recordingAtLaunch != preferences.capture();
    }

    List<String> cliConfig() {
        if (provider != Provider.OLLAMA) {
            return List.of();
        }
        var config = new ArrayList<>(List.of("-c", "model_provider=\"ollama\"", "-c", "model_reasoning_effort=\"none\""));
        var model = selections.get(Setting.MODEL.id);
        if (model != null && !model.current().isBlank()) {
            config.addAll(List.of("-c", "model=" + new JsonPrimitive(model.current())));
        }
        return config;
    }

    CompletableFuture<String> prepareConnectionHandoff(String statusMessage) {
        prompt.setEditable(false);
        setBusy(true, statusMessage);
        var id = sessionId;
        var active = connection;
        return isSavedCliSession(id).thenCompose(saved -> {
            if (!saved) {
                return CompletableFuture.completedFuture("");
            }
            if (!writer) {
                return CompletableFuture.completedFuture(id);
            }
            return active.request("session/close", object("sessionId", id)).orTimeout(30, TimeUnit.SECONDS)
                    .thenApply(result -> {
                        writer = false;
                        return id;
                    });
        });
    }

    CompletableFuture<Boolean> isSavedCliSession(String id) {
        var active = connection;
        if (active == null) {
            return CompletableFuture.failedFuture(new IOException("Codex is not connected."));
        }
        return active.request("_codex_acp/cli_session_saved", object("sessionId", id)).orTimeout(30, TimeUnit.SECONDS)
                .thenApply(result -> result.has("saved") && result.get("saved").getAsBoolean());
    }

    void returnFromCli(AcpMessage draft) {
        setDraft(draft);
        prompt.setEditable(true);
        setBusy(false, "");
    }

    void connectionHandoffFailed(Throwable failure) {
        prompt.setEditable(true);
        report(failure);
        prompt.requestFocusInWindow();
    }

    void open() {
        setBusy(true, "Connecting to Codex…");
        var environment = new java.util.HashMap<String, String>();
        var preferences = AcpSettingsPopup.Preferences.load();
        recordingAtLaunch = preferences.capture();
        preferences.addEnvironment(environment);
        contextProfile = AcpContextSettings.open(project, provider, sessionId);
        contextProfile.addEnvironment(environment);
        AcpContextSettings.addPendingUpdate(environment, provider, sessionId);
        if (projectId != null) {
            environment.put("CODEX_ACP_PROJECT_ID", projectId);
            environment.put("CODEX_ACP_PROJECT_CWD", directory.toString());
        }
        var settings = PropertiesComponent.getInstance();
        if (provider == Provider.OLLAMA) {
            environment.put("MODEL_PROVIDER", provider.id);
            environment.put("CODEX_ACP_JETBRAINS_OLLAMA", "1");
        }
        environment.put("CODEX_ACP_PREFERRED_MODEL", settings.getValue(provider.modelPreference(), ""));
        environment.put("CODEX_ACP_PREFERRED_MODE", sessionId.isBlank() ? settings.getValue(PREFERRED_MODE, "") : "");
        CompletableFuture.supplyAsync(() -> {
            try {
                var launch = ManagedAgentRuntime.getInstance().current();
                var created = new AcpSession(launch, directory, Map.copyOf(environment), this);
                connection = created;
                if (disposed) {
                    created.close();
                }
                return created;
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, AppExecutorUtil.getAppExecutorService()).thenCompose(AcpSession::initialize)
                .orTimeout(30, TimeUnit.SECONDS).whenComplete((result, failure) -> onEdt(() -> {
                    if (failure != null) {
                        report(failure);
                        return;
                    }
                    authMethods = array(result, "authMethods");
                    openSession();
                }));
    }

    private void openSession() {
        setBusy(true, sessionId.isBlank() ? "Opening Codex session…" : "Loading saved conversation…");
        var active = connection;
        if (sessionId.isBlank()) {
            active.request("session/new", sessionParams()).orTimeout(90, TimeUnit.SECONDS)
                    .whenComplete((result, failure) -> onEdt(() -> finishOpening(result, failure, true)));
        } else {
            active.request("_session/read", sessionParams())
                    .thenCompose(result -> active.request("session/options", sessionParams()))
                    .whenComplete((result, failure) -> onEdt(() -> finishOpening(result, failure, false)));
        }
    }

    private void finishOpening(JsonObject result, Throwable failure, boolean created) {
        if (failure != null) {
            report(failure);
            return;
        }
        if (created) {
            sessionId = string(result, "sessionId");
            if (sessionId.isBlank()) {
                report(new IOException("Codex did not return a session ID."));
                return;
            }
            writer = true;
        }
        transcript.historyLoaded();
        opened = true;
        var metadata = object(result, "_meta");
        if (metadata != null && metadata.has("codexAcpCommands")) {
            slashCommands.setCommands(array(metadata, "codexAcpCommands"));
        }
        showConfig(result);
        if (selections.isEmpty()) {
            connection.request("session/options", sessionParams()).whenComplete((options, error) -> onEdt(() -> {
                if (error == null) {
                    showConfig(options);
                }
            }));
        }
        setBusy(false, "");
        if (contextProfile != null && contextProfile.oneTurn()) {
            var continuation = new AcpMessage(java.util.List.of(new AcpMessage.Text(
                    "Continue my preceding request with the approved capability.")));
            var draft = draft();
            sendPrepared(continuation, continuation, CompletableFuture.completedFuture(continuation.content()));
            setDraft(draft);
        }
    }

    private JsonObject sessionParams() {
        var params = object("cwd", directory.toString());
        params.add("mcpServers", new JsonArray());
        if (!sessionId.isBlank()) {
            params.addProperty("sessionId", sessionId);
        }
        return params;
    }

    private CompletableFuture<JsonObject> writeSession(String mode) {
        var active = connection;
        if (writer) {
            return CompletableFuture.completedFuture(new JsonObject());
        }
        var params = sessionParams();
        if (!mode.isBlank()) {
            var options = new JsonArray();
            options.add(object("configId", Setting.MODE.id, "value", mode));
            params.add("configOptions", options);
        }
        return active.request("session/resume", params).thenApply(result -> {
            onEdt(() -> {
                if (provider == Provider.CODEX) AcpContextSettings.instructionsApplied(sessionId);
                writer = true;
                showConfig(result);
            });
            return result;
        });
    }

    private void send() {
        if (busy || recording != null || installingVideoTools || !opened || signInRequired || oneTurnContextUsed) {
            return;
        }
        if (canOpenCli() && "/cli".equals(prompt.getText().strip())) {
            openCli.run();
            return;
        }
        var current = prompt.message();
        if (current.isEmpty()) {
            return;
        }
        if (provider == Provider.OLLAMA && contextProfile != null &&
                !contextProfile.values().get("attachments").getAsBoolean() &&
                current.parts().stream().anyMatch(AcpMessage.Attachment.class::isInstance)) {
            transcript.systemMessage("Attachments are off for this chat. Remove them or change Context settings.");
            return;
        }
        long videos = current.parts().stream().filter(part -> part instanceof AcpMessage.Attachment attachment
                && attachment.value() instanceof AcpAttachment.LocalFile file && AcpVideo.isMp4(file.name())).count();
        if (videos > 0) {
            if (videos > 1) {
                transcript.systemMessage("Attach one MP4 per message for video analysis.");
            } else {
                withVideoTools(() -> {
                    if (!busy && opened && !signInRequired && !oneTurnContextUsed && prompt.message().equals(current)) {
                        prepareVideo(current);
                    }
                });
            }
            return;
        }
        sendPrepared(current, current, CompletableFuture.supplyAsync(current::content, AppExecutorUtil.getAppExecutorService()));
    }

    private void prepareVideo(AcpMessage current) {
        var progress = new EmptyProgressIndicator();
        videoPreparation = progress;
        prompt.setEditable(false);
        setBusy(true, "Preparing video for Codex…");
        CompletableFuture.supplyAsync(() -> {
            try {
                return AcpVideo.prepare(current, directory, progress);
            } catch (IOException | InterruptedException failure) {
                throw new CompletionException(failure);
            }
        }, AppExecutorUtil.getAppExecutorService()).whenComplete((content, failure) -> onEdt(() -> {
            videoPreparation = null;
            prompt.setEditable(true);
            if (progress.isCanceled()) {
                setBusy(false, "Video preparation cancelled.");
            } else if (failure != null) {
                var cause = failure instanceof CompletionException wrapped ? wrapped.getCause() : failure;
                setBusy(false, cause instanceof ChatGptDictation.SignInRequiredException
                        ? "Sign in to ChatGPT to transcribe MP4 audio. Open an OpenAI chat and choose Status → Sign In."
                        : "Could not prepare MP4. " + errorMessage(cause));
            } else {
                sendPrepared(current, content.display(), CompletableFuture.completedFuture(content.prompt()));
            }
        }));
    }

    private void sendPrepared(AcpMessage current, AcpMessage display, CompletableFuture<JsonArray> prepared) {
        if (provider == Provider.CODEX && writer && lastPromptFinished != 0 &&
                System.currentTimeMillis() - lastPromptFinished >= RECONNECT_IDLE_MS) {
            // Refresh before sending anything. Keep the original draft in place if setup fails.
            prompt.setEditable(false);
            setBusy(true, "Reconnecting after inactivity…");
            settingsRequest("_codex_acp/refresh", object("sessionId", sessionId))
                    .whenComplete((result, failure) -> onEdt(() -> {
                        prompt.setEditable(true);
                        if (failure != null) {
                            report(failure);
                            return;
                        }
                        if (!opened || signInRequired || connection == null) {
                            setBusy(false, "Could not reconnect. Message not sent.");
                            return;
                        }
                        prompt.setMessage(AcpMessage.EMPTY);
                        startPrompt(current, display, prepared);
                    }));
            return;
        }
        prompt.setMessage(AcpMessage.EMPTY);
        startPrompt(current, display, prepared);
    }

    private void startPrompt(AcpMessage current, AcpMessage display, CompletableFuture<JsonArray> prepared) {
        var turn = new PromptTurn();
        promptTurn = turn;
        requestedCapability = null;
        transcript.userPrompt(current, display);
        prompting = true;
        progressTimer.start();
        setBusy(true, "");
        var active = connection;
        var mode = selectedMode();
        prepared
                .thenCompose(content -> writeSession(mode).thenComposeAsync(result -> {
                    synchronized (turn) {
                        if (turn.cancelled) {
                            return CompletableFuture.completedFuture(object("stopReason", "cancelled"));
                        }
                        var params = object("sessionId", sessionId);
                        params.add("prompt", content);
                        var pending = active.request("session/prompt", params);
                        turn.sentAt = System.nanoTime();
                        return pending;
                    }
                }, AppExecutorUtil.getAppExecutorService())).whenComplete((result, failure) -> {
                    synchronized (turn) {
                        turn.finished = true;
                    }
                    onEdt(() -> {
                        progressTimer.stop();
                        prompting = false;
                        if (turn.sentAt != 0) lastPromptFinished = System.currentTimeMillis();
                        var reason = string(result, "stopReason");
                        var sessionFailure = sessionFailure(result);
                        var rewindCursor = string(object(result, "_meta"), "codexAcpRewindCursorId");
                        var heading = turn.cancelled || "cancelled".equals(reason) ? "Stopped"
                                : failure == null && sessionFailure == null ? "Done" : "Interrupted";
                        if ("Done".equals(heading) && contextProfile != null &&
                                contextProfile.values().get("offer").getAsBoolean()) {
                            requestedCapability = AcpContextSettings.requestedCapability(turn.assistantTail.toString());
                        }
                        oneTurnContextUsed = contextProfile != null && contextProfile.oneTurn();
                        transcript.finishTurn(heading, rewindCursor);
                        if (turn.retryRequested && failure == null && sessionFailure == null &&
                                "cancelled".equals(reason) && turn.activity.isEmpty() &&
                                !rewindCursor.isBlank() && rewindCursor.equals(turn.retryCursor) &&
                                opened && !signInRequired && active == connection) {
                            retryInterruptedPrompt(rewindCursor, current, display, prepared);
                            return;
                        }
                        if (failure != null) {
                            report(failure);
                        } else {
                            showSessionFailure(sessionFailure);
                            var notice = switch (reason) {
                                case "end_turn" -> "";
                                case "cancelled" -> turn.retryRequested
                                        ? "Response stopped. Could not safely retry, so nothing was resent."
                                        : "Response stopped.";
                                default -> reason.replace('_', ' ');
                            };
                            setBusy(false, notice);
                        }
                        if (oneTurnContextUsed) {
                            requestedCapability = null;
                            reconnectContext.test(this);
                        } else if (requestedCapability != null) {
                            var capability = requestedCapability;
                            requestedCapability = null;
                            updateControls();
                            AcpContextSettings.showOffer(project, this, capability, root, () -> reconnectContext.test(this));
                        }
                    });
                });
    }

    private void retryWaitingPrompt() {
        var turn = promptTurn;
        if (!prompting || turn == null || !turn.waitingTooLong() || turn.retryCursor.isBlank() ||
                approvals.component().isVisible() || signInRequired) return;
        turn.retryRequested = true;
        stopPrompt();
    }

    private void retryInterruptedPrompt(String cursor, AcpMessage current, AcpMessage display,
                                        CompletableFuture<JsonArray> prepared) {
        setBusy(true, "Reconnecting before retry…");
        // Reverting this one unanswered turn reopens the Codex thread, just like manual rollback.
        // Reuse the exact payload (including prepared media) and leave any new draft untouched.
        connection.request("_codex_acp/retry_rewind", object("sessionId", sessionId, "cursorId", cursor))
                .whenComplete((result, failure) -> onEdt(() -> {
                    if (failure != null) {
                        report(failure);
                    } else if (!result.has("rewound") || !result.get("rewound").getAsBoolean()) {
                        setBusy(false, "Could not rewind the interrupted request. Nothing was resent.");
                    } else {
                        transcript.rewindTo(cursor);
                        startPrompt(current, display, prepared);
                    }
                }));
    }

    private void applyRequestedCapability() {
        if (!isIdle()) return;
        if (oneTurnContextUsed) {
            reconnectContext.test(this);
        } else if (requestedCapability != null &&
                AcpContextSettings.showOffer(project, this, requestedCapability, root, () -> reconnectContext.test(this))) {
            requestedCapability = null;
            updateControls();
        }
    }

    private void stopPrompt() {
        var turn = promptTurn;
        if (turn == null) {
            return;
        }
        turn.cancelled = true;
        approvals.cancelRequests();
        setBusy(true, "Stopping Codex…");
        var active = connection;
        var id = sessionId;
        AppExecutorUtil.getAppExecutorService().execute(() -> {
            synchronized (turn) {
                if (turn.sentAt != 0 && !turn.finished && active != null && !id.isBlank()) {
                    active.notify("session/cancel", object("sessionId", id));
                }
            }
        });
    }

    private void requestRecordingArea() {
        if (provider != Provider.OLLAMA) {
            openScreenshotEditor(true);
            return;
        }
        if (capturingScreenshot || screenshotEditor != null || disposed) return;
        capturingScreenshot = true;
        updateControls();
        recordingTranscriptionNotice().thenAccept(notice -> onEdt(() -> {
            boolean proceed = notice.isEmpty() || Messages.showOkCancelDialog(project, notice,
                    "Screen Recording Audio", "Continue", "Cancel", Messages.getInformationIcon()) == Messages.OK;
            capturingScreenshot = false;
            updateControls();
            if (proceed) openScreenshotEditor(true);
        }));
    }

    private CompletableFuture<String> recordingTranscriptionNotice() {
        return CompletableFuture.runAsync(() -> {
            try {
                ChatGptDictation.connect(directory);
            } catch (IOException failure) {
                throw new CompletionException(failure);
            }
        }, AppExecutorUtil.getAppExecutorService()).handle((ignored, failure) -> {
            if (failure == null) return "";
            if (failure.getCause() instanceof ChatGptDictation.SignInRequiredException) return VIDEO_SIGN_IN_NOTICE;
            return "Could not check the ChatGPT sign-in. " + VIDEO_SIGN_IN_NOTICE;
        });
    }

    private void openScreenshotEditor(boolean video) {
        if (capturingScreenshot || screenshotEditor != null || recording != null || disposed || !prompt.isEditable()) return;
        if (video && !AcpVideoTools.available()) {
            withVideoTools(() -> openScreenshotEditor(true));
            return;
        }
        capturingScreenshot = true;
        updateControls();
        CompletableFuture.supplyAsync(() -> {
            try {
                return AcpScreenshotEditor.capture(video);
            } catch (java.awt.AWTException | java.io.IOException failure) {
                throw new CompletionException(failure);
            }
        }, AppExecutorUtil.getAppExecutorService()).whenComplete((screens, failure) ->
                SwingUtilities.invokeLater(() -> {
                    if (disposed || project.isDisposed()) return;
                    capturingScreenshot = false;
                    updateControls();
                    if (failure != null) {
                        if (video) {
                            transcript.systemMessage("Could not start screen recording. " + errorMessage(failure));
                        } else {
                            reportScreenshotFailure(failure.getCause() == null ? failure : failure.getCause());
                        }
                    } else if (prompt.isEditable()) {
                        showScreenshotEditor(screens, video);
                    }
                }));
    }

    private void withVideoTools(Runnable ready) {
        if (AcpVideoTools.available()) {
            ready.run();
            return;
        }
        if (installingVideoTools) return;
        int megabytes = AcpVideoTools.downloadMegabytes();
        if (megabytes == 0) {
            transcript.systemMessage("Video tools are unavailable for this operating system or architecture.");
            return;
        }
        if (Messages.showYesNoDialog(project,
                "Download FFmpeg and FFprobe for this computer (about " + megabytes + " MB)?\n"
                        + "Codex ACP will reuse the tools for future recordings and MP4 analysis.",
                "Install Video Tools", "Download", "Cancel", Messages.getQuestionIcon()) != Messages.YES) return;
        installingVideoTools = true;
        updateControls();
        ProgressManager.getInstance().run(new Task.Backgroundable(project, "Installing Codex ACP Video Tools", true) {
            @Override public void run(ProgressIndicator indicator) {
                indicator.setIndeterminate(true);
                try {
                    AcpVideoTools.install(indicator);
                } catch (IOException failure) {
                    throw new CompletionException(failure);
                } catch (InterruptedException failure) {
                    Thread.currentThread().interrupt();
                    throw new com.intellij.openapi.progress.ProcessCanceledException();
                }
            }

            @Override public void onSuccess() {
                finishInstallation();
                if (!disposed && !project.isDisposed()) ready.run();
            }

            @Override public void onThrowable(Throwable failure) {
                finishInstallation();
                if (!disposed && !project.isDisposed()) {
                    transcript.systemMessage("Could not install video tools. " + errorMessage(failure));
                }
            }

            @Override public void onCancel() {
                finishInstallation();
            }

            private void finishInstallation() {
                installingVideoTools = false;
                if (!disposed && !project.isDisposed()) updateControls();
            }
        });
    }

    private void showScreenshotEditor(List<AcpScreenshotEditor.Screen> screens, boolean video) {
        try {
            Runnable finished = () -> {
                screenshotEditor = null;
                if (!disposed) SwingUtilities.invokeLater(this::focusPrompt);
            };
            if (video) {
                screenshotEditor = AcpScreenshotEditor.selectRecordingArea(screens, this::startRecording, finished);
                return;
            }
            screenshotEditor = AcpScreenshotEditor.open(screens, image -> {
                if (!prompt.isEditable()) throw new IllegalStateException("The chat draft is unavailable.");
                prompt.insertAttachments(List.of(new AcpAttachment.ImageAttachment(image)));
            }, finished);
        } catch (RuntimeException failure) {
            reportScreenshotFailure(failure);
        }
    }

    private void startRecording(Rectangle region, boolean withMicrophone) {
        if (disposed || project.isDisposed() || recording != null) return;
        var state = new Recording();
        recording = state;
        showRecordingControls(state, region);
        updateControls();
        CompletableFuture.supplyAsync(() -> {
            try (var microphone = withMicrophone ? DictationRecording.openMicrophone() : null) {
                // Allow the desktop compositor to remove the selection overlay before the first frame.
                Thread.sleep(150);
                state.progress.checkCanceled();
                state.started = System.nanoTime();
                return AcpVideo.record(region, microphone, () -> state.stop, state.progress);
            } catch (IOException | java.awt.AWTException | InterruptedException failure) {
                throw new CompletionException(failure);
            }
        }, AppExecutorUtil.getAppExecutorService()).whenComplete((file, failure) -> SwingUtilities.invokeLater(() -> {
            closeRecordingControls(state);
            recording = null;
            if (disposed || project.isDisposed() || state.progress.isCanceled()) {
                if (file != null) com.intellij.openapi.util.io.FileUtil.delete(file.toFile());
                if (!disposed && !project.isDisposed()) updateControls();
                return;
            }
            updateControls();
            if (failure != null) {
                String detail = errorMessage(failure);
                if (withMicrophone && state.started == 0 && Messages.showYesNoDialog(project,
                        detail + "\n\nRecord without a microphone?", "Record Screen",
                        Messages.getQuestionIcon()) == Messages.YES) {
                    startRecording(region, false);
                } else {
                    transcript.systemMessage("Could not record the screen. " + detail);
                }
            } else {
                prompt.insertAttachments(List.of(new AcpAttachment.LocalFile(file)));
                focusPrompt();
                if (withMicrophone && provider == Provider.OLLAMA) {
                    recordingTranscriptionNotice().thenAccept(notice ->
                            onEdt(() -> transcript.systemMessage(notice)));
                }
            }
        }));
    }

    private void showRecordingControls(Recording state, Rectangle region) {
        var panel = new JPanel(new FlowLayout(FlowLayout.CENTER, 6, 4));
        var elapsed = new JBLabel("Starting…");
        var stop = AcpScreenshotEditor.recordingControl(true);
        var cancel = AcpScreenshotEditor.recordingControl(false);
        stop.addActionListener(event -> finishRecording(false));
        cancel.addActionListener(event -> finishRecording(true));
        panel.add(elapsed);
        panel.add(stop);
        panel.add(cancel);
        bindRecordingStop(panel);
        panel.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_ESCAPE, 0), "cancelRecording");
        panel.getActionMap().put("cancelRecording", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent event) {
                finishRecording(true);
            }
        });
        var size = panel.getPreferredSize();
        var screens = Arrays.stream(GraphicsEnvironment.getLocalGraphicsEnvironment().getScreenDevices())
                .map(java.awt.GraphicsDevice::getDefaultConfiguration).toList();
        int right = region.x + region.width;
        int bottom = region.y + region.height;
        showRecordingEdge(state, screens, new Rectangle(region.x, region.y - 2, region.width, 2),
                new Rectangle(region.x, region.y, region.width, 2));
        showRecordingEdge(state, screens, new Rectangle(region.x, bottom, region.width, 2),
                new Rectangle(region.x, bottom - 2, region.width, 2));
        showRecordingEdge(state, screens, new Rectangle(region.x - 2, region.y, 2, region.height),
                new Rectangle(region.x, region.y, 2, region.height));
        showRecordingEdge(state, screens, new Rectangle(right, region.y, 2, region.height),
                new Rectangle(right - 2, region.y, 2, region.height));
        var host = screens.stream().max(java.util.Comparator.comparingLong(screen -> {
            var overlap = screen.getBounds().intersection(region);
            return overlap.isEmpty() ? 0 : (long) overlap.width * overlap.height;
        })).orElseThrow();
        Rectangle bounds = host.getBounds();
        Rectangle visibleRegion = region.intersection(bounds);
        int x = visibleRegion.x + (visibleRegion.width - size.width) / 2;
        int y = bottom + 8;
        if (y + size.height > bounds.y + bounds.height) y = region.y - size.height - 8;
        if (y < bounds.y) y = visibleRegion.y + visibleRegion.height - size.height - 8;
        var window = new JFrame(host);
        window.setUndecorated(true);
        window.setType(Window.Type.UTILITY);
        window.setAlwaysOnTop(true);
        window.setDefaultCloseOperation(JFrame.DO_NOTHING_ON_CLOSE);
        window.setContentPane(panel);
        window.setBounds(Math.clamp(x, bounds.x, bounds.x + Math.max(0, bounds.width - size.width)),
                Math.clamp(y, bounds.y, bounds.y + Math.max(0, bounds.height - size.height)), size.width, size.height);
        state.controller = window;
        window.setVisible(true);
        state.timer = new Timer(250, event -> {
            if (state.started == 0 || state.stop) return;
            long seconds = Math.min(AcpVideo.LIMIT_SECONDS, TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - state.started));
            String label = String.format(java.util.Locale.ROOT, "%02d:%02d", seconds / 60, seconds % 60);
            elapsed.setText(label);
            if (state.controller == null) stopRecording.setText("Stop recording " + label);
        });
        state.timer.start();
    }

    private void showRecordingEdge(Recording state, List<java.awt.GraphicsConfiguration> screens,
                                   Rectangle outside, Rectangle inside) {
        for (var screen : screens) {
            var bounds = screen.getBounds();
            var strip = bounds.intersection(outside);
            if (strip.isEmpty()) strip = bounds.intersection(inside);
            if (strip.isEmpty()) continue;
            var edge = new JWindow(screen);
            edge.setFocusableWindowState(false);
            edge.setAlwaysOnTop(true);
            edge.getContentPane().setBackground(new java.awt.Color(113, 54, 177));
            edge.setBounds(strip);
            state.outline.add(edge);
            edge.setVisible(true);
        }
    }

    private void finishRecording(boolean discard) {
        var state = recording;
        if (state == null) return;
        state.stop = true;
        if (discard) state.progress.cancel();
        closeRecordingControls(state);
        updateControls();
    }

    private void closeRecordingControls(Recording state) {
        if (state.timer != null) state.timer.stop();
        if (state.controller != null) state.controller.dispose();
        state.outline.forEach(Window::dispose);
        state.outline.clear();
        stopRecording.setText("Stop recording");
    }

    private void bindRecordingStop(JComponent component) {
        int menu = Toolkit.getDefaultToolkit().getMenuShortcutKeyMaskEx();
        component.getInputMap(JComponent.WHEN_IN_FOCUSED_WINDOW)
                .put(KeyStroke.getKeyStroke(KeyEvent.VK_F9, menu | InputEvent.SHIFT_DOWN_MASK), "stopRecording");
        component.getActionMap().put("stopRecording", new AbstractAction() {
            @Override public void actionPerformed(ActionEvent event) {
                finishRecording(false);
            }
        });
    }

    private void reportScreenshotFailure(Throwable failure) {
        LOG.debug("Could not capture the desktop", failure);
        transcript.systemMessage("Could not capture the desktop. Check your system's screen capture permissions."
                + (failure.getMessage() == null ? "" : " " + failure.getMessage()));
    }

    static final class ScreenshotIcon implements Icon {
        private final boolean video;

        ScreenshotIcon() { this(false); }

        ScreenshotIcon(boolean video) { this.video = video; }

        @Override public int getIconWidth() { return 16; }

        @Override public int getIconHeight() { return 16; }

        @Override public void paintIcon(Component component, Graphics graphics, int x, int y) {
            var camera = (Graphics2D) graphics.create();
            try {
                camera.translate(x, y);
                camera.setColor(component.getForeground());
                camera.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                if (video) {
                    camera.drawRoundRect(1, 4, 9, 9, 3, 3);
                    camera.drawPolygon(new int[]{10, 14, 14, 10}, new int[]{7, 4, 13, 10}, 4);
                } else {
                    camera.drawRoundRect(1, 4, 13, 9, 3, 3);
                    camera.drawOval(5, 6, 5, 5);
                    camera.drawLine(5, 2, 9, 2);
                }
            } finally {
                camera.dispose();
            }
        }
    }

    private void chooseAttachments() {
        var descriptor = new FileChooserDescriptor(true, false, false, false, false, true);
        descriptor.setTitle("Attach Files");
        var start = LocalFileSystem.getInstance().findFileByNioFile(directory);
        var files = FileChooser.chooseFiles(descriptor, project, start);
        if (files.length > 0) {
            prompt.insertAttachments(Arrays.stream(files)
                    .map(file -> new AcpAttachment.LocalFile(file.toNioPath())).toList());
            prompt.requestFocusInWindow();
        }
    }

    private boolean dispatchPromptShortcut(AWTEvent event, int pasteModifiers) {
        if (!(event instanceof KeyEvent key) || key.getID() != KeyEvent.KEY_PRESSED
                || !prompt.isFocusOwner() || !prompt.isEditable() || !prompt.isEnabled()) {
            return false;
        }
        if (slashCommands.handleKey(key)) {
            key.consume();
            return true;
        }
        if (key.getKeyCode() == KeyEvent.VK_ENTER && key.getModifiersEx() == InputEvent.CTRL_DOWN_MASK) {
            prompt.replaceSelection("\n");
        } else if (key.getKeyCode() != KeyEvent.VK_V || key.getModifiersEx() != pasteModifiers
                || !pasteAttachments()) {
            return false;
        }
        key.consume();
        return true;
    }

    private boolean pasteAttachments() {
        try {
            var pasted = AcpAttachment.fromClipboard();
            if (pasted.isEmpty()) {
                return false;
            }
            prompt.insertAttachments(pasted);
        } catch (IOException failure) {
            LOG.debug("Could not paste Codex attachment", failure);
            var message = failure.getMessage();
            transcript.systemMessage(message == null || message.isBlank() ? "Could not paste the attachment." : message);
        }
        return true;
    }

    private boolean restoreChanges(List<AcpDiff> changes) {
        if (busy || !opened) {
            return false;
        }
        var files = String.join("\n", changes.stream().map(diff -> diff.path().toString()).toList());
        if (Messages.showYesNoDialog(project, "Restore these files to their state before this Codex response?\n\n" + files,
                "Roll Back Codex Changes", Messages.getQuestionIcon()) != Messages.YES) {
            return false;
        }
        setBusy(true, "Rolling back Codex changes…");
        try {
            AcpRollback.restore(project, changes);
            setBusy(false, "Changes rolled back.");
            return true;
        } catch (IOException | RuntimeException error) {
            LOG.debug("Could not roll back Codex changes", error);
            var message = error.getMessage();
            setBusy(false, message == null ? "Could not roll back Codex changes." : message);
            return false;
        }
    }

    private void rewind(String cursor) {
        if (busy || !opened) {
            return;
        }
        List<AcpDiff> changes;
        try {
            changes = transcript.fileChangesSince(cursor);
        } catch (IOException error) {
            transcript.systemMessage(error.getMessage());
            return;
        }
        var question = "Roll back the chat to before this message?";
        if (!changes.isEmpty()) {
            question += "\n\nRestore " + changes.size() + (changes.size() == 1 ? " file" : " files")
                    + " to their state before this message.";
        }
        question += prompt.message().isEmpty() ? "\nThis message will reopen for editing."
                : "\nThis message will replace your current draft.";
        if (Messages.showYesNoDialog(project, question, "Roll Back Codex Changes", Messages.getQuestionIcon()) != Messages.YES) {
            return;
        }
        prompt.setEditable(false);
        setBusy(true, "Rolling back Codex…");
        var active = connection;
        writeSession(selectedMode()).whenComplete((ignored, failure) -> onEdt(() -> {
            if (failure != null) {
                prompt.setEditable(true);
                report(failure);
                return;
            }
            try {
                AcpRollback.restore(project, changes);
            } catch (IOException | RuntimeException error) {
                prompt.setEditable(true);
                LOG.debug("Could not restore files for Codex rewind", error);
                setBusy(false, "Rollback stopped. " + errorMessage(error));
                return;
            }
            active.request("_session/rewind", object("sessionId", sessionId, "cursorId", cursor))
                    .whenComplete((result, error) -> onEdt(() -> finishRewind(cursor, changes, result, error)));
        }));
    }

    private void finishRewind(String cursor, List<AcpDiff> changes, JsonObject result, Throwable failure) {
        prompt.setEditable(true);
        if (failure == null && result.has("rewound") && result.get("rewound").getAsBoolean()) {
            prompt.setMessage(transcript.rewindTo(cursor));
            setBusy(false, "");
            prompt.requestFocusInWindow();
            return;
        }
        try {
            AcpRollback.reapply(project, changes);
        } catch (IOException | RuntimeException error) {
            LOG.debug("Could not restore files after Codex refused rewind", error);
            setBusy(false, "Codex could not rewind the chat or reapply the file changes. " + errorMessage(error));
            return;
        }
        if (failure != null) {
            report(failure);
        } else {
            setBusy(false, "Codex could not roll back this turn: " + string(result, "reason"));
        }
    }

    private static String errorMessage(Throwable error) {
        var message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName() : message;
    }

    private void showConfig(JsonObject result) {
        if (!result.has("configOptions")) {
            return;
        }
        var settings = PropertiesComponent.getInstance();
        var modeKey = PREFERRED_MODE + "." + sessionId;
        var savedMode = writer ? "" : settings.getValue(modeKey, settings.getValue(PREFERRED_MODE, ""));
        selections.clear();
        for (var value : array(result, "configOptions")) {
            if (!(value instanceof JsonObject option)) {
                continue;
            }
            var id = string(option, "id");
            if (id.isBlank()) {
                continue;
            }
            if (option.get("currentValue") instanceof JsonPrimitive primitive && primitive.isBoolean()) {
                selections.put(id, new Selection(List.of(new Choice("false", "Off"), new Choice("true", "On")),
                        primitive.getAsString(), true));
            } else {
                var choices = new ArrayList<Choice>();
                addChoices(choices, array(option, "options"));
                var current = string(option, "currentValue");
                if (Setting.MODE.id.equals(id) && choices.stream().anyMatch(choice -> choice.value().equals(savedMode))) {
                    current = savedMode;
                }
                selections.put(id, new Selection(List.copyOf(choices), current, false));
            }
        }
        var mode = selectedMode();
        if (!sessionId.isBlank() && !mode.isBlank()) {
            settings.setValue(modeKey, mode);
        }
        updateControls();
    }

    private String selectedMode() {
        var selection = selections.get(Setting.MODE.id);
        return selection == null ? "" : selection.current();
    }

    private static void addChoices(List<Choice> choices, JsonArray entries) {
        for (var entry : entries) {
            if (entry instanceof JsonObject option) {
                var value = string(option, "value");
                if (value.isBlank()) {
                    addChoices(choices, array(option, "options"));
                } else {
                    var label = string(option, "name");
                    choices.add(new Choice(value, label.isBlank() ? value : label));
                }
            }
        }
    }

    private void showChoices(Setting setting) {
        var selection = selectionFor(setting);
        if (selection == null || selection.choices().isEmpty()) {
            return;
        }
        var chooser = JBPopupFactory.getInstance().createPopupChooserBuilder(selection.choices()).setTitle(setting.label);
        var current = selection.selected();
        if (current != null) {
            chooser.setSelectedValue(current, true);
        }
        chooser.setItemChosenCallback(choice -> {
            if (!choice.value().equals(selection.current())) {
                if (setting == Setting.SPEED) {
                    setSpeed(choice.value());
                } else {
                    setOption(setting.id, choice.value());
                }
            }
        }).createPopup().showUnderneathOf(selectors.get(setting));
    }

    private void showProviders() {
        JBPopupFactory.getInstance().createPopupChooserBuilder(List.of(Provider.values()))
                .setTitle("Provider")
                .setSelectedValue(provider, true)
                .setItemChosenCallback(choice -> {
                    if (!busy && (choice != provider || !opened && !openedSavedChat)) {
                        providerChanged.accept(choice);
                    }
                }).createPopup().showUnderneathOf(providerSelector);
    }

    private Selection selectionFor(Setting setting) {
        if (setting != Setting.SPEED) {
            return selections.get(setting.id);
        }
        var fast = selections.get(FAST_MODE);
        var ultrafast = selections.get(ULTRAFAST_MODE);
        if (fast == null && ultrafast == null) {
            return null;
        }
        var choices = new ArrayList<Choice>();
        choices.add(new Choice(NORMAL_SPEED, "Normal"));
        if (fast != null) choices.add(new Choice(FAST_MODE, "Fast"));
        if (ultrafast != null) choices.add(new Choice(ULTRAFAST_MODE, "Ultrafast"));
        var current = speedEnabled(ultrafast) ? ULTRAFAST_MODE : speedEnabled(fast) ? FAST_MODE : NORMAL_SPEED;
        return new Selection(List.copyOf(choices), current, false);
    }

    private static boolean speedEnabled(Selection selection) {
        return selection != null && ("on".equals(selection.current()) || "true".equals(selection.current()));
    }

    private void setSpeed(String speed) {
        var current = selectionFor(Setting.SPEED);
        if (current == null || speed.equals(current.current())) {
            return;
        }
        boolean enable = !NORMAL_SPEED.equals(speed);
        var id = enable ? speed : current.current();
        var selection = selections.get(id);
        if (selection != null) {
            var value = selection.booleanValue() ? Boolean.toString(enable) : enable ? "on" : "off";
            setOption(id, value);
        }
    }

    private void setOption(String id, String value) {
        var selection = selections.get(id);
        if (busy || !opened || signInRequired || selection == null
                || selection.choices().stream().noneMatch(choice -> choice.value().equals(value))) {
            return;
        }
        var params = object("sessionId", sessionId, "configId", id);
        if (selection.booleanValue()) {
            params.addProperty("type", "boolean");
            params.addProperty("value", Boolean.parseBoolean(value));
        } else {
            params.addProperty("value", value);
        }
        setBusy(true, "Applying Codex settings…");
        var active = connection;
        writeSession(selectedMode()).thenCompose(result -> active.request("session/set_config_option", params))
                .whenComplete((result, failure) -> onEdt(() -> {
                    if (failure != null) {
                        report(failure);
                    } else {
                        showConfig(result);
                        if (Setting.MODE.id.equals(id)) {
                            var mode = selectedMode();
                            if (!mode.isBlank()) {
                                PropertiesComponent.getInstance().setValue(PREFERRED_MODE, mode);
                            }
                        } else if (Setting.MODEL.id.equals(id) || Setting.REASONING.id.equals(id)) {
                            rememberModel(result);
                        }
                        setBusy(false, "");
                    }
                }));
    }

    private void rememberModel(JsonObject result) {
        var model = "";
        var reasoning = "";
        for (var value : array(result, "configOptions")) {
            if (value instanceof JsonObject option) {
                switch (string(option, "id")) {
                    case "model" -> model = string(option, "currentValue");
                    case "reasoning_effort" -> reasoning = string(option, "currentValue");
                    default -> { }
                }
            }
        }
        if (!model.isBlank()) {
            PropertiesComponent.getInstance().setValue(provider.modelPreference(),
                    reasoning.isBlank() ? model : model + "[" + reasoning + "]");
        }
    }

    CompletableFuture<JsonObject> accountStatus() {
        var active = connection;
        if (active == null) {
            return CompletableFuture.failedFuture(new IOException("Codex is not connected."));
        }
        var id = sessionId;
        var statusParameters = object("sessionId", id, "cwd", directory.toString(), "provider", provider.id());
        var model = selectionFor(Setting.MODEL);
        if (model != null && !model.current().isBlank()) {
            statusParameters.addProperty("model", model.current());
        }
        var context = new StringBuilder();
        for (var setting : Setting.values()) {
            var selection = selectionFor(setting);
            if (selection != null && !selection.current().isBlank()
                    && (provider == Provider.CODEX || setting == Setting.MODE || setting == Setting.COLLABORATION)) {
                var selected = selection.selected();
                context.append("**").append(setting.label).append(":** ")
                        .append(selected == null ? selection.current() : selected.label()).append("  \n");
            }
        }
        context.append("**Directory:** ").append(directory).append("  \n");
        if (!id.isBlank()) {
            context.append("**Session:** ").append(id).append("  \n");
        }
        return active.request("_codex_acp/status", statusParameters)
                .orTimeout(30, TimeUnit.SECONDS)
                .thenApply(result -> {
                    result.addProperty("provider", provider.id());
                    result.addProperty("localContext", context.toString());
                    return result;
                });
    }

    boolean canChangeAccount() {
        return !busy && connection != null;
    }

    boolean canSignIn() {
        return canChangeAccount() && !authMethods.isEmpty();
    }

    void showAuthMethods(JComponent anchor, Consumer<CompletableFuture<JsonObject>> started) {
        if (!canSignIn()) {
            return;
        }
        var methods = new ArrayList<Choice>();
        for (var method : authMethods) {
            if (method instanceof JsonObject auth && !string(auth, "id").isBlank()) {
                methods.add(new Choice(string(auth, "id"), string(auth, "name")));
            }
        }
        if (!methods.isEmpty()) {
            JBPopupFactory.getInstance().createPopupChooserBuilder(methods).setTitle("Sign In to Codex")
                    .setItemChosenCallback(choice -> {
                        var signingIn = signIn(choice.value());
                        if (signingIn != null) {
                            started.accept(signingIn);
                        }
                    }).createPopup().showUnderneathOf(anchor);
        }
    }

    private CompletableFuture<JsonObject> signIn(String method) {
        if (!canSignIn()) {
            return null;
        }
        var request = object("methodId", method);
        if ("api-key".equals(method)) {
            var key = new JBPasswordField();
            key.setColumns(36);
            var dialog = new DialogWrapper(project) {
                {
                    setTitle("Codex API Key");
                    init();
                }

                @Override
                protected JComponent createCenterPanel() {
                    return key;
                }
            };
            if (!dialog.showAndGet()) {
                return null;
            }
            var chars = key.getPassword();
            var metadata = new JsonObject();
            metadata.add("api-key", object("apiKey", new String(chars)));
            Arrays.fill(chars, '\0');
            key.setText("");
            request.add("_meta", metadata);
        }
        setBusy(true, "Signing in to Codex…");
        return connection.request("authenticate", request).whenComplete((result, failure) -> onEdt(() -> {
            if (failure != null) {
                report(failure);
            } else {
                signInRequired = false;
                if (opened) {
                    setBusy(false, "");
                } else {
                    openSession();
                }
            }
        }));
    }

    CompletableFuture<JsonObject> signOut() {
        if (!canChangeAccount()) {
            return CompletableFuture.failedFuture(new IOException("Wait for the current Codex operation to finish."));
        }
        setBusy(true, "Signing out of Codex…");
        return connection.request("logout", new JsonObject()).orTimeout(30, TimeUnit.SECONDS)
                .whenComplete((ignored, failure) -> onEdt(() -> {
                    if (failure != null) {
                        report(failure);
                    } else {
                        signInRequired = true;
                        setBusy(false, "Open Codex Status to sign in.");
                    }
                }));
    }

    @Override public void authStatus(JsonObject statusUpdate) {
        var state = string(statusUpdate, "state");
        if ("unauthenticated".equals(state) || "authenticated".equals(state) || "not_required".equals(state)) {
            onEdt(() -> {
                boolean wasRequired = signInRequired;
                signInRequired = "unauthenticated".equals(state);
                if (wasRequired && !signInRequired && !opened && !busy && connection != null) {
                    openSession();
                } else {
                    updateControls();
                }
            });
        }
    }

    private void observePromptUpdate(JsonObject update) {
        var turn = promptTurn;
        if (!prompting || turn == null || turn.sentAt == 0) return;
        var meta = object(update, "_meta");
        var stage = switch (string(update, "sessionUpdate")) {
            case "cursor_update" -> {
                if (meta != null && new JsonPrimitive(true).equals(meta.get("codexAcpCanRetry"))) {
                    turn.retryCursor = string(update, "cursorId");
                }
                yield "";
            }
            case "session_info_update" -> meta != null && meta.has("codexAcpModelOutput") ? "Working" : "";
            case "agent_message_chunk" -> "Responding";
            case "agent_thought_chunk" -> "Thinking";
            case "plan" -> "Planning";
            case "tool_call", "tool_call_update" -> switch (string(update, "status")) {
                case "completed", "failed" -> "Working";
                default -> "Using tools";
            };
            default -> "";
        };
        if (!stage.isEmpty() && !stage.equals(turn.activity)) {
            turn.activity = stage;
            updateWorkingIndicator();
        }
    }

    @Override public void update(JsonObject params) {
        var update = object(params, "update");
        if (update == null) {
            return;
        }
        onEdt(() -> {
            var id = string(params, "sessionId");
            if (!sessionId.isBlank() && !sessionId.equals(id) && !id.startsWith(sessionId + ":")) {
                return;
            }
            observePromptUpdate(update);
            switch (string(update, "sessionUpdate")) {
                case "agent_message_chunk" -> {
                    if (prompting && promptTurn != null && sessionId.equals(id)) {
                        var tail = promptTurn.assistantTail;
                        tail.append(string(object(update, "content"), "text"));
                        if (tail.length() > 2048) tail.delete(0, tail.length() - 2048);
                    }
                    transcript.update(update);
                }
                case "session_info_update" -> {
                    var title = string(update, "title");
                    if (!title.isBlank()) {
                        this.title = title;
                        titleChanged.accept(title);
                    }
                    showSessionFailure(sessionFailure(update));
                }
                case "config_option_update" -> showConfig(update);
                case "available_commands_update" -> {
                    if (sessionId.isBlank() || sessionId.equals(id)) {
                        slashCommands.setCommands(array(update, "availableCommands"));
                        refreshSlashCommands();
                    }
                }
                case "tool_call_update" -> {
                    transcript.update(update);
                    approvals.toolUpdated(update, root.isShowing());
                }
                default -> transcript.update(update);
            }
        });
    }

    private static JsonObject sessionFailure(JsonObject message) {
        var metadata = object(message, "_meta");
        var failure = object(object(object(metadata, "jetbrains"), "air"), "sessionFailure");
        return "error".equals(string(failure, "severity")) ? failure : null;
    }

    private void showSessionFailure(JsonObject failure) {
        if (failure == null) {
            return;
        }
        var id = string(failure, "id");
        if (!id.isBlank() && id.equals(lastSessionFailureId)) {
            return;
        }
        lastSessionFailureId = id;
        var title = string(failure, "title");
        transcript.systemMessage(title.isBlank() ? "The response failed." : title);
    }

    @Override public CompletableFuture<JsonObject> request(String method, JsonObject params) {
        onEdt(() -> {
            if (prompting && promptTurn != null) {
                promptTurn.activity = "Working";
                updateWorkingIndicator();
            }
        });
        return approvals.request(method, params);
    }

    @Override public void disconnected(IOException failure) {
        onEdt(() -> {
            connection = null;
            opened = false;
            writer = false;
            prompting = false;
            progressTimer.stop();
            approvals.close();
            report(failure);
        });
    }

    private void report(Throwable failure) {
        var reason = failure instanceof CompletionException wrapped && wrapped.getCause() != null ? wrapped.getCause() : failure;
        var message = reason.getMessage();
        if (reason instanceof AcpSession.RpcError rpc && rpc.code() == -32000) {
            signInRequired = true;
            setBusy(false, "Open Codex Status to sign in.");
        } else {
            LOG.debug("Codex ACP request failed", reason);
            var notice = message == null || message.isBlank() ? "Codex ACP request failed." : message;
            if (!accountPromptShown && CodexHistory.accountMismatch(message)) {
                accountPromptShown = true;
                notice += "\nSign in with the ChatGPT account or workspace that created this chat.";
            }
            setBusy(false, notice);
        }
    }

    void setBusy(boolean value, String message) {
        busy = value;
        var progress = value ? message : "";
        status.setText(progress);
        AcpTooltip.set(status, progress.isBlank() ? null : progress);
        if (!value) {
            transcript.systemMessage(message);
        }
        updateControls();
        ActivityTracker.getInstance().inc();
    }

    private void updateControls() {
        sendToolbar.updateActionsAsync();
        attach.setEnabled(prompt.isEditable());
        screenshot.setEnabled(prompt.isEditable() && !capturingScreenshot && recording == null);
        screencast.setEnabled(screenshot.isEnabled() && !installingVideoTools);
        boolean inlineRecording = recording != null && recording.controller == null && !recording.stop;
        stopRecording.setVisible(inlineRecording);
        cancelVideo.setVisible(inlineRecording || videoPreparation != null);
        providerSelector.setEnabled(!busy && prompt.isEditable());
        contextOffer.setVisible(oneTurnContextUsed || requestedCapability != null);
        contextOffer.setEnabled(isIdle());
        contextOffer.setText(oneTurnContextUsed ? "Restore Chat Context"
                : requestedCapability == null ? "" : "Review Request for " + requestedCapability.label);
        status.setVisible(!status.getText().isBlank());
        updateWorkingIndicator();
        refreshSlashCommands();
        for (var setting : Setting.values()) {
            var selector = selectors.get(setting);
            var selection = selectionFor(setting);
            var choice = selection == null ? null : selection.selected();
            if (setting == Setting.COLLABORATION || setting == Setting.SPEED) {
                selector.setVisible(selection != null && !selection.choices().isEmpty());
            }
            selector.setText(choice == null ? setting.label : choice.label());
            AcpTooltip.set(selector, choice == null ? setting.label : setting.label + " · " + choice.label());
            selector.setEnabled(opened && !busy && !signInRequired && selection != null && !selection.choices().isEmpty());
        }
    }

    private void updateWorkingIndicator() {
        var turn = promptTurn;
        if (!prompting || !busy || turn == null || turn.cancelled || approvals.component().isVisible()) {
            transcript.setWorking("", false);
            return;
        }
        var seconds = TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - turn.started);
        var slow = turn.waitingTooLong();
        var stage = !turn.activity.isEmpty() ? turn.activity : turn.sentAt == 0 ? "Preparing request"
                : slow ? "Still waiting for the first response" : "Waiting for response";
        var elapsed = String.format(java.util.Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
        transcript.setWorking(stage + " · " + elapsed, slow && !turn.retryCursor.isBlank() && !signInRequired);
    }

    private void refreshSlashCommands() {
        slashCommands.refresh(opened && !busy && !signInRequired && prompt.isEditable(), canOpenCli());
    }

    private void onEdt(Runnable action) {
        SwingUtilities.invokeLater(() -> {
            if (!disposed && !project.isDisposed()) {
                action.run();
            }
        });
    }

    @Override public void dispose() {
        disposed = true;
        progressTimer.stop();
        if (videoPreparation != null) videoPreparation.cancel();
        if (recording != null) finishRecording(true);
        if (screenshotEditor != null) screenshotEditor.close();
        approvals.close();
        transcript.close();
        var active = connection;
        if (active != null) {
            active.close();
        }
    }
}
