package io.droptracker.ui.components;

import static io.droptracker.ui.DropTrackerTheme.*;
import net.runelite.client.ui.FontManager;

import javax.swing.*;
import java.awt.*;

/**
 * Shared loading / error / empty state views used across all side panel pages,
 * so every page presents the same visual language for these states.
 */
public final class StateViews {

    private StateViews() {
    }

    /** Subtle centered "Loading…" label. */
    public static JPanel loading(String text) {
        return centeredLabelPanel(text != null ? text : "Loading…", TEXT_MUTED, 20);
    }

    /** Short muted hint for empty content. */
    public static JPanel empty(String hint) {
        return centeredLabelPanel(hint != null ? hint : "Nothing here yet.", TEXT_MUTED, 20);
    }

    /** Error message with a retry (or back) button. */
    public static JPanel error(String message, String buttonText, Runnable retryAction) {
        JPanel panel = vbox(SURFACE_0);
        center(panel);

        panel.add(gap(20));

        JLabel errorLabel = new JLabel("<html><div style='text-align:center;'>" + PanelElements.escapeHtml(message) + "</div></html>");
        errorLabel.setFont(FontManager.getRunescapeSmallFont());
        errorLabel.setForeground(RED);
        center(errorLabel);
        errorLabel.setHorizontalAlignment(JLabel.CENTER);
        panel.add(errorLabel);

        if (retryAction != null) {
            panel.add(gap(12));
            JButton retryButton = button(buttonText != null ? buttonText : "Retry");
            center(retryButton);
            retryButton.addActionListener(e -> retryAction.run());
            panel.add(retryButton);
        }

        panel.add(Box.createVerticalGlue());
        return panel;
    }

    private static JPanel centeredLabelPanel(String text, java.awt.Color color, int topGap) {
        JPanel panel = vbox(SURFACE_0);
        center(panel);

        panel.add(Box.createRigidArea(new Dimension(0, topGap)));

        JLabel label = new JLabel("<html><div style='text-align:center;'>" + PanelElements.escapeHtml(text) + "</div></html>");
        label.setFont(FontManager.getRunescapeSmallFont());
        label.setForeground(color);
        center(label);
        label.setHorizontalAlignment(JLabel.CENTER);
        panel.add(label);

        panel.add(Box.createVerticalGlue());
        return panel;
    }
}
