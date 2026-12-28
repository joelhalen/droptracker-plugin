package io.droptracker.ui;

import io.droptracker.ui.components.PanelIcons;
import net.runelite.client.ui.FontManager;

import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.awt.event.*;

/**
 * Design tokens for the DropTracker side panel, mapped from the droptracker.io web
 * design system (dark parchment surfaces, gold accents) to Swing colors.
 *
 * Surfaces get lighter as they nest: SURFACE_0 is the page background, SURFACE_1 is a
 * card, SURFACE_2 is nested/hover content inside a card, SURFACE_3 is borders/accents.
 */
public final class DropTrackerTheme {

    /* Surfaces */
    public static final Color SURFACE_0 = new Color(0x15110c);
    public static final Color SURFACE_1 = new Color(0x211a12);
    public static final Color SURFACE_2 = new Color(0x2c2318);
    public static final Color SURFACE_3 = new Color(0x3a2f20);

    /* Text */
    public static final Color TEXT = new Color(0xefe6d2);
    public static final Color TEXT_MUTED = new Color(0xd8c9a3);

    /* Accents */
    public static final Color GOLD = new Color(0xffb83f);
    public static final Color GOLD_BRIGHT = new Color(0xffd966);
    public static final Color GREEN = new Color(0x6fbf73);
    public static final Color RED = new Color(0xe05c4d);
    public static final Color EMBER = new Color(0xff8c42);

    /* Subtle borders */
    public static final Color BRONZE = new Color(0x7a5a32);
    public static final Color STONE = new Color(0x5a5a52);

    private DropTrackerTheme() {
    }

    /** Standard matte card border: 1px SURFACE_3 line with 8px inner padding. */
    public static Border cardBorder() {
        return cardBorder(8, 8, 8, 8);
    }

    /** Matte card border with custom inner padding. */
    public static Border cardBorder(int top, int left, int bottom, int right) {
        return border(SURFACE_3, top, left, bottom, right);
    }

    /** A 1px outline around the given padding. */
    public static Border border(Color line, int top, int left, int bottom, int right) {
        return new CompoundBorder(BorderFactory.createLineBorder(line, 1), new EmptyBorder(top, left, bottom, right));
    }

    /** A 1px line under the given padding. */
    public static Border underline(Color line, int top, int left, int bottom, int right) {
        return new CompoundBorder(new MatteBorder(0, 0, 1, 0, line), new EmptyBorder(top, left, bottom, right));
    }

    /** Accented card border (bronze), for panels that should stand out. */
    public static Border accentCardBorder(int top, int left, int bottom, int right) {
        return border(BRONZE, top, left, bottom, right);
    }

    /** Creates a SURFACE_1 card panel with the standard matte border. */
    public static JPanel card(LayoutManager layout) {
        JPanel panel = new JPanel(layout);
        panel.setBackground(SURFACE_1);
        panel.setBorder(cardBorder());
        return panel;
    }

    /** A vertical BoxLayout panel on the given background. */
    public static JPanel vbox(Color background) {
        JPanel panel = new JPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBackground(background);
        return panel;
    }

    /**
     * Turns HTML rendering off for a component, so its text is always shown
     * literally. Swing renders any text that starts with {@code <html>} as
     * markup, and its renderer fetches {@code <img src>} over the network, so
     * every component showing text that is not a literal in this plugin goes
     * through here (or escapes the text, where markup is wanted).
     */
    public static <T extends JComponent> T plain(T component) {
        component.putClientProperty("html.disable", Boolean.TRUE);
        return component;
    }

    /** A plain-text label in the given font and colour. Never renders HTML. */
    public static JLabel label(String text, Font font, Color color) {
        return richLabel(text, font, color, false);
    }

    /**
     * A label whose text is HTML written by this plugin. Anything interpolated
     * into it must already be escaped with {@code PanelElements.escapeHtml}.
     */
    public static JLabel richLabel(String html, Font font, Color color) {
        return richLabel(html, font, color, true);
    }

    public static JLabel small(String text, Color color) {
        return label(text, FontManager.getRunescapeSmallFont(), color);
    }

    public static JLabel bold(String text, Color color) {
        return label(text, FontManager.getRunescapeBoldFont(), color);
    }

    /** {@link #richLabel} in the small font. */
    public static JLabel smallHtml(String html, Color color) {
        return richLabel(html, FontManager.getRunescapeSmallFont(), color);
    }

    private static JLabel richLabel(String text, Font font, Color color, boolean html) {
        JLabel label = new JLabel();
        if (!html) {
            plain(label);
        }
        label.setText(text);
        label.setFont(font);
        label.setForeground(color);
        return label;
    }

    /** A fixed vertical gap (a rigid area: unlike a strut it never stretches sideways). */
    public static Component gap(int height) {
        return Box.createRigidArea(new Dimension(0, height));
    }

    /** Applies the standard themed button look (SURFACE_2 body, gold-bright hover). */
    public static JButton button(String text) {
        JButton button = plain(new JButton());
        button.setText(text);
        styleButton(button);
        return button;
    }

    /** A panel no taller than its content inside a vertical BoxLayout. */
    public static class FitPanel extends JPanel {
        public FitPanel(LayoutManager layout) {
            super(layout);
        }

        @Override
        public Dimension getMaximumSize() {
            return new Dimension(Integer.MAX_VALUE, getPreferredSize().height);
        }
    }

    public static void styleButton(JButton button) {
        button.setFocusPainted(false);
        button.setContentAreaFilled(true);
        button.setOpaque(true);
        button.setBackground(SURFACE_2);
        button.setForeground(TEXT);
        button.setFont(FontManager.getRunescapeSmallFont());
        button.setBorder(border(SURFACE_3, 4, 8, 4, 8));
        button.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                if (button.isEnabled()) {
                    button.setBackground(SURFACE_3);
                    button.setForeground(GOLD_BRIGHT);
                }
            }

            @Override
            public void mouseExited(MouseEvent e) {
                button.setBackground(SURFACE_2);
                button.setForeground(TEXT);
            }
        });
    }

    /** Small round status dot in the given color. Painted rather than drawn as
     *  a "●" glyph, which no bundled font carries (see PanelIcons). */
    public static JLabel statusDot(Color color) {
        JLabel dot = new JLabel(PanelIcons.dot(color, 10));
        dot.setForeground(color);
        return dot;
    }

    /**
     * Compact status "chip": small bordered label used for submission states.
     * The chip text is rendered in the accent color on a SURFACE_2 body.
     */
    public static JLabel chip(String text, Color accent) {
        JLabel label = plain(new JLabel());
        label.setText(text);
        label.setFont(FontManager.getRunescapeSmallFont());
        label.setForeground(accent);
        label.setOpaque(true);
        label.setBackground(SURFACE_2);
        label.setBorder(border(SURFACE_3, 1, 4, 1, 4));
        return label;
    }
    public static <T extends JComponent> T left(T c) {
        c.setAlignmentX(Component.LEFT_ALIGNMENT);
        return c;
    }

    public static <T extends JComponent> T center(T c) {
        c.setAlignmentX(Component.CENTER_ALIGNMENT);
        return c;
    }

    /** Preferred and maximum size in one go. */
    public static void size(JComponent c, int width, int height) {
        Dimension size = new Dimension(width, height);
        c.setPreferredSize(size);
        c.setMaximumSize(size);
    }

    /** A size the layout may neither grow nor shrink. */
    public static void fixedSize(JComponent c, int width, int height) {
        size(c, width, height);
        c.setMinimumSize(new Dimension(width, height));
    }

    /** Makes any component clickable, with the hand cursor to show it. */
    public static void onClick(JComponent c, Runnable action) {
        c.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
        c.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                action.run();
            }
        });
    }

    public static void onHover(JComponent c, Runnable enter, Runnable exit) {
        c.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseEntered(MouseEvent e) {
                enter.run();
            }

            @Override
            public void mouseExited(MouseEvent e) {
                exit.run();
            }
        });
    }

    /** Lays the component out again and redraws it, after its contents changed. */
    public static void refreshView(Component c) {
        c.revalidate();
        c.repaint();
    }

    /** Runs {@code onChange} whenever the text is edited. */
    public static void listen(javax.swing.text.JTextComponent c, Runnable onChange) {
        c.getDocument().addDocumentListener(new javax.swing.event.DocumentListener() {
            @Override
            public void insertUpdate(javax.swing.event.DocumentEvent e) {
                onChange.run();
            }

            @Override
            public void removeUpdate(javax.swing.event.DocumentEvent e) {
                onChange.run();
            }

            @Override
            public void changedUpdate(javax.swing.event.DocumentEvent e) {
            }
        });
    }
}
