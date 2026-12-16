package io.github.prapeller.codexacp;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.intellij.ui.ColoredListCellRenderer;
import com.intellij.ui.SimpleTextAttributes;
import com.intellij.ui.components.JBList;
import com.intellij.ui.components.JBScrollPane;
import com.intellij.util.ui.JBUI;

import javax.swing.JList;
import javax.swing.ListSelectionModel;
import javax.swing.SwingUtilities;
import javax.swing.text.JTextComponent;
import java.awt.event.KeyEvent;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

import static io.github.prapeller.codexacp.AcpSession.string;

final class AcpSlashCommands extends JBScrollPane {
    private static final Pattern NAME = Pattern.compile("[a-zA-Z0-9_-]+");
    private static final Command CLI = new Command("cli", "Continue this session in Codex CLI");
    private final JTextComponent input;
    private final JBList<Command> suggestions = new JBList<>();
    private List<Command> commands = List.of();
    private String dismissedPrefix;

    private record Command(String name, String description) {}

    AcpSlashCommands(JTextComponent input) {
        super(VERTICAL_SCROLLBAR_AS_NEEDED, HORIZONTAL_SCROLLBAR_NEVER);
        this.input = input;
        setViewportView(suggestions);
        setBorder(AcpTranscript.cardBorder());
        suggestions.setSelectionMode(ListSelectionModel.SINGLE_SELECTION);
        suggestions.setFocusable(false);
        suggestions.setFixedCellHeight(JBUI.scale(23));
        suggestions.getAccessibleContext().setAccessibleName("Codex slash commands");
        suggestions.setCellRenderer(new ColoredListCellRenderer<>() {
            @Override protected void customizeCellRenderer(JList<? extends Command> list, Command command, int index,
                    boolean selected, boolean hasFocus) {
                append("/" + command.name(), SimpleTextAttributes.REGULAR_BOLD_ATTRIBUTES);
                if (!command.description().isBlank()) {
                    append("  " + command.description(), selected ? SimpleTextAttributes.REGULAR_ATTRIBUTES
                            : SimpleTextAttributes.GRAYED_ATTRIBUTES);
                }
            }
        });
        suggestions.addMouseListener(new MouseAdapter() {
            @Override public void mouseClicked(MouseEvent event) {
                int index = suggestions.locationToIndex(event.getPoint());
                if (SwingUtilities.isLeftMouseButton(event) && index >= 0
                        && suggestions.getCellBounds(index, index).contains(event.getPoint())) {
                    suggestions.setSelectedIndex(index);
                    accept();
                }
            }
        });
        setVisible(false);
    }

    void setCommands(JsonArray entries) {
        var parsed = new ArrayList<Command>();
        for (var entry : entries) {
            if (entry instanceof JsonObject item) {
                var name = string(item, "name");
                if (NAME.matcher(name).matches() && !CLI.name().equals(name)) {
                    parsed.add(new Command(name, string(item, "description")));
                }
            }
        }
        commands = List.copyOf(parsed);
    }

    void refresh(boolean ready, boolean hasCli) {
        var text = input.getText();
        if (!text.equals(dismissedPrefix)) {
            dismissedPrefix = null;
        }
        if (!ready || dismissedPrefix != null || !text.startsWith("/")
                || (text.length() > 1 && !NAME.matcher(text.substring(1)).matches())) {
            setVisible(false);
            return;
        }
        var prefix = text.substring(1).toLowerCase(Locale.ROOT);
        var matches = new ArrayList<Command>();
        for (var command : commands) {
            if (command.name().toLowerCase(Locale.ROOT).startsWith(prefix)) {
                matches.add(command);
            }
        }
        if (hasCli && CLI.name().startsWith(prefix)) {
            matches.add(CLI);
        }
        if (matches.isEmpty()) {
            setVisible(false);
            return;
        }
        suggestions.setListData(matches.toArray(Command[]::new));
        suggestions.setVisibleRowCount(Math.min(7, matches.size()));
        suggestions.setSelectedIndex(0);
        setVisible(true);
        revalidate();
    }

    boolean handleKey(KeyEvent event) {
        if (!isVisible() || event.getModifiersEx() != 0) {
            return false;
        }
        switch (event.getKeyCode()) {
            case KeyEvent.VK_UP -> move(-1);
            case KeyEvent.VK_DOWN -> move(1);
            case KeyEvent.VK_TAB, KeyEvent.VK_ENTER -> accept();
            case KeyEvent.VK_ESCAPE -> {
                dismissedPrefix = input.getText();
                setVisible(false);
            }
            default -> { return false; }
        }
        return true;
    }

    private void move(int delta) {
        int next = Math.clamp(suggestions.getSelectedIndex() + delta, 0, suggestions.getModel().getSize() - 1);
        suggestions.setSelectedIndex(next);
        suggestions.ensureIndexIsVisible(next);
    }

    private void accept() {
        var command = suggestions.getSelectedValue();
        if (command != null) {
            input.setText("/" + command.name() + " ");
            input.setCaretPosition(input.getDocument().getLength());
            input.requestFocusInWindow();
        }
        setVisible(false);
    }
}
