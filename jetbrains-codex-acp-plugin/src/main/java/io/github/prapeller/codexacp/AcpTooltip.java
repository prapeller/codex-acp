package io.github.prapeller.codexacp;

import com.intellij.ide.HelpTooltip;
import com.intellij.openapi.util.text.StringUtil;

import javax.swing.JComponent;
import java.util.Objects;

final class AcpTooltip {
    private static final String TEXT = "codexAcp.tooltipText";

    private AcpTooltip() {}

    static String text(JComponent component) {
        return (String) component.getClientProperty(TEXT);
    }

    static void set(JComponent component, String text) {
        if (Objects.equals(text(component), text)) return;
        HelpTooltip.dispose(component);
        component.putClientProperty(TEXT, text);
        if (text != null && !text.isBlank()) {
            var tooltip = new HelpTooltip()
                    .setLocation(HelpTooltip.Alignment.BOTTOM)
                    .setNeverHideOnTimeout(true);
            String escaped = StringUtil.escapeXmlEntities(text);
            if (text.contains("\n")) tooltip.setDescription(escaped.replace("\n", "<p>"));
            else tooltip.setTitle(escaped);
            tooltip.installOn(component);
        }
    }
}
