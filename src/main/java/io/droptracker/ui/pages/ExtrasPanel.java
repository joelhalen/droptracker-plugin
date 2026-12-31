package io.droptracker.ui.pages;

import static io.droptracker.ui.DropTrackerTheme.*;
import java.awt.*;
import java.awt.event.HierarchyEvent;
import java.util.*;
import java.util.List;
import java.util.function.*;

import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import io.droptracker.DropTrackerConfig;
import io.droptracker.api.DeathMessageApi;
import io.droptracker.service.PlayerModelService;
import io.droptracker.ui.components.DeathMessageDialog;
import lombok.RequiredArgsConstructor;
import net.runelite.api.Client;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.PluginPanel;

/**
 * Things a player sets up once on the DropTracker that aren't plugin settings:
 * they live with the account on the server, so they follow it to every clan.
 * One card each.
 */
@RequiredArgsConstructor
public class ExtrasPanel {
    private static final String CHARACTER = "Your character";

    private final DropTrackerConfig config;
    private final Client client;
    private final DeathMessageApi deathMessageApi;
    private final PlayerModelService playerModelService;

    public JPanel create() {
        JPanel page = vbox(SURFACE_0);
        page.setBorder(new EmptyBorder(8, 0, 8, 0));
        page.add(left(bold("Extras", GOLD)));
        page.add(gap(4));
        page.add(wrapped("Set these up once. Your messages, character and privacy are saved to your account on "
            + "the DropTracker, so they follow you to every clan.", 60));
        page.add(gap(10));
        page.add(card("Your messages", "What your clans' Discord says when you die, log a collection log slot, "
            + "get a drop or set a personal best. Add a few and one is picked at random.", "Edit messages",
            b -> DeathMessageDialog.open(client, config, deathMessageApi)));
        page.add(gap(8));
        page.add(character());
        page.add(gap(8));
        page.add(card("Your privacy", "Whether you're pinged when your drops are posted, and whether you show "
            + "on droptracker.io and in the DropTracker Discord. Your clans still see you.", "Privacy settings",
            this::privacy));
        // Spare height collects below the cards instead of inside them.
        page.add(Box.createVerticalGlue());
        return page;
    }

    /** The website's privacy switches (users table): key, label. */
    private static final String[][] PRIVACY = {
        {"hidden", "Hide me on droptracker.io and in the DropTracker Discord"},
        {"global_ping", "Ping me in the DropTracker Discord"},
        {"group_ping", "Ping me in my clans' Discords"},
        {"never_ping", "Never ping me (beats both above)"},
    };

    /** Loads the switches, shows them, saves what changed. */
    private void privacy(JButton button) {
        String name = config.lastAccountName();
        long hash = client.getAccountHash();
        button.setEnabled(false);
        deathMessageApi.privacy(name, hash, null, (settings, error) -> {
            button.setEnabled(true);
            if (settings == null) {
                JOptionPane.showMessageDialog(button, message(error), "Your privacy", JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            JPanel form = new JPanel(new GridLayout(0, 1, 0, 4));
            List<JCheckBox> boxes = new ArrayList<>();
            for (String[] option : PRIVACY) {
                JCheckBox box = new JCheckBox(option[1], Boolean.TRUE.equals(settings.get(option[0])));
                boxes.add(box);
                form.add(box);
            }
            if (JOptionPane.showConfirmDialog(button, form, "Your privacy", JOptionPane.OK_CANCEL_OPTION,
                JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
                return;
            }
            Map<String, Boolean> changes = new HashMap<>();
            for (int i = 0; i < PRIVACY.length; i++) {
                if (boxes.get(i).isSelected() != Boolean.TRUE.equals(settings.get(PRIVACY[i][0]))) {
                    changes.put(PRIVACY[i][0], boxes.get(i).isSelected());
                }
            }
            if (changes.isEmpty()) {
                return;
            }
            deathMessageApi.privacy(name, hash, changes, (saved, saveError) -> JOptionPane.showMessageDialog(button,
                message(saved != null ? "Saved. It can take a minute to show on the site." : saveError), "Your privacy",
                JOptionPane.INFORMATION_MESSAGE));
        });
    }

    /** Dialog text from the server, shown literally: a bare string would be rendered as HTML. */
    private static JLabel message(String text) {
        JLabel label = plain(new JLabel());
        label.setText(text);
        return label;
    }

    /** The character card: whether the profile follows the player's gear or is held on a look, and the way to the other. */
    private JComponent character() {
        JPanel card = card(CHARACTER);
        JPanel body = vbox(SURFACE_1);
        card.add(left(body));
        showCharacter(body, null);
        // Asked each time the tab is opened: the website can let go of a look too.
        card.addHierarchyListener(e -> {
            if ((e.getChangeFlags() & HierarchyEvent.SHOWING_CHANGED) != 0 && card.isShowing()) {
                refreshCharacter(body);
            }
        });
        return left(card);
    }

    private void refreshCharacter(JPanel body) {
        playerModelService.profilePin(false, pinned -> showCharacter(body, pinned));
    }

    /** @param pinned null while the server has not said */
    void showCharacter(JPanel body, Boolean pinned) {
        boolean kept = Boolean.TRUE.equals(pinned);
        String text = pinned == null ? "The model shown on your droptracker.io profile."
            : kept ? "Your profile keeps the look you chose. New gear won't change it."
            : playerModelService.isEnabled() ? "Your profile follows the gear you wear."
            : "Your profile only changes when you send a look.";
        if (pinned != null && !playerModelService.isEnabled()) {
            text += " To have it follow your gear, turn on \"Send character model & gear\" in the plugin settings.";
        }
        body.removeAll();
        body.add(wrapped(text + (kept ? "" : " To keep one look whatever you wear later, stand still in it, then "
            + "press the button. Your pet comes along too."), 80));
        body.add(gap(8));
        JComponent keep = action(body, CHARACTER, kept ? "Replace with this look" : "Keep this look",
            button -> sendModel(button, body));
        keep.setToolTipText("Your profile shows you as you look now, until you change it back");
        body.add(keep);
        if (kept) {
            body.add(gap(4));
            JComponent follow = action(body, CHARACTER, "Go back to automatic", button -> release(button, body));
            follow.setToolTipText("Your profile updates by itself again when you change gear");
            body.add(follow);
        }
        body.revalidate();
        body.repaint();
    }

    private void release(JButton button, JPanel body) {
        if (JOptionPane.showConfirmDialog(button, "Let your profile follow the gear you wear again?\nTo get this look "
            + "back you'd have to wear it and keep it again.", CHARACTER, JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
            return;
        }
        button.setEnabled(false);
        playerModelService.profilePin(true, pinned -> {
            button.setEnabled(true);
            if (pinned == null) {
                JOptionPane.showMessageDialog(button, "That didn't work. Check that you're logged in to the game, "
                    + "then try again.", CHARACTER, JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            showCharacter(body, pinned);
        });
    }

    /** Sends the character as it looks now; the button narrates, then the card catches up. */
    private void sendModel(JButton button, JPanel body) {
        String idle = button.getText();
        button.setEnabled(false);
        button.setText("Saving your look...");
        playerModelService.sendCurrentModel((ok, message) -> {
            // Already on the EDT.
            button.setText(ok ? "Look saved!" : "Failed to save");
            button.setToolTipText(io.droptracker.ui.components.PanelElements.tip(message));
            Timer restore = new Timer(4000, ev -> {
                button.setText(idle);
                button.setEnabled(true);
                if (ok) {
                    refreshCharacter(body);
                }
            });
            restore.setRepeats(false);
            restore.start();
        });
    }

    private JComponent card(String title, String text, String button, Consumer<JButton> action) {
        JPanel card = card(title);
        card.add(wrapped(text, 80));
        card.add(gap(8));
        card.add(action(card, title, button, action));
        return left(card);
    }

    /** An empty card, under a title if it has one. */
    static JPanel card(String title) {
        JPanel card = io.droptracker.ui.components.PanelElements.heightCappedPanel();
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBackground(SURFACE_1);
        card.setBorder(title == null ? cardBorder(4, 6, 4, 6) : cardBorder(8, 10, 10, 10));
        if (title != null) {
            card.add(left(label(title, FontManager.getRunescapeFont(), TEXT)));
        }
        return card;
    }

    private JComponent action(JComponent card, String title, String button, Consumer<JButton> action) {
        JButton open = button(button);
        open.addActionListener(e -> {
            String name = config.lastAccountName();
            if (name == null || name.isEmpty()) {
                JOptionPane.showMessageDialog(card, "Log in to the game first, so the DropTracker knows which "
                    + "account this is for.", title, JOptionPane.INFORMATION_MESSAGE);
                return;
            }
            action.accept(open);
        });
        open.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        return left(open);
    }

    /**
     * Muted text wrapped to a fixed width, {@code inset} px narrower than the
     * panel. Not a JTextArea: before the panel has a width, a wrapping text area
     * reports a tall preferred size and BoxLayout lets it soak up the card's
     * spare height, which pushed each button to the bottom of its card.
     */
    static JComponent wrapped(String text, int inset) {
        return left(smallHtml("<html><div style='width:" + (PluginPanel.PANEL_WIDTH - inset)
            + "px'>" + io.droptracker.ui.components.PanelElements.escapeHtml(text) + "</div></html>", TEXT_MUTED));
    }

}
