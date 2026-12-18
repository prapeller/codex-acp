package io.github.prapeller.codexacp;

import com.intellij.openapi.editor.colors.EditorColorsManager;
import com.intellij.openapi.editor.colors.EditorFontType;
import com.intellij.ui.JBColor;
import com.intellij.util.ui.JBUI;
import com.intellij.util.ui.UIUtil;
import org.commonmark.ext.gfm.strikethrough.StrikethroughExtension;
import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.AbstractVisitor;
import org.commonmark.node.Image;
import org.commonmark.node.Text;
import org.commonmark.parser.Parser;
import org.commonmark.renderer.html.HtmlRenderer;

import javax.swing.JEditorPane;
import javax.swing.text.DefaultCaret;
import javax.swing.text.Element;
import javax.swing.text.StyleConstants;
import javax.swing.text.View;
import javax.swing.text.ViewFactory;
import javax.swing.text.html.HTML;
import javax.swing.text.html.HTMLDocument;
import javax.swing.text.html.HTMLEditorKit;
import javax.swing.text.html.InlineView;
import javax.swing.text.html.ParagraphView;
import java.awt.Color;
import java.awt.Dimension;
import java.util.List;

final class AcpMarkdownPane extends JEditorPane {
    private static final Parser MARKDOWN = Parser.builder()
            .extensions(List.of(TablesExtension.create(), StrikethroughExtension.create())).build();
    private static final HtmlRenderer HTML_RENDERER = HtmlRenderer.builder().escapeHtml(true)
            .extensions(List.of(TablesExtension.create(), StrikethroughExtension.create())).build();

    AcpMarkdownPane() {
        setEditorKit(new WrappingHtmlKit());
        setEditable(false);
        setOpaque(false);
        setFont(JBUI.Fonts.label());
        setForeground(UIUtil.getLabelForeground());
        putClientProperty(HONOR_DISPLAY_PROPERTIES, Boolean.TRUE);
        if (getCaret() instanceof DefaultCaret caret) {
            caret.setUpdatePolicy(DefaultCaret.NEVER_UPDATE);
        }

        var mono = EditorColorsManager.getInstance().getGlobalScheme().getFont(EditorFontType.PLAIN);
        var code = JBColor.namedColor("Panel.background", new JBColor(0xf4f5f7, 0x2b2d30));
        var link = JBColor.namedColor("Link.activeForeground", new JBColor(0x315fbd, 0x7aa7ff));
        // The editor kit's default stylesheet is shared across the IDE.
        var css = ((HTMLDocument) getDocument()).getStyleSheet();
        css.addRule("body { margin: 0; }");
        css.addRule("p, ul, ol, blockquote, pre { margin-top: 0; margin-bottom: 5px; }");
        css.addRule("pre, code { font-family: '" + mono.getFamily() + "'; background-color: " + hex(code) + "; }");
        css.addRule("pre { padding: 5px; }");
        css.addRule("a { color: " + hex(link) + "; }");
    }

    void render(String source) {
        var document = MARKDOWN.parse(source);
        document.accept(new AbstractVisitor() {
            @Override
            public void visit(Image image) {
                image.insertBefore(new Text("[Image]"));
                image.unlink();
            }
        });
        setText(HTML_RENDERER.render(document));
    }

    @Override public Dimension getMinimumSize() {
        return new Dimension(0, super.getMinimumSize().height);
    }

    private static String hex(Color color) {
        return "#%06x".formatted(color.getRGB() & 0x00ffffff);
    }

    private static final class WrappingHtmlKit extends HTMLEditorKit {
        private final ViewFactory factory = new HTMLFactory() {
            @Override public View create(Element element) {
                var name = element.getAttributes().getAttribute(StyleConstants.NameAttribute);
                if (name == HTML.Tag.CONTENT) {
                    return new WrappingInline(element);
                }
                var parent = element.getParentElement();
                if (name == HTML.Tag.IMPLIED && parent != null
                        && parent.getAttributes().getAttribute(StyleConstants.NameAttribute) == HTML.Tag.PRE) {
                    return new ParagraphView(element);
                }
                return super.create(element);
            }
        };

        @Override public ViewFactory getViewFactory() {
            return factory;
        }
    }

    private static final class WrappingInline extends InlineView {
        WrappingInline(Element element) {
            super(element);
        }

        @Override public float getMinimumSpan(int axis) {
            return axis == View.X_AXIS ? 0 : super.getMinimumSpan(axis);
        }

        @Override public int getBreakWeight(int axis, float position, float length) {
            if (axis != View.X_AXIS) {
                return super.getBreakWeight(axis, position, length);
            }
            return Math.max(View.GoodBreakWeight, super.getBreakWeight(axis, position, length));
        }

        @Override public View breakView(int axis, int offset, float position, float length) {
            var broken = super.breakView(axis, offset, position, length);
            if (axis != View.X_AXIS || broken != this || offset >= getEndOffset()) {
                return broken;
            }
            checkPainter();
            var end = getGlyphPainter().getBoundedPosition(this, offset, position, length);
            return createFragment(offset, Math.max(offset + 1, Math.min(end, getEndOffset())));
        }
    }
}
