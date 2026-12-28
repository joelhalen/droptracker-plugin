package io.droptracker.ui.components;

import static io.droptracker.ui.DropTrackerTheme.*;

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
        return message(text, TEXT_MUTED);
    }

    /** Error message with a button that goes back or tries again. */
    public static JPanel error(String message, String buttonText, Runnable action) {
        JPanel panel = message(message, RED);
        panel.add(gap(12));
        JButton button = center(button(buttonText));
        button.addActionListener(e -> action.run());
        panel.add(button);
        return panel;
    }

    private static JPanel message(String text, Color color) {
        JPanel panel = center(vbox(SURFACE_0));
        panel.add(gap(20));
        JLabel label = center(smallHtml("<html><div style='text-align:center;'>" + PanelElements.escapeHtml(text) + "</div></html>", color));
        label.setHorizontalAlignment(JLabel.CENTER);
        panel.add(label);
        return panel;
    }
}
