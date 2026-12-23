package io.github.prapeller.codexacp;

import com.google.gson.JsonObject;
import com.intellij.icons.AllIcons;
import com.intellij.ide.BrowserUtil;
import com.intellij.openapi.fileEditor.OpenFileDescriptor;
import com.intellij.openapi.project.Project;
import com.intellij.openapi.vfs.LocalFileSystem;
import com.intellij.ui.AnimatedIcon;
import com.intellij.ui.JBColor;
import com.intellij.ui.components.ActionLink;
import com.intellij.ui.components.JBLabel;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.ui.components.JBTextArea;
import com.intellij.util.IconUtil;
import com.intellij.util.ui.JBUI;

import javax.swing.BorderFactory;
import javax.swing.BoxLayout;
import javax.swing.JButton;
import javax.swing.JLayeredPane;
import javax.swing.JPanel;
import javax.swing.JScrollBar;
import javax.swing.Scrollable;
import javax.swing.SwingUtilities;
import javax.swing.Timer;
import javax.swing.event.HyperlinkEvent;
import javax.swing.text.DefaultCaret;
import java.awt.BorderLayout;
import java.awt.Component;
import java.awt.Dimension;
import java.awt.EventQueue;
import java.awt.Font;
import java.awt.Graphics;
import java.awt.Graphics2D;
import java.awt.GridBagLayout;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.event.ActionListener;
import java.awt.event.KeyEvent;
import java.awt.event.MouseEvent;
import java.awt.event.MouseWheelEvent;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.github.prapeller.codexacp.AcpSession.array;
import static io.github.prapeller.codexacp.AcpSession.object;
import static io.github.prapeller.codexacp.AcpSession.string;

final class AcpTranscript extends JLayeredPane {
    static final JBColor CHAT_BACKGROUND = new JBColor(0xffffff, 0x1e1f22);
    private static final JBColor USER_BACKGROUND = new JBColor(0xe9ebef, 0x32353b);
    private static final JBColor SYSTEM_BACKGROUND = new JBColor(0xffe6ed, 0x4a2d38);
    private static final JBColor TOOL_OUTPUT_BACKGROUND = new JBColor(0xf6f8fa, 0x26282d);
    private static final JBColor COMMAND_FOREGROUND = JBColor.namedColor("Link.activeForeground",
            new JBColor(0x315fbd, 0x7aa7ff));
    private static final JBColor CARD_OUTLINE = new JBColor(0xcfd7e2, 0x454954);
    private static final javax.swing.Icon TOOL_FAILED = IconUtil.colorize(AllIcons.General.Close,
            new JBColor(0xdb3b4b, 0xf75464), false, false);
    private static final int CARD_SIDE_MARGIN = 12;
    private static final int TRAILING_GAP = 72;
    private static final Pattern FILE_LINE = Pattern.compile("(?::([1-9][0-9]*)(?::[0-9]+)?|#L([1-9][0-9]*)(?:-L[0-9]+)?)$");
    private final Project project;
    private final Path directory;
    private final Supplier<Path> sourceDirectory;
    private final Consumer<String> rewind;
    private final Predicate<List<AcpDiff>> restore;
    private final JPanel rows = new JPanel();
    private final JBScrollPane scroll = new JBScrollPane();
    private final JButton jumpToLatest = new JButton(AllIcons.General.ArrowDown);
    private final JPanel working = new JPanel(new BorderLayout(JBUI.scale(8), 0));
    private final JBLabel progress = new JBLabel();
    private final ActionLink retry = new ActionLink("Reconnect and retry");
    private final List<Row> entries = new ArrayList<>();
    private final HashMap<String, Row> messageIds = new HashMap<>();
    private final HashMap<String, ToolCard> tools = new HashMap<>();
    private Row lastMessage;
    private Row lastPrompt;
    private TurnChanges turn;
    private boolean readingHistory = true;
    private boolean closed;
    private boolean followLatest = true;
    private boolean scrollPending;
    private int viewportWidth;
    private int scrollValue;

    AcpTranscript(Project project, Path directory, Supplier<Path> sourceDirectory, Consumer<String> rewind,
                        Predicate<List<AcpDiff>> restore, Runnable retryPrompt) {
        this.project = project;
        this.directory = directory;
        this.sourceDirectory = sourceDirectory;
        this.rewind = rewind;
        this.restore = restore;
        rows.setOpaque(false);
        rows.setLayout(new BoxLayout(rows, BoxLayout.Y_AXIS));
        var container = new TranscriptColumn();
        container.setBackground(CHAT_BACKGROUND);
        container.setBorder(JBUI.Borders.emptyBottom(TRAILING_GAP));
        container.add(rows, BorderLayout.NORTH);
        scroll.setBorder(JBUI.Borders.empty());
        scroll.setHorizontalScrollBarPolicy(JBScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setViewportView(container);
        scroll.getViewport().setBackground(CHAT_BACKGROUND);
        add(scroll, DEFAULT_LAYER);

        jumpToLatest.setMargin(JBUI.emptyInsets());
        jumpToLatest.setRequestFocusEnabled(false);
        AcpTooltip.set(jumpToLatest, "Jump to latest message");
        jumpToLatest.getAccessibleContext().setAccessibleName("Jump to latest message");
        jumpToLatest.setVisible(false);
        jumpToLatest.addActionListener(event -> {
            followLatest = true;
            scrollToBottom();
        });
        add(jumpToLatest, PALETTE_LAYER);

        working.setBackground(CHAT_BACKGROUND);
        working.setBorder(JBUI.Borders.empty(2, 6));
        progress.setIcon(AnimatedIcon.Big.INSTANCE);
        progress.setIconTextGap(JBUI.scale(8));
        retry.addActionListener(event -> retryPrompt.run());
        AcpTooltip.set(retry, "Stop this request and resend it only if Codex has not started responding");
        working.add(progress, BorderLayout.CENTER);
        working.add(retry, BorderLayout.EAST);
        working.setVisible(false);
        add(working, PALETTE_LAYER);

        var viewport = scroll.getViewport();
        viewport.addChangeListener(event -> {
            int width = viewport.getWidth();
            if (width != viewportWidth) {
                viewportWidth = width;
                for (var entry : entries) {
                    entry.invalidate();
                }
                rows.revalidate();
            }
            layoutWorkingIndicator();
        });
        var model = scroll.getVerticalScrollBar().getModel();
        scrollValue = model.getValue();
        model.addChangeListener(event -> updateScrollState());
        scroll.addMouseWheelListener(event -> {
            if (event.getPreciseWheelRotation() < 0 && !event.isShiftDown() && model.getValue() > model.getMinimum()) {
                followLatest = false;
            }
        });
    }

    @Override public Dimension getPreferredSize() { return scroll.getPreferredSize(); }

    @Override public Dimension getMinimumSize() { return scroll.getMinimumSize(); }

    @Override public void doLayout() {
        scroll.setBounds(0, 0, getWidth(), getHeight());
        int size = JBUI.scale(28);
        int margin = JBUI.scale(8);
        jumpToLatest.setBounds(Math.max(0, (getWidth() - size) / 2),
                Math.max(0, getHeight() - size - margin), size, size);
        layoutWorkingIndicator();
    }

    private void layoutWorkingIndicator() {
        var indicatorSize = working.getPreferredSize();
        var viewport = scroll.getViewport();
        int extraSpace = Math.max(0, viewport.getHeight() - viewport.getViewSize().height);
        int gap = JBUI.scale(TRAILING_GAP) + extraSpace;
        int top = getHeight() - (gap + indicatorSize.height) / 2;
        if (jumpToLatest.isVisible()) {
            top = Math.min(top, jumpToLatest.getY() - indicatorSize.height - JBUI.scale(4));
        }
        int width = Math.min(getWidth(), indicatorSize.width);
        working.setBounds((getWidth() - width) / 2, Math.max(0, top), width, indicatorSize.height);
    }

    void setWorking(String text, boolean canRetry) {
        if (text.isEmpty()) {
            working.setVisible(false);
            return;
        }
        progress.setText(text);
        retry.setVisible(canRetry);
        layoutWorkingIndicator();
        working.setVisible(true);
    }

    void update(JsonObject update) {
        var type = string(update, "sessionUpdate");
        switch (type) {
            case "user_message_chunk", "agent_message_chunk", "agent_thought_chunk" -> content(update, type);
            case "tool_call", "tool_call_update" -> tool(update);
            case "cursor_update" -> cursor(update);
            case "notice" -> systemMessage(string(update, "message"));
            case "session_message_chunk" -> systemMessage(string(object(update, "content"), "text"));
            case "plan" -> {
                var text = new StringBuilder();
                for (var entry : array(update, "entries")) {
                    if (entry instanceof JsonObject item) {
                        text.append("- ").append(string(item, "content")).append(" (")
                                .append(string(item, "status")).append(")\n");
                    }
                }
                if (!text.isEmpty()) {
                    add("Plan", text.toString(), false);
                }
            }
            default -> { }
        }
    }

    void systemMessage(String message) {
        if (message.isBlank()) {
            return;
        }
        var row = add("System", "", false);
        row.stop();
        row.remove(row.controls);
        row.remove(row.markdownPane);
        row.messageBackground = SYSTEM_BACKGROUND;
        row.setBorder(JBUI.Borders.empty(10, 23));
        var text = new AcpMessagePane(project, directory, null);
        text.setEditable(false);
        text.setOpaque(false);
        text.setBorder(JBUI.Borders.empty());
        text.setText(message);
        row.add(text, BorderLayout.CENTER);
        row.repaint();
    }

    void userPrompt(AcpMessage message, AcpMessage display) {
        lastPrompt = add("You", "", true);
        if (message != display) lastPrompt.originalPrompt = message;
        lastPrompt.plainPane.setMessage(display);
        lastPrompt.revalidate();
        turn = new TurnChanges(lastPrompt);
        followLatest = true;
        updateScrollState();
    }

    void historyLoaded() {
        finishTurn("Done", "");
        readingHistory = false;
    }

    void finishTurn(String heading, String rewindCursor) {
        var finished = turn;
        turn = null;
        if (finished == null) {
            return;
        }
        var changes = new LinkedHashMap<Path, AcpDiff>();
        for (var tool : finished.tools) {
            if ("in_progress".equals(tool.status)) {
                tool.status = "interrupted";
                tool.updateTitle();
            }
            if ("completed".equals(tool.status)) {
                tool.diffs.forEach((path, diff) -> changes.merge(path, diff, AcpDiff::followedBy));
                if (tool.editsFiles && (tool.diffs.isEmpty() || !tool.fileLocations.isEmpty())) {
                    finished.prompt.missingFileChanges = true;
                }
            }
        }
        finished.prompt.fileChanges = changes.values().stream().filter(AcpTranscript::hasFileChange).toList();
        if (!rewindCursor.isBlank()) {
            finished.prompt.setCursor(rewindCursor);
        }
        finished.prompt.finish();
        if (!changes.isEmpty()) {
            addChangeSummary(heading, List.copyOf(changes.values()), finished.prompt);
        }
    }

    void reviewDiff(String toolId, AcpDiff diff) {
        var card = toolCard(toolId);
        if ("Tool".equals(card.title)) {
            card.title = "Editing files";
            card.updateTitle();
        }
        card.permissionDiffPaths.add(diff.path());
        card.addDiff(diff);
        lastMessage = null;
    }

    private static boolean hasFileChange(AcpDiff diff) {
        return !diff.canRestore() || !Objects.equals(diff.before(), diff.after());
    }

    private void addChangeSummary(String heading, List<AcpDiff> changes, Row prompt) {
        var summary = add(heading, "", false);
        summary.remove(summary.markdownPane);
        summary.setBorder(transcriptCardBorder());
        if ("Done".equals(heading)) {
            summary.title.setIcon(AllIcons.General.InspectionsOK);
        }
        var diskChanges = prompt.fileChanges;
        if (!diskChanges.isEmpty()) {
            var rollback = rollbackButton("Roll Back File Changes");
            if (prompt.missingFileChanges || diskChanges.stream().anyMatch(diff -> !diff.canRestore())) {
                rollback.setEnabled(false);
                AcpTooltip.set(rollback, "File rollback requires the original and updated file contents for every change.");
            }
            rollback.addActionListener(event -> {
                if (restore.test(diskChanges)) {
                    prompt.fileChanges = List.of();
                    rollback.setEnabled(false);
                    AcpTooltip.set(rollback, "File changes rolled back.");
                    rollback.getAccessibleContext().setAccessibleName("File changes rolled back.");
                }
            });
            summary.controls.add(rollback, BorderLayout.EAST);
        }
        var files = new JBLabel("Changed Files (" + changes.size() + ")");
        files.setFont(JBUI.Fonts.smallFont().deriveFont(java.awt.Font.BOLD));
        files.setBorder(JBUI.Borders.empty(3, 0, 3, 0));
        summary.links.add(files);
        for (var diff : changes) {
            var fileRow = diff.fileRow(project, sourceDirectory.get());
            fileRow.setAlignmentX(LEFT_ALIGNMENT);
            summary.links.add(fileRow);
        }
        lastMessage = null;
    }

    private static JButton rollbackButton(String name) {
        var button = new JButton(AllIcons.Actions.Rollback);
        button.setPreferredSize(JBUI.size(20, 20));
        button.setMargin(JBUI.emptyInsets());
        button.setBorder(JBUI.Borders.empty());
        button.setContentAreaFilled(false);
        AcpTooltip.set(button, name);
        button.getAccessibleContext().setAccessibleName(name);
        return button;
    }

    static javax.swing.border.Border cardBorder() {
        return BorderFactory.createCompoundBorder(BorderFactory.createLineBorder(CARD_OUTLINE, JBUI.scale(1), true),
                JBUI.Borders.empty(6, 9));
    }

    private static javax.swing.border.Border transcriptCardBorder() {
        return BorderFactory.createCompoundBorder(JBUI.Borders.empty(4, CARD_SIDE_MARGIN), cardBorder());
    }

    static void styleCommandText(JBTextArea text) {
        styleToolText(text);
        text.setForeground(COMMAND_FOREGROUND);
    }

    private static void styleToolText(JBTextArea text) {
        text.setFont(JBUI.Fonts.label());
        text.setBackground(TOOL_OUTPUT_BACKGROUND);
        text.setBorder(JBUI.Borders.empty(7, 9));
    }

    private static JPanel toolSection(String title, JBTextArea text) {
        var heading = new JBLabel(title);
        heading.setFont(JBUI.Fonts.smallFont().deriveFont(Font.BOLD));
        heading.setBorder(JBUI.Borders.empty(6, 9, 0, 9));
        var section = new JPanel(new BorderLayout());
        section.setBackground(TOOL_OUTPUT_BACKGROUND);
        section.add(heading, BorderLayout.NORTH);
        section.add(text, BorderLayout.CENTER);
        section.setVisible(false);
        return section;
    }

    List<AcpDiff> fileChangesSince(String cursor) throws IOException {
        var changes = new LinkedHashMap<Path, AcpDiff>();
        boolean found = false;
        for (var row : entries) {
            found = found || cursor.equals(row.cursor);
            if (found) {
                if (row.missingFileChanges) {
                    throw new IOException("Rollback requires a saved diff for every file edited since this message.");
                }
                for (var change : row.fileChanges) {
                    changes.merge(change.path(), change, AcpDiff::followedBy);
                }
            }
        }
        if (!found) {
            throw new IOException("Could not find the message to roll back.");
        }
        return changes.values().stream().filter(AcpTranscript::hasFileChange).toList();
    }

    AcpMessage rewindTo(String cursor) {
        for (int i = 0; i < entries.size(); i++) {
            var row = entries.get(i);
            if (cursor.equals(row.cursor)) {
                var removed = new ArrayList<>(entries.subList(i, entries.size()));
                entries.subList(i, entries.size()).clear();
                removed.forEach(entry -> {
                    entry.stop();
                    rows.remove(entry);
                });
                messageIds.values().removeAll(removed);
                tools.values().removeIf(tool -> removed.contains(tool.row));
                lastMessage = null;
                lastPrompt = null;
                rows.revalidate();
                rows.repaint();
                if (row.originalPrompt != null) return row.originalPrompt;
                return row.plainPane == null ? AcpMessage.EMPTY : row.plainPane.message();
            }
        }
        return AcpMessage.EMPTY;
    }

    private void content(JsonObject update, String kind) {
        var id = string(update, "messageId");
        var content = object(update, "content");
        if (content == null) {
            return;
        }
        var user = "user_message_chunk".equals(kind);
        var label = switch (kind) {
            case "user_message_chunk" -> "You";
            case "agent_thought_chunk" -> "Reasoning";
            default -> "Codex";
        };

        var row = id.isEmpty() ? lastMessage : messageIds.get(id);
        if (row == null || !row.label.equals(label)) {
            if (user && readingHistory) {
                finishTurn("Done", "");
            }
            row = add(label, "", user);
            if (user && readingHistory) {
                turn = new TurnChanges(row);
            }
            if (!id.isEmpty()) {
                messageIds.put(id, row);
            }
        }
        if (user) {
            lastPrompt = row;
        }
        switch (string(content, "type")) {
            case "text" -> {
                var text = string(content, "text");
                var attachment = user ? AcpAttachment.fromSavedLink(text) : null;
                if (attachment != null) {
                    row.addAttachment(attachment);
                } else {
                    row.append(text);
                }
            }
            case "resource_link" -> {
                if (user) {
                    row.addAttachment(AcpAttachment.fromContent(content));
                } else {
                    row.addLink(string(content, "name"), string(content, "uri"));
                }
            }
            case "resource" -> {
                if (user) {
                    row.addAttachment(AcpAttachment.fromContent(content));
                } else {
                    var uri = string(object(content, "resource"), "uri");
                    row.addLink(uri, uri);
                }
            }
            case "image" -> row.addImage(content);
            case "audio" -> row.append("\n[Audio]\n");
            default -> { }
        }
        lastMessage = row;
    }

    private void cursor(JsonObject update) {
        if (object(object(update, "capabilities"), "rewind") == null
                && object(object(update, "_meta"), "codexAcpRewind") == null) {
            return;
        }
        var anchor = object(update, "anchor");
        var id = string(update, "cursorId");
        var row = "user_message".equals(string(anchor, "type")) && "before".equals(string(anchor, "position"))
                ? messageIds.get(string(anchor, "messageId")) : lastPrompt;
        if (row != null && row.rollback != null && !id.isBlank()) {
            row.setCursor(id);
        }
    }

    private void tool(JsonObject update) {
        var id = string(update, "toolCallId");
        if (!id.isBlank()) {
            toolCard(id).update(update);
        }
        lastMessage = null;
    }

    private ToolCard toolCard(String id) {
        var card = tools.computeIfAbsent(id, ignored -> new ToolCard());
        if (turn != null) {
            turn.tools.add(card);
        }
        return card;
    }

    private final class TurnChanges {
        private final Row prompt;
        private final LinkedHashSet<ToolCard> tools = new LinkedHashSet<>();

        TurnChanges(Row prompt) { this.prompt = prompt; }
    }

    private Row add(String label, String text, boolean plain) {
        var row = new Row(label, plain);
        entries.add(row);
        rows.add(row);
        lastMessage = row;
        row.append(text);
        return row;
    }

    private void updateScrollState() {
        if (closed) {
            return;
        }
        var bar = scroll.getVerticalScrollBar();
        int value = bar.getValue();
        boolean atBottom = value >= bar.getMaximum() - bar.getVisibleAmount();
        if (atBottom) {
            followLatest = true;
        } else if (value != scrollValue && isUserScroll(bar)) {
            followLatest = false;
        }
        scrollValue = value;
        boolean showJump = !followLatest && !atBottom;
        if (jumpToLatest.isVisible() != showJump) {
            jumpToLatest.setVisible(showJump);
            layoutWorkingIndicator();
        }
        if (followLatest && !atBottom && !scrollPending) {
            scrollPending = true;
            SwingUtilities.invokeLater(() -> {
                scrollPending = false;
                if (!closed && followLatest) {
                    scrollToBottom();
                }
            });
        }
    }

    private boolean isUserScroll(JScrollBar bar) {
        if (bar.getValueIsAdjusting()) {
            return true;
        }
        var event = EventQueue.getCurrentEvent();
        if (event == null || !(event.getSource() instanceof Component source)
                || !SwingUtilities.isDescendingFrom(source, scroll)) {
            return false;
        }
        return switch (event) {
            case MouseWheelEvent ignored -> true;
            case MouseEvent ignored -> SwingUtilities.isDescendingFrom(source, bar);
            case KeyEvent key -> switch (key.getKeyCode()) {
                case KeyEvent.VK_UP, KeyEvent.VK_DOWN, KeyEvent.VK_PAGE_UP, KeyEvent.VK_PAGE_DOWN,
                        KeyEvent.VK_HOME, KeyEvent.VK_END -> true;
                default -> false;
            };
            default -> false;
        };
    }

    private void scrollToBottom() {
        var bar = scroll.getVerticalScrollBar();
        bar.setValue(bar.getMaximum() - bar.getVisibleAmount());
    }

    private void navigate(String destination) {
        if (destination.isBlank()) {
            return;
        }
        try {
            if (destination.startsWith("https://") || destination.startsWith("http://")) {
                BrowserUtil.browse(URI.create(destination));
                return;
            }
            var matcher = FILE_LINE.matcher(destination);
            int line = 0;
            if (matcher.find()) {
                line = Integer.parseInt(matcher.group(1) == null ? matcher.group(2) : matcher.group(1)) - 1;
                destination = destination.substring(0, matcher.start());
            }
            var path = destination.startsWith("file:") ? Path.of(URI.create(destination)) : directory.resolve(destination);
            var file = LocalFileSystem.getInstance().refreshAndFindFileByNioFile(path.normalize());
            if (file != null && !file.isDirectory() && !project.isDisposed()) {
                new OpenFileDescriptor(project, file, line, 0).navigate(true);
            }
        } catch (IllegalArgumentException ignored) {
            // An unrecognized citation remains visible in the message.
        }
    }

    void close() {
        closed = true;
        setWorking("", false);
        entries.forEach(Row::stop);
    }

    private static final class TranscriptColumn extends JPanel implements Scrollable {
        TranscriptColumn() {
            super(new BorderLayout());
        }

        @Override public Dimension getPreferredScrollableViewportSize() { return getPreferredSize(); }
        @Override public boolean getScrollableTracksViewportWidth() { return true; }
        @Override public boolean getScrollableTracksViewportHeight() { return false; }
        @Override public int getScrollableUnitIncrement(Rectangle visible, int orientation, int direction) {
            return JBUI.scale(18);
        }
        @Override public int getScrollableBlockIncrement(Rectangle visible, int orientation, int direction) {
            return Math.max(getScrollableUnitIncrement(visible, orientation, direction), visible.height - JBUI.scale(18));
        }
    }

    private final class Row extends JPanel {
        private final String label;
        private final StringBuilder text = new StringBuilder();
        private final JPanel controls = new JPanel(new BorderLayout());
        private final JPanel links = new JPanel();
        private final JBLabel title;
        private final Timer renderTimer;
        private final AcpMarkdownPane markdownPane;
        private final AcpMessagePane plainPane;
        private AcpMessage originalPrompt;
        private final JButton rollback;
        private String cursor = "";
        private List<AcpDiff> fileChanges = List.of();
        private boolean missingFileChanges;
        private JBColor messageBackground;

        Row(String label, boolean plain) {
            super(new BorderLayout(plain ? JBUI.scale(8) : 0, JBUI.scale(4)));
            this.label = label;
            setOpaque(false);
            setBorder(plain ? JBUI.Borders.empty(13, 24) : JBUI.Borders.empty(9, CARD_SIDE_MARGIN));
            setAlignmentX(LEFT_ALIGNMENT);
            links.setLayout(new BoxLayout(links, BoxLayout.Y_AXIS));
            controls.setOpaque(false);
            links.setOpaque(false);
            title = new JBLabel(label);
            title.putClientProperty("html.disable", true);
            title.setFont(JBUI.Fonts.smallFont().deriveFont(java.awt.Font.BOLD));
            controls.add(title, BorderLayout.WEST);
            if (!plain) {
                add(controls, BorderLayout.NORTH);
                add(links, BorderLayout.SOUTH);
            }
            if (plain) {
                messageBackground = USER_BACKGROUND;
                plainPane = new AcpMessagePane(project, directory, null);
                plainPane.setEditable(false);
                plainPane.setOpaque(false);
                plainPane.setBorder(JBUI.Borders.empty(2, 0));
                markdownPane = null;
                add(plainPane, BorderLayout.CENTER);
                rollback = rollbackButton("Roll Back Chat and Files");
                rollback.setVisible(false);
                rollback.addActionListener(event -> rewind.accept(cursor));
                var actions = new JPanel(new GridBagLayout());
                actions.setOpaque(false);
                actions.setPreferredSize(rollback.getPreferredSize());
                actions.add(rollback);
                add(actions, BorderLayout.EAST);
            } else {
                plainPane = null;
                rollback = null;
                markdownPane = new AcpMarkdownPane();
                markdownPane.addHyperlinkListener(event -> {
                    if (event.getEventType() == HyperlinkEvent.EventType.ACTIVATED) {
                        navigate(event.getDescription());
                    }
                });
                add(markdownPane, BorderLayout.CENTER);
            }
            renderTimer = new Timer(70, ignored -> render());
            renderTimer.setRepeats(false);
        }

        void append(String delta) {
            if (plainPane != null) {
                plainPane.appendText(delta);
                return;
            }
            text.append(delta);
            if (!renderTimer.isRunning()) {
                renderTimer.start();
            }
        }

        void addLink(String label, String url) {
            if (!url.isBlank()) {
                var link = new ActionLink(label.isBlank() ? url : label, (ActionListener) event -> navigate(url));
                link.putClientProperty("html.disable", true);
                links.add(link);
            }
        }

        void addImage(JsonObject content) {
            var attachment = AcpAttachment.fromContent(content);
            if (attachment == null) {
                append("[Image]");
            } else {
                addAttachment(attachment);
            }
        }

        void addAttachment(AcpAttachment attachment) {
            if (attachment == null) {
                return;
            }
            if (plainPane != null) {
                plainPane.appendAttachment(attachment);
            } else {
                var preview = AcpMessagePane.attachmentButton(project, directory, attachment);
                preview.setAlignmentX(LEFT_ALIGNMENT);
                links.add(preview);
                revalidate();
            }
        }

        void setCursor(String value) {
            cursor = value;
            rollback.setEnabled(true);
            AcpTooltip.set(rollback, "Roll Back Chat and Files");
        }

        void finish() {
            if (cursor.isEmpty()) {
                rollback.setEnabled(false);
                AcpTooltip.set(rollback, "Codex did not provide a rewind point for this message.");
            }
            rollback.setVisible(true);
        }

        private void render() {
            markdownPane.render(text.toString());
        }

        void stop() {
            renderTimer.stop();
        }

        @Override protected void paintComponent(Graphics graphics) {
            super.paintComponent(graphics);
            if (messageBackground != null) {
                var painter = (Graphics2D) graphics.create();
                try {
                    int horizontalMargin = JBUI.scale(12);
                    int verticalMargin = JBUI.scale(4);
                    int arc = JBUI.scale(12);
                    painter.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
                    painter.setColor(messageBackground);
                    painter.fillRoundRect(horizontalMargin, verticalMargin, getWidth() - horizontalMargin * 2,
                            getHeight() - verticalMargin * 2, arc, arc);
                } finally {
                    painter.dispose();
                }
            }
        }

        @Override public Dimension getPreferredSize() {
            if (plainPane == null || viewportWidth <= 0) {
                return super.getPreferredSize();
            }
            var insets = getInsets();
            var layout = (BorderLayout) getLayout();
            var actions = layout.getLayoutComponent(BorderLayout.EAST).getPreferredSize();
            int contentWidth = viewportWidth - insets.left - insets.right - actions.width - layout.getHgap();
            int height = Math.max(plainPane.preferredHeightAtWidth(contentWidth), actions.height);
            return new Dimension(viewportWidth, insets.top + height + insets.bottom);
        }

        @Override
        public Dimension getMaximumSize() {
            return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
        }
    }

    private final class ToolCard {
        private record FileCard(JPanel component, JBLabel status) {}

        private final Row row = add("Tool", "", false);
        private final JPanel details = new JPanel(new BorderLayout(0, JBUI.scale(5)));
        private final JBTextArea commandText = new JBTextArea();
        private final JBTextArea output = new JBTextArea();
        private final JPanel commandSection;
        private final JPanel outputSection;
        private final ActionLink toggle = new ActionLink("Tool", (ActionListener) event -> toggleDetails());
        private final JBLabel statusMark = new JBLabel();
        private String title = "Tool";
        private String status = "";
        private boolean hasDetails;
        private boolean editsFiles;
        private final LinkedHashMap<Path, AcpDiff> diffs = new LinkedHashMap<>();
        private final HashMap<Path, FileCard> fileRows = new HashMap<>();
        private final HashMap<Path, ActionLink> fileLocations = new HashMap<>();
        private final LinkedHashSet<Path> permissionDiffPaths = new LinkedHashSet<>();

        ToolCard() {
            commandText.setEditable(false);
            commandText.setLineWrap(true);
            commandText.setWrapStyleWord(true);
            commandText.getAccessibleContext().setAccessibleName("Command");
            styleCommandText(commandText);
            output.setEditable(false);
            output.setLineWrap(true);
            output.setWrapStyleWord(true);
            output.getAccessibleContext().setAccessibleName("Output");
            styleToolText(output);
            if (output.getCaret() instanceof DefaultCaret caret) {
                caret.setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
            }
            toggle.putClientProperty("html.disable", true);
            toggle.setFont(JBUI.Fonts.label());
            toggle.setIcon(AllIcons.General.ChevronRight);
            toggle.setVisible(false);
            row.title.setFont(JBUI.Fonts.label());
            var header = new JPanel(new BorderLayout());
            header.setOpaque(false);
            header.add(toggle, BorderLayout.NORTH);
            header.add(row.title, BorderLayout.CENTER);
            statusMark.setBorder(JBUI.Borders.emptyRight(4));
            statusMark.setVisible(false);
            row.controls.removeAll();
            row.controls.add(statusMark, BorderLayout.WEST);
            row.controls.add(header, BorderLayout.CENTER);
            row.remove(row.markdownPane);
            details.setOpaque(false);
            commandSection = toolSection("> Command", commandText);
            outputSection = toolSection("Output", output);
            details.add(commandSection, BorderLayout.NORTH);
            details.add(outputSection, BorderLayout.CENTER);
            details.setVisible(false);
            row.add(details, BorderLayout.CENTER);
        }

        private void toggleDetails() {
            boolean expanded = !details.isVisible();
            details.setVisible(expanded);
            toggle.setIcon(expanded ? AllIcons.General.ChevronDown : AllIcons.General.ChevronRight);
            AcpTooltip.set(toggle, expanded ? "Collapse details" : "Expand details");
            row.revalidate();
            row.repaint();
        }

        void updateTitle() {
            var icon = switch (status) {
                case "in_progress" -> AnimatedIcon.Default.INSTANCE;
                case "completed" -> AllIcons.General.InspectionsOK;
                case "failed", "interrupted" -> TOOL_FAILED;
                default -> null;
            };
            var label = icon != null || status.isBlank() ? title : title + " · " + status.replace('_', ' ');
            var hint = switch (status) {
                case "in_progress" -> "Running";
                case "completed" -> "Completed";
                case "failed" -> "Failed";
                case "interrupted" -> "Interrupted";
                default -> null;
            };
            statusMark.setIcon(icon);
            AcpTooltip.set(statusMark, hint);
            statusMark.getAccessibleContext().setAccessibleName(hint);
            statusMark.setVisible(icon != null);
            toggle.setText(label);
            row.title.setText(label);
        }

        private void refreshFileCards() {
            row.controls.setVisible(fileRows.isEmpty() || hasDetails);
            for (var file : fileRows.values()) {
                var mark = file.status();
                switch (status) {
                    case "completed" -> {
                        mark.setIcon(AllIcons.General.InspectionsOK);
                        AcpTooltip.set(mark, "Patch applied");
                    }
                    case "failed" -> {
                        mark.setIcon(AllIcons.General.Error);
                        AcpTooltip.set(mark, "Patch failed or was declined");
                    }
                    default -> {
                        mark.setIcon(null);
                        AcpTooltip.set(mark, null);
                    }
                }
                mark.getAccessibleContext().setAccessibleName(AcpTooltip.text(mark));
                mark.setVisible(mark.getIcon() != null);
            }
        }

        void addDiff(AcpDiff diff) {
            var path = diff.path();
            diffs.put(path, diff);
            var location = fileLocations.remove(path);
            if (location != null) {
                row.links.remove(location);
            }
            var fileRow = diff.fileRow(project, sourceDirectory.get());
            fileRow.setBorder(BorderFactory.createCompoundBorder(JBUI.Borders.empty(2, 0), cardBorder()));
            fileRow.setAlignmentX(LEFT_ALIGNMENT);
            var mark = new JBLabel();
            fileRow.add(mark, BorderLayout.WEST);
            var previous = fileRows.put(path, new FileCard(fileRow, mark));
            if (previous != null) {
                int index = row.links.getComponentZOrder(previous.component());
                row.links.remove(previous.component());
                row.links.add(fileRow, index);
            } else {
                row.links.add(fileRow);
            }
            refreshFileCards();
            row.revalidate();
            row.repaint();
        }

        void update(JsonObject update) {
            var updatedTitle = string(update, "title");
            if (!updatedTitle.isBlank()) {
                title = updatedTitle;
            }
            var updatedStatus = string(update, "status");
            if (!updatedStatus.isBlank()) {
                status = updatedStatus;
            }
            updateTitle();
            editsFiles = editsFiles || "edit".equals(string(update, "kind")) || "Editing files".equalsIgnoreCase(title)
                    || "Edit files".equalsIgnoreCase(title) || !diffs.isEmpty();
            for (var value : array(update, "locations")) {
                if (value instanceof JsonObject path) {
                    var name = string(path, "path");
                    var line = path.get("line");
                    var destination = line != null && !line.isJsonNull() ? name + ":" + (line.getAsInt() + 1) : name;
                    if (editsFiles && !name.isBlank()) {
                        var target = sourceDirectory.get().resolve(name).normalize();
                        if (!diffs.containsKey(target) && !fileLocations.containsKey(target)) {
                            var link = new ActionLink(name, (ActionListener) event -> navigate(destination));
                            link.putClientProperty("html.disable", true);
                            fileLocations.put(target, link);
                            row.links.add(link);
                        }
                    } else {
                        row.addLink(name, destination);
                    }
                }
            }
            var result = new StringBuilder();
            for (var value : array(update, "content")) {
                if (value instanceof JsonObject entry) {
                    if ("diff".equals(string(entry, "type"))) {
                        var diff = AcpDiff.fromContent(entry, sourceDirectory.get());
                        if (diff != null && !permissionDiffPaths.contains(diff.path())) {
                            addDiff(diff);
                        }
                    } else {
                        var content = object(entry, "content");
                        if ("image".equals(string(content, "type"))) {
                            row.addImage(content);
                        } else {
                            result.append(string(content, "text")).append('\n');
                        }
                    }
                }
            }
            var rawInput = object(update, "rawInput");
            var command = string(rawInput, "command");
            if (!command.isBlank()) {
                if (!command.equals(commandText.getText())) {
                    commandText.setText(command);
                    commandText.setCaretPosition(0);
                }
                commandSection.setVisible(true);
            }
            var metadata = object(update, "_meta");
            for (var key : List.of("terminal_output", "terminal_output_delta", "mcp_output_delta")) {
                result.append(string(object(metadata, key), "data"));
            }
            var text = result.toString();
            var rawOutput = string(update, "rawOutput");
            if (text.isBlank() && !rawOutput.isBlank()) {
                text = rawOutput;
            }
            if (!text.isEmpty()) {
                output.append(text);
                if (!text.isBlank()) {
                    outputSection.setVisible(true);
                }
            }
            if (!hasDetails && (!command.isBlank() || !text.isBlank())) {
                hasDetails = true;
                row.setBorder(transcriptCardBorder());
                row.title.setVisible(false);
                toggle.setVisible(true);
                AcpTooltip.set(toggle, "Expand details");
            }
            refreshFileCards();
        }
    }

}
