package io.github.prapeller.codexacp;

import io.github.prapeller.codexacp.CodexHistoryDialog.ChatDetails;
import io.github.prapeller.codexacp.ManagedAgentRuntime.Component;
import com.intellij.icons.AllIcons;
import com.intellij.ide.ActivityTracker;
import com.intellij.ide.HelpTooltip;
import com.intellij.ide.IdeBundle;
import com.intellij.ide.plugins.InstalledPluginsState;
import com.intellij.openapi.Disposable;
import com.intellij.openapi.actionSystem.ActionToolbarListener;
import com.intellij.openapi.actionSystem.ActionUpdateThread;
import com.intellij.openapi.actionSystem.AnAction;
import com.intellij.openapi.actionSystem.AnActionEvent;
import com.intellij.openapi.actionSystem.AnActionHolder;
import com.intellij.openapi.actionSystem.Presentation;
import com.intellij.openapi.actionSystem.ex.CustomComponentAction;
import com.intellij.openapi.application.ApplicationManager;
import com.intellij.openapi.application.ModalityState;
import com.intellij.openapi.diagnostic.Logger;
import com.intellij.openapi.extensions.PluginId;
import com.intellij.openapi.options.SearchableConfigurable;
import com.intellij.openapi.options.ShowSettingsUtil;
import com.intellij.openapi.progress.ProcessCanceledException;
import com.intellij.openapi.progress.ProgressIndicator;
import com.intellij.openapi.progress.Task;
import com.intellij.openapi.project.DumbAware;
import com.intellij.openapi.project.DumbAwareAction;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.project.ProjectManager;
import com.intellij.openapi.ui.DialogWrapper;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.util.Disposer;
import com.intellij.openapi.util.Key;
import com.intellij.openapi.util.text.StringUtil;
import com.intellij.openapi.wm.ToolWindow;
import com.intellij.openapi.wm.ToolWindowFactory;
import com.intellij.openapi.wm.ex.ToolWindowEx;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.content.ContentFactory;
import com.intellij.util.ui.JBUI;

import javax.swing.Action;
import javax.swing.BoxLayout;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JComponent;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.HashMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public final class AcpToolWindow implements ToolWindowFactory, DumbAware {
    private static final Logger LOG = Logger.getInstance(AcpToolWindow.class);
    private static final Key<View> VIEW = Key.create("codexAcp.plugin.toolWindow");
    private static final String TITLE = "Codex ACP";
    private static final PluginId PLUGIN_ID = PluginId.getId("io.github.prapeller.jetbrains-codex-acp-plugin");

    @Override
    public void init(ToolWindow window) {
        window.setStripeTitle("\u2002\u2002" + TITLE);
        window.setStripeShortTitleProvider(() -> TITLE);
    }

    @Override
    public void createToolWindowContent(Project project, ToolWindow window) {
        var view = new View(project, window);
        var content = ContentFactory.getInstance().createContent(view.root, "", false);
        content.setDisposer(view);
        window.getContentManager().addContent(content);
        project.putUserData(VIEW, view);
        var actions = new ArrayList<AnAction>();
        var pluginUpdate = view.pluginUpdateAction();
        var cliVersion = view.new VersionAction(Component.CLI);
        var acpVersion = view.new VersionAction(Component.ACP);
        if (window instanceof ToolWindowEx tabbedWindow) {
            tabbedWindow.setTabActions(pluginUpdate, cliVersion, acpVersion);
        } else {
            actions.add(pluginUpdate);
            actions.add(cliVersion);
            actions.add(acpVersion);
        }
        view.root.add(view.chatContext, BorderLayout.NORTH);
        actions.add(view.action("New Chat", AllIcons.General.Add, view::openNewChat));
        actions.add(view.forkAction());
        actions.add(view.action("Codex History", AllIcons.General.History, view::showHistory));
        actions.add(view.action(LimitsToolbarProvider.ACTION_TEXT, AllIcons.General.Information, view::showLimits));
        if (view.cli != null) {
            actions.add(view.cliAction());
        }
        actions.add(view.settingsAction());
        window.setTitleActions(actions);
        if (window instanceof ToolWindowEx tabbedWindow) {
            hideHeaderOptions(tabbedWindow, view);
        }
        view.prepare(Component.ACP, null);
    }

    private static void hideHeaderOptions(ToolWindowEx window, Disposable owner) {
        var decorator = window.getDecorator();
        if (decorator == null) {
            return;
        }
        var toolbar = decorator.getHeaderToolbar();
        var optionsTitle = IdeBundle.message("show.options.menu");
        var listener = new ActionToolbarListener() {
            @Override public void actionsUpdated() {
                for (var component : toolbar.getComponent().getComponents()) {
                    if (component instanceof AnActionHolder holder
                            && optionsTitle.equals(holder.getAction().getTemplatePresentation().getText())) {
                        component.setVisible(false);
                    }
                }
            }
        };
        toolbar.addListener(listener, owner);
        listener.actionsUpdated();
    }

    private static final class View implements Disposable {
        private static final JBColor UPDATE_DOT = new JBColor(0x2F6FEB, 0x548FFF);
        private static final Icon PLUGIN_UPDATE_DOT = new Icon() {
            @Override public int getIconWidth() { return JBUI.scale(16); }
            @Override public int getIconHeight() { return JBUI.scale(16); }

            @Override public void paintIcon(java.awt.Component component, Graphics graphics, int x, int y) {
                paintUpdateDot(graphics, x + JBUI.scale(4), y + JBUI.scale(2));
            }
        };
        private final Project project;
        private final ToolWindow window;
        private final AcpCli cli;
        private final LimitsToolbarProvider.LimitsPopup limits;
        private final ManagedAgentRuntime runtime = ManagedAgentRuntime.getInstance();
        private final JPanel root = new JPanel(new BorderLayout());
        private final JBLabel status = new JBLabel();
        private final JPanel body = new JPanel(new BorderLayout());
        private final JPanel statusLine = new JPanel(new BorderLayout());
        private final JBLabel chatContext = new JBLabel();
        private final HelpTooltip chatContextTooltip = new HelpTooltip()
                .setLocation(HelpTooltip.Alignment.BOTTOM)
                .setNeverHideOnTimeout(true);
        private final JButton retry = new JButton("Retry setup");
        private final Timer releaseTimer = new Timer((int) ManagedAgentRuntime.RELEASE_CHECK_INTERVAL.toMillis(), event -> {
            if (ready()) {
                checkReleases();
            }
        });
        private final EnumMap<Component, String> newestVersions = new EnumMap<>(Component.class);
        private final HashMap<String, AcpChat> chats = new HashMap<>();
        private AcpSettingsPopup settingsPopup;
        private AcpChat chatPanel;
        private CliSession cliSession;
        private CodexHistory.Session openedSession;
        private ChatLocation chatLocation;
        private CodexHistoryDialog historyDialog;
        private VersionsDialog versionsDialog;
        private ManagedAgentRuntime.InstalledVersions installedVersions;
        private int installationGeneration;
        private boolean busy;
        private boolean disposed;

        private View(Project project, ToolWindow window) {
            this.project = project;
            this.window = window;
            cli = project.getService(AcpCli.class);
            this.limits = new LimitsToolbarProvider.LimitsPopup(project);
            status.setBorder(JBUI.Borders.empty(4, 8));
            status.putClientProperty("html.disable", true);
            statusLine.add(status, BorderLayout.CENTER);
            statusLine.add(retry, BorderLayout.EAST);
            statusLine.setVisible(false);
            chatContext.setBorder(JBUI.Borders.empty(0, 14, 0, 8));
            chatContext.setFont(JBUI.Fonts.smallFont());
            chatContext.setMinimumSize(new Dimension());
            chatContext.putClientProperty("html.disable", true);
            chatContext.setVisible(false);
            chatContextTooltip.installOn(chatContext);
            root.add(body, BorderLayout.CENTER);
            root.add(statusLine, BorderLayout.SOUTH);
            retry.addActionListener(event -> prepare(Component.ACP, null));
        }

        private DumbAwareAction action(String text, Icon icon, Runnable perform) {
            return new DumbAwareAction(text, text, icon) {
                @Override
                public ActionUpdateThread getActionUpdateThread() {
                    return ActionUpdateThread.EDT;
                }

                @Override
                public void update(AnActionEvent event) {
                    event.getPresentation().setEnabled(ready());
                }

                @Override
                public void actionPerformed(AnActionEvent event) {
                    if (ready()) {
                        perform.run();
                    }
                }
            };
        }

        private boolean ready() {
            return !disposed && !project.isDisposed() && !busy && cliSession == null && installedVersions != null;
        }

        private DumbAwareAction settingsAction() {
            return new DumbAwareAction("Codex ACP Settings", "Show Codex settings and model requests", AllIcons.General.GearPlain) {
                @Override public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.EDT; }

                @Override public void actionPerformed(AnActionEvent event) {
                    if (settingsPopup != null && settingsPopup.visible()) {
                        settingsPopup.bringToFront();
                        return;
                    }
                    var chat = chatPanel;
                    settingsPopup = new AcpSettingsPopup(project, chat, this::applyPreferences, () -> reconnectSettingsChat(chat));
                    settingsPopup.show();
                }

                private void applyPreferences(AcpSettingsPopup.Preferences preferences) {
                    for (var openProject : ProjectManager.getInstance().getOpenProjects()) {
                        var view = openProject.getUserData(VIEW);
                        if (view == null || view.disposed) continue;
                        if (view.chatPanel != null) view.chatPanel.applyRuntimePreferences(preferences);
                        view.chats.values().forEach(chat -> chat.applyRuntimePreferences(preferences));
                        if (view.cliSession != null && view.cliSession.emptyChat() != null) {
                            view.cliSession.emptyChat().applyRuntimePreferences(preferences);
                        }
                    }
                }
            };
        }

        private boolean reconnectSettingsChat(AcpChat chat) {
            if (!ready() || chat == null || chat != chatPanel || !chat.isIdle() || chatLocation == null) return false;
            var draft = chat.draft();
            var location = chatLocation;
            var session = openedSession;
            setBusy(true);
            chat.prepareConnectionHandoff("Reconnecting Codex…").whenComplete((id, failure) ->
                    SwingUtilities.invokeLater(() -> {
                        if (disposed || project.isDisposed() || chat != chatPanel) return;
                        setBusy(false);
                        if (failure != null) {
                            chat.connectionHandoffFailed(failure);
                            return;
                        }
                        body.remove(chat.component());
                        Disposer.dispose(chat);
                        chatPanel = null;
                        showChat(session, chat.projectId(), location, draft, id, chat.provider());
                    }));
            return true;
        }

        private DumbAwareAction cliAction() {
            return new DumbAwareAction("Open in Codex CLI", "Continue this session in Codex CLI", AllIcons.Nodes.Console) {
                @Override public ActionUpdateThread getActionUpdateThread() { return ActionUpdateThread.EDT; }

                @Override public void update(AnActionEvent event) {
                    var title = cliSession == null ? "Open in Codex CLI" : "Return to Chat";
                    event.getPresentation().setText(title);
                    event.getPresentation().setDescription(title);
                    event.getPresentation().setEnabled(cliSession != null || ready() && chatPanel != null && chatPanel.canOpenCli());
                }

                @Override public void actionPerformed(AnActionEvent event) {
                    if (cliSession == null) {
                        openCli(false);
                    } else {
                        returnToChat();
                    }
                }
            };
        }

        private void openCli(boolean fromSlashCommand) {
            var chat = chatPanel;
            if (cli == null || !ready() || chat == null || !chat.canOpenCli() || chatLocation == null) {
                return;
            }
            var directory = chatLocation.directory();
            if (!CodexChatFolders.available(directory)) {
                setStatus("The chat working folder is unavailable.");
                return;
            }
            ManagedAgentRuntime.Launch launch;
            try {
                launch = runtime.current();
            } catch (IOException error) {
                setStatus(error.getMessage());
                return;
            }
            var location = chatLocation;
            var session = openedSession;
            var draft = fromSlashCommand ? AcpMessage.EMPTY : chat.draft();
            setBusy(true);
            chat.prepareConnectionHandoff("Opening this session in Codex CLI…").whenComplete((id, failure) -> SwingUtilities.invokeLater(() -> {
                if (disposed || project.isDisposed() || chatPanel != chat) {
                    return;
                }
                if (failure != null) {
                    setBusy(false);
                    chat.connectionHandoffFailed(failure);
                    return;
                }
                var owner = Disposer.newDisposable("Codex CLI session");
                Disposer.register(this, owner);
                var exited = new AtomicBoolean();
                CompletableFuture<AcpCli.Terminal> starting;
                try {
                    starting = cli.open(owner, launch, directory, id, chat.projectId(), chat.cliConfig(), chat.isReadOnlyMode(), () -> {
                        exited.set(true);
                        terminalExited(owner);
                    });
                } catch (RuntimeException error) {
                    starting = CompletableFuture.failedFuture(error);
                }
                starting.whenComplete((terminal, error) -> SwingUtilities.invokeLater(() -> {
                    if (disposed || project.isDisposed() || chatPanel != chat) {
                        return;
                    }
                    setBusy(false);
                    if (error != null) {
                        Disposer.dispose(owner);
                        chat.connectionHandoffFailed(error);
                        return;
                    }
                    var emptyChat = id.isBlank() ? chat : null;
                    cliSession = new CliSession(owner, terminal, session, location, chat.provider(), emptyChat, draft);
                    body.remove(chat.component());
                    if (emptyChat == null) {
                        Disposer.dispose(chat);
                    }
                    chatPanel = null;
                    body.add(terminal.component(), BorderLayout.CENTER);
                    body.revalidate();
                    body.repaint();
                    setStatus("");
                    ActivityTracker.getInstance().inc();
                    if (exited.get()) {
                        restoreChat(cliSession);
                    }
                }));
            }));
        }

        private void terminalExited(Disposable owner) {
            var terminal = cliSession;
            if (terminal != null && terminal.owner() == owner) {
                restoreChat(terminal);
            }
        }

        private void returnToChat() {
            var terminal = cliSession;
            if (Messages.showYesNoDialog(project, "Close Codex CLI and return to the chat?",
                    "Return to Chat", Messages.getQuestionIcon()) == Messages.YES) {
                restoreChat(terminal);
            }
        }

        private void restoreChat(CliSession terminal) {
            if (disposed || project.isDisposed() || cliSession != terminal) {
                return;
            }
            cliSession = null;
            body.remove(terminal.terminal().component());
            var id = terminal.terminal().sessionId().get();
            Disposer.dispose(terminal.owner());
            var emptyChat = terminal.emptyChat();
            if (emptyChat == null) {
                showChat(terminal.session(), null, terminal.location(), terminal.draft(), id, terminal.provider());
                focusRestoredChat();
            } else if (id.isBlank()) {
                restoreEmptyChat(emptyChat, terminal.draft(), null);
            } else {
                setBusy(true);
                setStatus("Loading Codex CLI conversation…");
                emptyChat.isSavedCliSession(id).whenComplete((saved, failure) -> SwingUtilities.invokeLater(() -> {
                    if (disposed || project.isDisposed()) {
                        return;
                    }
                    setBusy(false);
                    if (failure == null && saved) {
                        Disposer.dispose(emptyChat);
                        showChat(null, emptyChat.projectId(), terminal.location(), terminal.draft(), id, terminal.provider());
                        focusRestoredChat();
                    } else {
                        restoreEmptyChat(emptyChat, terminal.draft(), failure);
                    }
                }));
            }
        }

        private void restoreEmptyChat(AcpChat chat, AcpMessage draft, Throwable failure) {
            chatPanel = chat;
            chat.returnFromCli(draft);
            if (failure != null) {
                chat.connectionHandoffFailed(failure);
            }
            body.add(chat.component(), BorderLayout.CENTER);
            body.revalidate();
            body.repaint();
            updateChatContext();
            setStatus("");
            ActivityTracker.getInstance().inc();
            focusRestoredChat();
        }

        private void focusRestoredChat() {
            var restored = chatPanel;
            SwingUtilities.invokeLater(() -> {
                if (!disposed && !project.isDisposed() && chatPanel == restored && window.isActive()) {
                    restored.focusPrompt();
                }
            });
        }

        private DumbAwareAction forkAction() {
            return new DumbAwareAction("Fork Chat", "Fork Chat", AllIcons.Vcs.Branch) {
                @Override
                public ActionUpdateThread getActionUpdateThread() {
                    return ActionUpdateThread.EDT;
                }

                @Override
                public void update(AnActionEvent event) {
                    event.getPresentation().setEnabled(canFork());
                }

                @Override
                public void actionPerformed(AnActionEvent event) {
                    if (canFork()) {
                        var id = activeThreadId();
                        if (id == null || id.isBlank()) {
                            setStatus("Send a message before forking this chat.");
                        } else {
                            openChat(openedSession, id, null, chatLocation);
                        }
                    }
                }
            };
        }

        private boolean canFork() {
            return ready() && chatPanel != null && chatPanel.isIdle() && !chatPanel.sessionId().isBlank();
        }

        private void setBusy(boolean busy) {
            this.busy = busy;
            retry.setVisible(!busy && installedVersions == null);
            statusLine.setVisible(!status.getText().isBlank() || retry.isVisible());
            ActivityTracker.getInstance().inc();
        }

        private void setStatus(String message) {
            status.setText(message);
            AcpTooltip.set(status, message);
            statusLine.setVisible(!message.isBlank() || retry.isVisible());
        }

        private String activeThreadId() {
            return chatPanel == null ? "" : chatPanel.sessionId();
        }

        private void refreshActiveChat(ChatDetails details) {
            if (details.session().id().equals(activeThreadId())) {
                openedSession = details.session();
                chatLocation = new ChatLocation(details.projectName(), details.directory());
                chatPanel.setSourceDirectory(details.directory());
                updateChatContext();
            }
        }

        private void updateChatContext() {
            if (chatPanel == null || chatLocation == null) {
                return;
            }
            var name = chatPanel.title();
            if (openedSession != null && !openedSession.title().equals(openedSession.id())) {
                name = openedSession.title();
            }
            var projectName = chatLocation.projectName();
            var prefix = projectName.isBlank() ? "" : projectName + " : ";
            var directory = chatLocation.directory();
            var path = directory == null ? "—" : directory.toString();
            var text = prefix + (name.isBlank() ? "New Chat" : name) + " : " + path;
            var line = text.replace('\n', ' ').replace('\r', ' ');
            chatContext.setText(line);
            chatContextTooltip.setDescription(StringUtil.escapeXmlEntities(line));
            chatContext.setVisible(true);
        }

        private void prepare(Component component, String targetVersion) {
            boolean upgrade = targetVersion != null;
            installationGeneration++;
            setBusy(true);
            setStatus(upgrade ? "Installing " + component + " " + targetVersion + "…" : "Preparing Codex ACP…");
            new Task.Backgroundable(project, upgrade ? "Update Codex " + component : "Set Up Codex ACP", true) {
                private ManagedAgentRuntime.InstalledVersions versions;

                @Override
                public void run(ProgressIndicator indicator) {
                    try {
                        versions = runtime.prepare(component, targetVersion, indicator);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new ProcessCanceledException(e);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }

                @Override
                public void onSuccess() {
                    if (disposed || project.isDisposed()) {
                        return;
                    }
                    var changed = !versions.equals(installedVersions);
                    installedVersions = versions;
                    finishWithStatus(upgrade && changed ? component + " updated for new connections." : "");
                    checkReleases();
                    releaseTimer.restart();
                    if (chatPanel == null) {
                        openNewChat();
                    }
                }

                @Override
                public void onCancel() {
                    finishWithStatus(upgrade ? component + " update canceled." : "Codex ACP setup canceled.");
                }

                @Override
                public void onThrowable(Throwable error) {
                    LOG.warn("Could not prepare Codex ACP", error);
                    var detail = error instanceof UncheckedIOException ? error.getCause().getMessage() : error.getMessage();
                    var prefix = upgrade ? component + " update failed" : "Codex ACP setup failed";
                    finishWithStatus(detail == null ? prefix : prefix + " · " + detail);
                }
            }.queue();
        }

        private void finishWithStatus(String message) {
            if (!disposed && !project.isDisposed()) {
                setStatus(message);
                setBusy(false);
            }
        }

        private void openNewChat() {
            var basePath = project.getBasePath();
            var directory = basePath == null ? null : Path.of(basePath);
            var projectName = directory == null ? "" : project.getName();
            openChat(null, null, null, new ChatLocation(projectName, directory));
        }

        private boolean openProjectChat(CodexHistory.ProjectGroup group, Path directory) {
            if (!ready()) {
                return false;
            }
            openChat(null, null, group, new ChatLocation(group.name(), directory));
            return true;
        }

        private void switchProvider(AcpChat.Provider provider) {
            var chat = chatPanel;
            if (!ready() || chat == null || chatLocation == null) {
                return;
            }
            if (chat.hasConversation()) {
                if (Messages.showYesNoDialog(project,
                        "Create a branch with this chat’s history and continue in " + provider + "?",
                        "Switch Provider", "Fork Chat", "Cancel", Messages.getQuestionIcon()) == Messages.YES) {
                    openChat(openedSession, chat.sessionId(), null, chatLocation, provider);
                }
                return;
            }
            var draft = chat.draft();
            body.remove(chat.component());
            Disposer.dispose(chat);
            chatPanel = null;
            provider.remember();
            showChat(null, chat.projectId(), chatLocation, draft, "", provider);
            chatPanel.focusPrompt();
        }

        private void openChat(CodexHistory.Session saved, String forkSourceId, CodexHistory.ProjectGroup group,
                              ChatLocation location) {
            openChat(saved, forkSourceId, group, location, null);
        }

        private void openChat(CodexHistory.Session saved, String forkSourceId, CodexHistory.ProjectGroup group,
                              ChatLocation location, AcpChat.Provider forkProvider) {
            if (!CodexChatFolders.available(location.directory())) {
                setStatus("The chat working folder is unavailable. Choose a folder in Codex History.");
                return;
            }
            if (forkSourceId == null) {
                showChat(saved, group, location, AcpMessage.EMPTY);
                return;
            }

            var draft = forkSourceId.equals(activeThreadId()) && chatPanel != null
                    ? chatPanel.draft() : AcpMessage.EMPTY;
            var switchingChat = forkProvider == null ? null : chatPanel;
            if (switchingChat != null) {
                switchingChat.setBusy(true, "");
            }
            setBusy(true);
            setStatus("Forking Codex chat…");
            new Task.Backgroundable(project, "Fork Codex Chat", false) {
                private CodexHistory.Session branch;

                @Override
                public void run(ProgressIndicator indicator) {
                    try {
                        branch = CodexHistory.fork(location.directory(), forkSourceId,
                                forkProvider == null ? null : forkProvider.id());
                    } catch (IOException failure) {
                        throw new UncheckedIOException(failure);
                    }
                }

                @Override
                public void onSuccess() {
                    if (disposed || project.isDisposed()) {
                        return;
                    }
                    var directory = CodexChatFolders.absolutePath(branch.cwd());
                    var branchLocation = CodexChatFolders.available(directory)
                            ? new ChatLocation(location.projectName(), directory) : location;
                    if (forkProvider != null) {
                        forkProvider.remember();
                    }
                    showChat(branch, null, branchLocation, draft);
                    finishWithStatus("");
                }

                @Override
                public void onThrowable(Throwable failure) {
                    var detail = failure instanceof UncheckedIOException io ? io.getCause().getMessage() : failure.getMessage();
                    if (CodexHistory.accountMismatch(detail)) {
                        finishWithStatus("Codex blocked the fork. Sign in with the account or workspace that created this chat.");
                    } else {
                        finishWithStatus(detail == null ? "Could not fork the Codex chat." : detail);
                    }
                }

                @Override
                public void onFinished() {
                    if (switchingChat != null && !disposed && !project.isDisposed()) {
                        switchingChat.setBusy(false, "");
                    }
                }
            }.queue();
        }

        private record ChatLocation(String projectName, Path directory) {}

        private record CliSession(Disposable owner, AcpCli.Terminal terminal, CodexHistory.Session session,
                                  ChatLocation location, AcpChat.Provider provider, AcpChat emptyChat, AcpMessage draft) {}

        private void showHistory() {
            if (historyDialog != null && !historyDialog.isDisposed()) {
                historyDialog.getWindow().toFront();
                return;
            }
            historyDialog = new CodexHistoryDialog(project, this::openSavedChat, this::openProjectChat,
                    this::releaseLocalWriter, this::forgetDeletedChat, this::activeThreadId, this::refreshActiveChat);
            historyDialog.show();
            historyDialog.reload();
        }

        private void showLimits() {
            if (chatPanel != null) {
                limits.show(LimitsToolbarProvider.LimitsPopup.pointer(), chatPanel);
            }
        }

        private boolean openSavedChat(ChatDetails details, boolean fork) {
            if (!ready()) {
                return false;
            }
            var saved = details.session();
            var location = new ChatLocation(details.projectName(), details.directory());
            if (!fork && saved.id().equals(activeThreadId())) {
                refreshActiveChat(details);
                window.activate(null);
            } else {
                openChat(saved, fork ? saved.id() : null, null, location);
            }
            return true;
        }

        private boolean releaseLocalWriter(String threadId) {
            var removed = new AtomicBoolean();
            Runnable release = () -> {
                for (var opened : ProjectManager.getInstance().getOpenProjects()) {
                    if (opened.isDisposed()) {
                        continue;
                    }
                    var view = opened.getUserData(VIEW);
                    if (view != null && view.removeChat(threadId)) {
                        removed.set(true);
                    }
                }
            };
            var app = ApplicationManager.getApplication();
            if (app.isDispatchThread()) {
                release.run();
            } else {
                app.invokeAndWait(release, ModalityState.any());
            }
            return removed.get();
        }

        private void forgetDeletedChat(String threadId) {
            releaseLocalWriter(threadId);
        }

        private boolean removeChat(String threadId) {
            if (threadId.equals(activeThreadId()) && chatPanel != null) {
                body.remove(chatPanel.component());
                Disposer.dispose(chatPanel);
                chatPanel = null;
                if (ready()) {
                    openNewChat();
                }
                return true;
            }
            var previous = chats.remove(threadId);
            if (previous != null) {
                Disposer.dispose(previous);
                return true;
            }
            return false;
        }

        private void showVersions(Component component) {
            if (versionsDialog != null && !versionsDialog.isDisposed()) {
                if (versionsDialog.component == component) {
                    versionsDialog.getWindow().toFront();
                    return;
                }
                versionsDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
            }
            var dialog = new VersionsDialog(component);
            versionsDialog = dialog;
            dialog.show();
            loadReleases(component, dialog);
        }

        private void checkReleases() {
            for (var component : Component.values()) {
                loadReleases(component, null);
            }
        }

        private void loadReleases(Component component, VersionsDialog dialog) {
            var generation = installationGeneration;
            new Task.Backgroundable(project, "Check Codex " + component + " Releases", true) {
                private ManagedAgentRuntime.Releases releases;

                @Override
                public void run(ProgressIndicator indicator) {
                    try {
                        releases = runtime.releases(component, indicator, dialog != null);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new ProcessCanceledException(e);
                    } catch (IOException e) {
                        throw new UncheckedIOException(e);
                    }
                }

                @Override
                public void onSuccess() {
                    if (disposed || project.isDisposed() || generation != installationGeneration) {
                        return;
                    }
                    newestVersions.put(component, releases.available().isEmpty() ? null : releases.available().getFirst().version());
                    if (installedVersions == null || !ManagedAgentRuntime.isNewer(installedVersions.acp(), releases.installed().acp())) {
                        installedVersions = releases.installed();
                    }
                    ActivityTracker.getInstance().inc();
                    if (dialog != null && !dialog.isDisposed()) {
                        dialog.render(releases);
                    }
                }

                @Override
                public void onCancel() {
                    if (dialog != null) {
                        dialog.message("Loading canceled.");
                    }
                }

                @Override
                public void onThrowable(Throwable error) {
                    if (dialog != null) {
                        LOG.warn("Could not list Codex " + component + " releases", error);
                        dialog.message("Could not load Codex " + component + " releases.");
                    } else {
                        LOG.debug("Could not check for Codex " + component + " updates", error);
                    }
                }
            }.queue();
        }

        private boolean updateAvailable(Component component) {
            return installedVersions != null && ManagedAgentRuntime.isNewer(
                    newestVersions.get(component), installedVersions.version(component));
        }

        private DumbAwareAction pluginUpdateAction() {
            return new DumbAwareAction("Update Codex ACP Plugin", "Open the Codex ACP update in Plugins", PLUGIN_UPDATE_DOT) {
                @Override public ActionUpdateThread getActionUpdateThread() {
                    return ActionUpdateThread.EDT;
                }

                @Override public void update(AnActionEvent event) {
                    var state = InstalledPluginsState.getInstanceIfLoaded();
                    event.getPresentation().setEnabledAndVisible(!disposed && !project.isDisposed()
                            && state != null && state.hasNewerVersion(PLUGIN_ID));
                }

                @Override public void actionPerformed(AnActionEvent event) {
                    ShowSettingsUtil.getInstance().showSettingsDialog(project,
                            configurable -> configurable instanceof SearchableConfigurable searchable
                                    && "preferences.pluginManager".equals(searchable.getId()),
                            configurable -> {
                                var search = ((SearchableConfigurable) configurable).enableSearch(TITLE);
                                if (search != null) {
                                    search.run();
                                }
                            });
                }
            };
        }

        private static void paintUpdateDot(Graphics graphics, int x, int y) {
            var dot = (Graphics2D) graphics.create();
            try {
                dot.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                dot.setColor(UPDATE_DOT);
                int size = JBUI.scale(5);
                dot.fillOval(x, y, size, size);
            } finally {
                dot.dispose();
            }
        }

        private final class VersionAction extends DumbAwareAction implements CustomComponentAction {
            private final Component component;

            private VersionAction(Component component) {
                super(component.toString());
                this.component = component;
            }

            @Override
            public ActionUpdateThread getActionUpdateThread() {
                return ActionUpdateThread.EDT;
            }

            @Override
            public void update(AnActionEvent event) {
                var version = installedVersions == null ? null : installedVersions.version(component);
                var presentation = event.getPresentation();
                presentation.setVisible(component == Component.ACP || version != null);
                presentation.setText(version == null ? component.toString() : component + " " + version);
                presentation.setDescription(updateAvailable(component) ? "Codex " + component + " update available"
                        : "Codex " + component + " Versions");
                presentation.setEnabled(ready());
            }

            @Override
            public void actionPerformed(AnActionEvent event) {
                if (ready()) {
                    showVersions(component);
                }
            }

            @Override
            public JComponent createCustomComponent(Presentation presentation, String place) {
                var button = new JButton() {
                    @Override
                    protected void paintComponent(Graphics graphics) {
                        super.paintComponent(graphics);
                        if (updateAvailable(component)) {
                            paintUpdateDot(graphics, getWidth() - JBUI.scale(5) - JBUI.scale(5), JBUI.scale(3));
                        }
                    }
                };
                button.setFont(JBUI.Fonts.smallFont());
                button.setMargin(JBUI.insets(1, 6, 1, 11));
                button.addActionListener(event -> {
                    if (ready()) {
                        showVersions(component);
                    }
                });
                updateCustomComponent(button, presentation);
                return button;
            }

            @Override
            public void updateCustomComponent(JComponent component, Presentation presentation) {
                var button = (JButton) component;
                button.setText(presentation.getText());
                AcpTooltip.set(button, presentation.getDescription());
                button.setEnabled(presentation.isEnabled());
                button.repaint();
            }
        }

        private final class VersionsDialog extends DialogWrapper {
            private final Component component;
            private final JBLabel header = new JBLabel("Loading releases…");
            private final JPanel rows = new JPanel();

            private VersionsDialog(Component component) {
                super(project);
                this.component = component;
                setTitle("Codex " + component + " Versions");
                setModal(false);
                setOKButtonText("Close");
                init();
            }

            @Override
            protected Action[] createActions() {
                return new Action[]{getOKAction()};
            }

            @Override
            protected JComponent createCenterPanel() {
                rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
                var scroll = new JBScrollPane(rows);
                scroll.setPreferredSize(new Dimension(JBUI.scale(380), JBUI.scale(360)));
                var center = new JPanel(new BorderLayout(0, JBUI.scale(8)));
                center.add(header, BorderLayout.NORTH);
                center.add(scroll, BorderLayout.CENTER);
                return center;
            }

            private void message(String text) {
                if (!isDisposed()) {
                    header.setText(text);
                }
            }

            private void render(ManagedAgentRuntime.Releases releases) {
                var installed = releases.installed().version(component);
                var externalCli = component == Component.CLI && !ManagedAgentRuntime.managesCli();
                var heading = installed == null ? "Installed " + component + " version unavailable" : "Installed " + component + " " + installed;
                message(externalCli ? heading + " (set by CODEX_PATH)" : heading);
                for (var release : releases.available()) {
                    if (component == Component.CLI && !release.updateAvailable()) {
                        continue;
                    }
                    var row = new JPanel(new BorderLayout(JBUI.scale(10), 0));
                    row.setBorder(JBUI.Borders.empty(4, 8));
                    row.add(new JBLabel(release.version()), BorderLayout.CENTER);
                    if (release.updateAvailable() && !externalCli) {
                        var update = new JButton("Update");
                        update.addActionListener(event -> {
                            if (ready()) {
                                close(OK_EXIT_CODE);
                                prepare(component, release.version());
                            } else {
                                message("Wait for the current Codex operation to finish.");
                            }
                        });
                        row.add(update, BorderLayout.EAST);
                    }
                    row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
                    rows.add(row);
                }
                if (component == Component.CLI && installed != null && rows.getComponentCount() == 0) {
                    rows.add(new JBLabel("No newer stable releases available."));
                }
                rows.revalidate();
                rows.repaint();
            }
        }

        private void showChat(CodexHistory.Session session, CodexHistory.ProjectGroup group,
                              ChatLocation location, AcpMessage draft) {
            var provider = session == null ? AcpChat.Provider.preferred() : AcpChat.Provider.fromId(session.modelProvider());
            showChat(session, group == null ? null : group.id(), location, draft, session == null ? "" : session.id(), provider);
            if (session != null || group != null) {
                window.activate(null);
            }
        }

        private void showChat(CodexHistory.Session session, String projectId,
                              ChatLocation location, AcpMessage draft, String savedId, AcpChat.Provider provider) {
            if (settingsPopup != null) settingsPopup.close();
            if (chatPanel != null) {
                body.remove(chatPanel.component());
                var previousId = chatPanel.sessionId();
                if (previousId.isBlank()) {
                    Disposer.dispose(chatPanel);
                } else {
                    chats.put(previousId, chatPanel);
                }
            }
            openedSession = session;
            chatLocation = location;
            chatPanel = chats.remove(savedId);
            boolean start = chatPanel == null;
            if (start) {
                chatPanel = new AcpChat(project, location.directory(), savedId, projectId, provider,
                        this::switchProvider, ignored -> updateChatContext(), cli == null ? null : () -> openCli(true),
                        this::reconnectSettingsChat);
                Disposer.register(this, chatPanel);
            }
            chatPanel.setSourceDirectory(location.directory());
            if (!draft.isEmpty()) {
                chatPanel.setDraft(draft);
            }
            body.add(chatPanel.component(), BorderLayout.CENTER);
            body.revalidate();
            body.repaint();
            updateChatContext();
            setStatus("");
            if (start) {
                chatPanel.open();
            }
        }

        @Override
        public void dispose() {
            disposed = true;
            releaseTimer.stop();
            limits.close();
            if (settingsPopup != null) settingsPopup.close();
            HelpTooltip.dispose(chatContext);
            if (project.getUserData(VIEW) == this) {
                project.putUserData(VIEW, null);
            }
            if (historyDialog != null && !historyDialog.isDisposed()) {
                historyDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
            }
            if (versionsDialog != null && !versionsDialog.isDisposed()) {
                versionsDialog.close(DialogWrapper.CANCEL_EXIT_CODE);
            }
        }
    }
}
