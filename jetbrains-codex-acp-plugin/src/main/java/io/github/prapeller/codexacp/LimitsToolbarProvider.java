package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.ui.Messages;
import com.intellij.openapi.ui.popup.JBPopup;
import com.intellij.openapi.ui.popup.JBPopupFactory;
import com.intellij.ui.awt.RelativePoint;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;

import javax.swing.Box;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JPanel;
import javax.swing.JProgressBar;
import javax.swing.SwingUtilities;
import java.awt.BorderLayout;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.MouseInfo;
import java.awt.Point;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.regex.Pattern;

import static io.github.prapeller.codexacp.AcpSession.string;

final class LimitsToolbarProvider {
    static final String ACTION_TEXT = "Status";
    private static final Pattern LIMIT_ROW = Pattern.compile(
            "^\\*\\*([^\\r\\n]*\\b(?:5h|Weekly) limit):\\*\\* (-?\\d{1,3})% left[^\\r\\n]*",
            Pattern.MULTILINE | Pattern.CASE_INSENSITIVE);

    static final class LimitsPopup {
        private final Project project;
        private JBPopup popup;

        LimitsPopup(Project project) {
            this.project = project;
        }

        static Point pointer() {
            var pointer = MouseInfo.getPointerInfo();
            return pointer == null ? null : pointer.getLocation();
        }

        void show(Point anchor, AcpChat chat) {
            if (project.isDisposed()) {
                return;
            }
            if (popup != null && popup.isVisible()) {
                close();
                return;
            }

            var status = new StatusPanel(chat);
            var opened = JBPopupFactory.getInstance().createComponentPopupBuilder(status, null)
                    .setTitle("Status")
                    .setCancelOnClickOutside(true)
                    .createPopup();
            popup = opened;
            status.popup = opened;
            status.showMessage(chat.provider() == AcpChat.Provider.OLLAMA ? "Loading Ollama status…" : "Loading OpenAI status…");
            if (anchor == null) {
                opened.showCenteredInCurrentWindow(project);
            } else {
                opened.show(RelativePoint.fromScreen(anchor));
            }
            status.refresh("");
        }

        void close() {
            if (popup != null && !popup.isDisposed()) {
                popup.cancel();
            }
            popup = null;
        }

        private final class StatusPanel extends JPanel {
            private final AcpChat chat;
            private final JPanel overview = new JPanel();
            private final JBScrollPane scroll = new JBScrollPane(overview,
                    JBScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
            private final JButton signIn = new JButton("Sign In…");
            private final JButton signOut = new JButton("Sign Out");
            private final JPanel actions = new JPanel(new FlowLayout(FlowLayout.TRAILING, JBUI.scale(5), 0));
            private JBPopup popup;

            StatusPanel(AcpChat chat) {
                super(new BorderLayout(0, JBUI.scale(10)));
                this.chat = chat;
                setBorder(JBUI.Borders.empty(12));
                overview.setLayout(new BoxLayout(overview, BoxLayout.Y_AXIS));
                overview.setOpaque(false);
                scroll.setBorder(JBUI.Borders.empty());
                add(scroll, BorderLayout.CENTER);
                actions.add(signIn);
                actions.add(signOut);
                if (chat.provider() == AcpChat.Provider.CODEX) {
                    add(actions, BorderLayout.SOUTH);
                } else {
                    actions.setVisible(false);
                }

                signIn.addActionListener(event -> chat.showAuthMethods(signIn, this::awaitAuth));
                signOut.addActionListener(event -> {
                    if (Messages.showYesNoDialog(project, "Sign out of the Codex account shared with the Codex CLI?",
                            "Sign Out of Codex", Messages.getQuestionIcon()) == Messages.YES) {
                        awaitAuth(chat.signOut());
                    }
                });
            }

            void showMessage(String message) {
                overview.removeAll();
                var limits = chat.provider() == AcpChat.Provider.CODEX ? LIMIT_ROW.matcher(message) : null;
                int start = 0;
                while (limits != null && limits.find()) {
                    addStatusText(message.substring(start, limits.end()));
                    var remaining = new JProgressBar(0, 100);
                    remaining.setValue(Math.clamp(Integer.parseInt(limits.group(2)), 0, 100));
                    remaining.setAlignmentX(LEFT_ALIGNMENT);
                    remaining.getAccessibleContext().setAccessibleName(limits.group(1));
                    remaining.setMaximumSize(new Dimension(Integer.MAX_VALUE, remaining.getPreferredSize().height));
                    overview.add(remaining);
                    overview.add(Box.createVerticalStrut(JBUI.scale(4)));
                    start = limits.end();
                }
                addStatusText(message.substring(start));
                var height = Math.min(JBUI.scale(440), Math.max(JBUI.scale(36), overview.getPreferredSize().height));
                scroll.setPreferredSize(new Dimension(JBUI.scale(408), height));
                revalidate();
                overview.repaint();
                if (popup.isVisible()) {
                    popup.pack(true, true);
                }
            }

            private void addStatusText(String text) {
                if (text.isBlank()) {
                    return;
                }
                var pane = new AcpMarkdownPane();
                var width = JBUI.scale(388);
                pane.render(text.strip());
                pane.setSize(width, Short.MAX_VALUE);
                pane.setPreferredSize(new Dimension(width, pane.getPreferredSize().height));
                pane.setAlignmentX(LEFT_ALIGNMENT);
                overview.add(pane);
            }

            void refresh(String authError) {
                signIn.setEnabled(false);
                signOut.setEnabled(false);
                chat.accountStatus().whenComplete((result, failure) -> SwingUtilities.invokeLater(() -> {
                    if (popup.isDisposed() || project.isDisposed()) {
                        return;
                    }
                    if (failure != null) {
                        if (chat.provider() == AcpChat.Provider.OLLAMA) {
                            showMessage("Could not load Ollama status.\n\n" + errorMessage(failure));
                        } else {
                            showMessage("Could not load OpenAI status.\n\n" + errorMessage(failure));
                            signIn.setEnabled(chat.canSignIn());
                        }
                        return;
                    }
                    if (chat.provider() == AcpChat.Provider.OLLAMA) {
                        showMessage(formatOllama(result, authError));
                        return;
                    }
                    var signedIn = result.has("signedIn") && result.get("signedIn").getAsBoolean();
                    signIn.setEnabled(!signedIn && chat.canSignIn());
                    signOut.setEnabled(signedIn && chat.canChangeAccount());
                    showMessage(format(result, authError));
                }));
            }

            private void awaitAuth(CompletableFuture<JsonObject> operation) {
                signIn.setEnabled(false);
                signOut.setEnabled(false);
                operation.whenComplete((result, failure) -> SwingUtilities.invokeLater(() -> {
                    if (!popup.isDisposed() && !project.isDisposed()) {
                        refresh(failure == null ? "" : errorMessage(failure));
                    }
                }));
            }
        }

        private static String formatOllama(JsonObject result, String authError) {
            var lines = new StringBuilder();
            if (!authError.isBlank()) {
                lines.append(authError).append("\n\n");
            }
            var local = string(result, "localContext");
            if (!local.isBlank()) {
                var settings = local.indexOf("**Directory:** ");
                if (settings > 0) {
                    lines.append(local, 0, settings).append('\n');
                }
            }
            return lines.append(string(result, "message")).toString();
        }

        private static String format(JsonObject result, String authError) {
            var lines = new StringBuilder();
            if (!authError.isBlank()) {
                lines.append(authError).append("\n\n");
            }
            if (!result.has("hasSessionDetails") || !result.get("hasSessionDetails").getAsBoolean()) {
                lines.append("**Account:** ").append(string(result, "account")).append("  \n");
                lines.append(string(result, "localContext")).append('\n');
            }
            var workspace = string(result, "workspace");
            if (!workspace.isBlank()) {
                lines.append("**Workspace:** ").append(workspace).append("  \n");
            }
            return lines.append(string(result, "message")).toString();
        }

        private static String errorMessage(Throwable failure) {
            var error = failure instanceof CompletionException wrapped && wrapped.getCause() != null
                    ? wrapped.getCause() : failure;
            var message = error.getMessage();
            return message == null || message.isBlank() ? "Codex request failed." : message;
        }
    }
}
