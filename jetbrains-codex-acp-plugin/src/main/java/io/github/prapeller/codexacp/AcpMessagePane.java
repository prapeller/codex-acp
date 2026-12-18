package io.github.prapeller.codexacp;

import com.intellij.icons.AllIcons;
import com.intellij.openapi.fileTypes.FileTypeManager;
import com.intellij.openapi.project.Project;
import com.intellij.ui.JBColor;
import com.intellij.util.IconUtil;
import com.intellij.util.ui.JBUI;

import javax.swing.BorderFactory;
import javax.swing.Icon;
import javax.swing.JButton;
import javax.swing.JTextPane;
import javax.swing.plaf.basic.BasicButtonUI;
import javax.swing.text.BadLocationException;
import javax.swing.text.DefaultStyledDocument;
import javax.swing.text.SimpleAttributeSet;
import javax.swing.text.StyleConstants;
import java.awt.Cursor;
import java.awt.Dimension;
import java.awt.Graphics;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

class AcpMessagePane extends JTextPane {
    private final Project project;
    private final Path directory;
    private final String placeholder;

    AcpMessagePane(Project project, Path directory, String placeholder) {
        super(new DefaultStyledDocument());
        this.project = project;
        this.directory = directory;
        this.placeholder = placeholder;
        setFont(JBUI.Fonts.label());
    }

    AcpMessage message() {
        var document = getStyledDocument();
        var parts = new ArrayList<AcpMessage.Part>();
        int length = document.getLength();
        int textStart = 0;
        try {
            for (int offset = 0; offset < length; ) {
                var element = document.getCharacterElement(offset);
                int end = Math.min(element.getEndOffset(), length);
                if (StyleConstants.getComponent(element.getAttributes()) instanceof AttachmentButton chip) {
                    if (textStart < offset) {
                        parts.add(new AcpMessage.Text(document.getText(textStart, offset - textStart)));
                    }
                    parts.add(new AcpMessage.Attachment(chip.attachment));
                    textStart = end;
                }
                offset = end;
            }
            if (textStart < length) {
                parts.add(new AcpMessage.Text(document.getText(textStart, length - textStart)));
            }
        } catch (BadLocationException error) {
            throw new IllegalStateException("Could not read the Codex message.", error);
        }
        return new AcpMessage(parts);
    }

    void setMessage(AcpMessage message) {
        setText("");
        for (var part : message.parts()) {
            switch (part) {
                case AcpMessage.Text text -> appendText(text.value());
                case AcpMessage.Attachment attachment -> appendAttachment(attachment.value());
            }
        }
        setCaretPosition(getDocument().getLength());
    }

    void insertAttachments(List<? extends AcpAttachment> attachments) {
        var document = getStyledDocument();
        int offset = getSelectionStart();
        try {
            document.remove(offset, getSelectionEnd() - offset);
        } catch (BadLocationException error) {
            throw new IllegalStateException("Could not replace the message selection.", error);
        }
        for (var attachment : attachments) {
            insertAttachment(offset++, attachment);
        }
        setCaretPosition(offset);
    }

    void appendText(String text) {
        try {
            getDocument().insertString(getDocument().getLength(), text, null);
        } catch (BadLocationException error) {
            throw new IllegalStateException("Could not append to the Codex message.", error);
        }
    }

    void appendAttachment(AcpAttachment attachment) {
        insertAttachment(getDocument().getLength(), attachment);
    }

    private void insertAttachment(int offset, AcpAttachment attachment) {
        var document = getStyledDocument();
        var font = document.getFont(document.getCharacterElement(offset).getAttributes());
        int ascent = getFontMetrics(font).getAscent();
        var attributes = new SimpleAttributeSet();
        StyleConstants.setComponent(attributes, new AttachmentButton(project, directory, attachment, ascent));
        try {
            document.insertString(offset, "\uFFFC", attributes);
        } catch (BadLocationException error) {
            throw new IllegalStateException("Could not insert a Codex attachment.", error);
        }
    }

    @Override public boolean getScrollableTracksViewportWidth() {
        return true;
    }

    @Override public Dimension getPreferredScrollableViewportSize() {
        var size = super.getPreferredScrollableViewportSize();
        if (placeholder != null) {
            var insets = getInsets();
            size.height = getFontMetrics(getFont()).getHeight() * 3 + insets.top + insets.bottom;
        }
        return size;
    }

    @Override protected void paintComponent(Graphics graphics) {
        super.paintComponent(graphics);
        if (placeholder != null && getDocument().getLength() == 0) {
            var insets = getInsets();
            graphics.setColor(JBColor.namedColor("TextField.placeholderForeground", JBColor.GRAY));
            graphics.setFont(getFont());
            graphics.drawString(placeholder, insets.left + 2, insets.top + graphics.getFontMetrics().getAscent());
        }
    }

    static JButton attachmentButton(Project project, Path directory, AcpAttachment attachment) {
        return new AttachmentButton(project, directory, attachment, JBUI.scale(16));
    }

    private static final class AttachmentButton extends JButton {
        private final AcpAttachment attachment;

        AttachmentButton(Project project, Path directory, AcpAttachment attachment, int maxHeight) {
            this.attachment = attachment;
            setUI(new BasicButtonUI());
            var icon = icon(attachment);
            boolean image = icon == AllIcons.FileTypes.Image;
            if (icon.getIconHeight() > maxHeight) {
                icon = IconUtil.scale(icon, this, (float) maxHeight / icon.getIconHeight());
            }
            setIcon(icon);
            setMargin(JBUI.emptyInsets());
            if (image) {
                var outline = JBColor.namedColor("Component.borderColor", new JBColor(0xa9b8cb, 0x626e80));
                var frame = BorderFactory.createCompoundBorder(
                        BorderFactory.createLineBorder(outline, JBUI.scale(1), true), JBUI.Borders.empty(1, 4));
                setBorder(BorderFactory.createCompoundBorder(JBUI.Borders.empty(0, 2), frame));
            } else {
                setBorder(JBUI.Borders.empty(0, 1));
            }
            var insets = getInsets();
            var size = new Dimension(icon.getIconWidth() + insets.left + insets.right, icon.getIconHeight());
            if (image) {
                var name = attachment.name();
                setFont(JBUI.Fonts.smallFont());
                putClientProperty("html.disable", true);
                setIconTextGap(JBUI.scale(4));
                setText(name);
                var metrics = getFontMetrics(getFont());
                size.width += getIconTextGap() + Math.min(metrics.stringWidth(name), metrics.stringWidth("Image 000.png"));
                size.height = Math.max(size.height, metrics.getHeight());
            }
            size.height += insets.top + insets.bottom;
            setMinimumSize(size);
            setPreferredSize(size);
            setMaximumSize(size);
            int baseline = image ? getBaseline(size.width, size.height) : -1;
            setAlignmentY(baseline < 0 ? 1.0f : (float) baseline / size.height);
            setContentAreaFilled(false);
            setBorderPainted(image);
            setRequestFocusEnabled(false);
            setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            setToolTipText(attachment.name());
            getAccessibleContext().setAccessibleName("Open " + attachment.name());
            addActionListener(event -> attachment.open(project, directory));
        }
    }

    private static Icon icon(AcpAttachment attachment) {
        if (attachment instanceof AcpAttachment.ImageAttachment) {
            return AllIcons.FileTypes.Image;
        }
        var icon = FileTypeManager.getInstance().getFileTypeByFileName(attachment.name()).getIcon();
        return icon == null ? AllIcons.FileTypes.Any_type : icon;
    }
}
