package io.droptracker.ui.pages;

import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.function.*;

import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;

import io.droptracker.DropTrackerConfig;
import io.droptracker.api.DeathMessageApi;
import io.droptracker.models.submissions.SubmissionType;
import io.droptracker.service.PlayerModelService;
import io.droptracker.service.ReplayRecorder;
import io.droptracker.ui.DropTrackerTheme;
import io.droptracker.ui.components.DeathMessageDialog;
import lombok.RequiredArgsConstructor;
import net.runelite.api.Client;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.PluginPanel;

/**
 * Things a player sets up once on the DropTracker that aren't plugin settings:
 * they live with the account on the server, so they follow it to every clan.
 * One card each.
 */
@RequiredArgsConstructor
public class ExtrasPanel {
    private static final String STOP = "Stop recording";

    private final DropTrackerConfig config;
    private final Client client;
    private final DeathMessageApi deathMessageApi;
    private final PlayerModelService playerModelService;
    private final ReplayRecorder replayRecorder;
    private final ConfigManager configManager;

    public JPanel create() {
        JPanel page = DropTrackerTheme.vbox(DropTrackerTheme.SURFACE_0);
        page.setBorder(new EmptyBorder(8, 0, 8, 0));
        page.add(DropTrackerTheme.left(DropTrackerTheme.label("Extras", FontManager.getRunescapeBoldFont(), DropTrackerTheme.GOLD)));
        page.add(DropTrackerTheme.gap(4));
        page.add(wrapped("Set these up once. Your messages, character and privacy are saved to your account on "
            + "the DropTracker, so they follow you to every clan.", 60));
        page.add(DropTrackerTheme.gap(10));
        page.add(card("Your messages", "What your clans' Discord says when you die, log a collection log slot, "
            + "get a drop or set a personal best. Add a few and one is picked at random.", "Edit messages",
            b -> DeathMessageDialog.open(client, config, deathMessageApi)));
        page.add(DropTrackerTheme.gap(8));
        page.add(card("Your character", "The model shown on your droptracker.io profile. Stand still with your "
            + "favourite gear on, then send it. Your pet comes along too.", "Send my model", this::sendModel));
        page.add(DropTrackerTheme.gap(8));
        page.add(card("Your privacy", "Whether you're pinged when your drops are posted, and whether you show "
            + "on droptracker.io and in the DropTracker Discord. Your clans still see you.", "Privacy settings",
            this::privacy));
        if (replayRecorder.isAvailable()) {
            page.add(DropTrackerTheme.gap(8));
            JComponent clips = card("Video clips", "Short 3D replays of your drops, personal bests and other moments. Turn on Capture "
                + "video clips in the plugin settings (Screenshots), then choose here how long they are and what to clip.",
                "Clip settings", this::clipSettings);
            clips.add(DropTrackerTheme.gap(4));
            clips.add(action(clips, "Video clips", "Clip now", this::clip));
            clips.add(DropTrackerTheme.gap(4));
            clips.add(action(clips, "Video clips", "Start recording", this::record));
            page.add(clips);
        }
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
        JLabel label = DropTrackerTheme.plain(new JLabel());
        label.setText(text);
        return label;
    }

    /** Length and moments of video clips. Saved with the plugin's settings. */
    private void clipSettings(JButton button) {
        JSpinner before = number(config.videoBefore(), 1, ReplayRecorder.MAX_BEFORE, 5);
        JSpinner after = number(config.videoAfter(), 1, ReplayRecorder.MAX_AFTER, 1);
        JSpinner value = number(config.videoDropValue(), 0, Integer.MAX_VALUE, 100_000);
        JPanel form = new JPanel(new GridLayout(0, 2, 8, 4));
        form.add(new JLabel("Seconds before"));
        form.add(before);
        form.add(new JLabel("Seconds after"));
        form.add(after);
        form.add(new JLabel("Drops worth at least (gp)"));
        form.add(value);
        JCheckBox whole = new JCheckBox("Up to " + ReplayRecorder.MAX_LONG / 60 + " minutes", config.videoWholeKill());
        form.add(new JLabel("Personal bests: the whole kill"));
        form.add(whole);
        form.add(new JLabel("Clip these:"));
        form.add(new JLabel());
        List<String> chosen = ReplayRecorder.chosen(config);
        Map<SubmissionType, JCheckBox> boxes = new LinkedHashMap<>();
        for (SubmissionType type : ReplayRecorder.MOMENTS) {
            JCheckBox box = new JCheckBox(type == SubmissionType.LEVEL_UP ? "Level ups (from " + config.minLevelToScreenshot() + ")"
                : type.label, chosen.contains(type.name()));
            boxes.put(type, box);
            form.add(box);
        }
        if (JOptionPane.showConfirmDialog(button, form, "Video clips", JOptionPane.OK_CANCEL_OPTION,
            JOptionPane.PLAIN_MESSAGE) != JOptionPane.OK_OPTION) {
            return;
        }
        List<String> picked = new ArrayList<>();
        boxes.forEach((type, box) -> {
            if (box.isSelected()) {
                picked.add(type.name());
            }
        });
        save("videoBefore", before.getValue());
        save("videoAfter", after.getValue());
        save("videoDropValue", value.getValue());
        save("videoWholeKill", whole.isSelected());
        save("videoEvents", String.join(",", picked));
    }

    private void save(String key, Object value) {
        configManager.setConfiguration(DropTrackerConfig.GROUP, key, value.toString());
    }

    private static JSpinner number(int value, int min, int max, int step) {
        return new JSpinner(new SpinnerNumberModel(Math.max(min, Math.min(max, value)), min, max, step));
    }

    private void clip(JButton button) {
        String idle = button.getText();
        button.setEnabled(false);
        button.setText("Recording...");
        replayRecorder.clip(sent(button, idle));
    }

    private void record(JButton button) {
        if (button.getText().equals(STOP)) {
            button.setEnabled(false);
            replayRecorder.stop();
        } else {
            String idle = button.getText();
            button.setText(STOP);
            replayRecorder.open(sent(button, idle));
        }
    }

    private static BiConsumer<Boolean, String> sent(JButton button, String idle) {
        return (ok, message) -> {
            button.setText(idle);
            button.setEnabled(true);
            JOptionPane.showMessageDialog(button, message(message), "Video clips", JOptionPane.INFORMATION_MESSAGE);
        };
    }

    /** Sends the character as it looks now; the button narrates, then resets. */
    private void sendModel(JButton button) {
        String idle = button.getText();
        button.setEnabled(false);
        button.setText("Sending model...");
        playerModelService.sendCurrentModel((ok, message) -> {
            // Already on the EDT.
            button.setText(ok ? "Model sent!" : "Failed to send");
            button.setToolTipText(io.droptracker.ui.components.PanelElements.tip(message));
            Timer restore = new Timer(4000, ev -> {
                button.setText(idle);
                button.setEnabled(true);
            });
            restore.setRepeats(false);
            restore.start();
        });
    }

    private JComponent card(String title, String text, String button, Consumer<JButton> action) {
        JPanel card = io.droptracker.ui.components.PanelElements.heightCappedPanel();
        card.setLayout(new BoxLayout(card, BoxLayout.Y_AXIS));
        card.setBackground(DropTrackerTheme.SURFACE_1);
        card.setBorder(DropTrackerTheme.cardBorder(8, 10, 10, 10));
        card.add(DropTrackerTheme.left(DropTrackerTheme.label(title, FontManager.getRunescapeFont(), DropTrackerTheme.TEXT)));
        card.add(wrapped(text, 80));
        card.add(DropTrackerTheme.gap(8));
        card.add(action(card, title, button, action));
        return DropTrackerTheme.left(card);
    }

    private JComponent action(JComponent card, String title, String button, Consumer<JButton> action) {
        JButton open = DropTrackerTheme.button(button);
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
        return DropTrackerTheme.left(open);
    }

    /**
     * Muted text wrapped to a fixed width, {@code inset} px narrower than the
     * panel. Not a JTextArea: before the panel has a width, a wrapping text area
     * reports a tall preferred size and BoxLayout lets it soak up the card's
     * spare height, which pushed each button to the bottom of its card.
     */
    private static JComponent wrapped(String text, int inset) {
        return DropTrackerTheme.left(DropTrackerTheme.richLabel("<html><div style='width:" + (PluginPanel.PANEL_WIDTH - inset)
            + "px'>" + io.droptracker.ui.components.PanelElements.escapeHtml(text) + "</div></html>", FontManager.getRunescapeSmallFont(), DropTrackerTheme.TEXT_MUTED));
    }

}
