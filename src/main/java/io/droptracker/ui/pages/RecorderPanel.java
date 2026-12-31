package io.droptracker.ui.pages;

import static io.droptracker.models.submissions.SubmissionType.*;
import static io.droptracker.ui.DropTrackerTheme.*;
import io.droptracker.DropTrackerConfig;
import io.droptracker.models.submissions.SubmissionType;
import io.droptracker.service.*;
import java.awt.*;
import java.util.*;
import java.util.List;
import java.util.function.Consumer;
import javax.swing.*;
import javax.swing.Timer;
import javax.swing.border.EmptyBorder;
import lombok.RequiredArgsConstructor;
import net.runelite.client.config.*;
import net.runelite.client.ui.*;

/**
 * The video clip recorder: its buttons, and which moments it clips, from how
 * much on and for how long. A moment the player doesn't track is never sent,
 * so it can't be clipped either and is greyed out. Everything is saved at once.
 */
@RequiredArgsConstructor
public class RecorderPanel {
    private final DropTrackerConfig config;
    private final ReplayRecorder recorder;
    private final ConfigManager configManager;

    private final JLabel status = small("", TEXT_MUTED);
    private final JButton start = button("Start"), pause = button("Pause"),
        stop = button("Stop"), clip = button("Clip now"), browse = button("My clips");
    private final Map<SubmissionType, JCheckBox> boxes = new LinkedHashMap<>();
    private final Map<SubmissionType, JSpinner[]> lengths = new LinkedHashMap<>();
    private final Map<SubmissionType, JComponent> details = new HashMap<>();
    private final Map<SubmissionType, JComponent> untracked = new HashMap<>();

    public JPanel create() {
        JPanel page = vbox(SURFACE_0);
        page.setBorder(new EmptyBorder(8, 0, 8, 0));
        page.add(left(bold("Recorder", GOLD)));
        page.add(gap(4));
        page.add(ExtrasPanel.wrapped("Short 3D replays of your game. Record one yourself, or let your achievements clip themselves.", 60));
        page.add(gap(10));
        page.add(controls());
        page.add(gap(10));
        page.add(left(label("Clip these", FontManager.getRunescapeFont(), GOLD)));
        page.add(gap(4));
        page.add(ExtrasPanel.wrapped("A clip can last " + ReplayRecorder.MAX_LONG / 60 + " minutes. A longer kill gets the seconds you set instead.", 60));
        page.add(gap(6));
        for (SubmissionType type : ReplayRecorder.MOMENTS) {
            page.add(moment(type));
            page.add(gap(4));
        }
        page.add(Box.createVerticalGlue());
        // Follows the recorder and the plugin settings, for as long as the tab is showing.
        Timer watch = new Timer(250, e -> update());
        watch.setInitialDelay(0);
        page.addHierarchyListener(e -> {
            if (page.isShowing()) {
                watch.start();
            } else {
                watch.stop();
            }
        });
        update();
        return page;
    }

    private JComponent controls() {
        JPanel card = ExtrasPanel.card("Record");
        card.add(left(status));
        card.add(gap(6));
        JPanel buttons = new JPanel(new GridLayout(1, 3, 4, 0));
        buttons.setBackground(SURFACE_1);
        buttons.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        for (JButton button : new JButton[] {start, pause, stop}) {
            buttons.add(button);
        }
        start.addActionListener(e -> recorder.open());
        pause.addActionListener(e -> recorder.pause());
        stop.addActionListener(e -> recorder.stop());
        clip.addActionListener(e -> recorder.clip());
        pause.setToolTipText("What happens during a pause is left out of the clip");
        clip.setToolTipText("Clip what just happened, and the seconds after it. Give it a hotkey under Screenshots, in the plugin settings");
        clip.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        card.add(left(buttons));
        card.add(gap(10));
        card.add(left(clip));
        card.add(gap(4));
        browse.setToolTipText("Opens your clips on droptracker.io. You don't need to sign in");
        browse.setMaximumSize(new Dimension(Integer.MAX_VALUE, 28));
        JPanel refused = vbox(SURFACE_1);
        browse.addActionListener(e -> {
            browse.setEnabled(false);
            recorder.browse(problem -> {
                browse.setEnabled(true);
                refused.removeAll();
                if (problem != null) {
                    refused.add(ExtrasPanel.wrapped(problem, 80));
                }
                card.revalidate();
            });
        });
        card.add(left(browse));
        card.add(left(refused));
        card.add(gap(4));
        JSpinner before = number(config.videoBefore(), 1, ReplayRecorder.MAX_BEFORE, 5, v -> save("videoBefore", v));
        JSpinner after = number(config.videoAfter(), 1, ReplayRecorder.MAX_AFTER, 1, v -> save("videoAfter", v));
        card.add(seconds(before, after));
        return left(card);
    }

    private JComponent moment(SubmissionType type) {
        JPanel card = ExtrasPanel.card(null);
        JCheckBox box = check(type.label, ReplayRecorder.chosen(config).contains(type.name()), on -> {
            List<String> picked = new ArrayList<>();
            boxes.forEach((t, b) -> {
                if (b.isSelected()) {
                    picked.add(t.name());
                }
            });
            save("videoEvents", String.join(",", picked));
            update();
        });
        boxes.put(type, box);
        card.add(box);

        JComponent off = ExtrasPanel.wrapped("Turned off under Tracking in the plugin settings.", 80);
        untracked.put(type, off);
        card.add(off);

        JPanel more = vbox(SURFACE_1);
        if (type == DROP) {
            more.add(line("Worth at least (gp)", number(config.videoDropValue(), 0, Integer.MAX_VALUE, 100_000, v -> save("videoDropValue", v))));
            more.add(check("Notable untradeables", config.videoUntradeables(), on -> save("videoUntradeables", on)));
        } else if (type == LEVEL_UP) {
            more.add(line("From level", number(config.videoMinLevel(), 1, 99, 1, v -> save("videoMinLevel", v))));
        } else if (type == KILL_TIME) {
            more.add(check("The whole kill", config.videoWholeKill(), on -> save("videoWholeKill", on)));
        } else if (type == BOSS_KILL) {
            more.add(check("The whole kill", config.videoWholeBoss(), on -> save("videoWholeBoss", on)));
        } else if (type == PVP_KILL) {
            more.add(check("The whole fight", config.videoWholePvp(), on -> save("videoWholePvp", on)));
        }
        int[] length = ReplayRecorder.length(config, type);
        JSpinner[] pair = {number(length[0], 1, ReplayRecorder.MAX_BEFORE, 5, v -> saveLengths()),
            number(length[1], 1, ReplayRecorder.MAX_AFTER, 1, v -> saveLengths())};
        lengths.put(type, pair);
        more.add(seconds(pair[0], pair[1]));
        for (Component c : more.getComponents()) {
            if (c instanceof JCheckBox) {
                ((JCheckBox) c).setBorder(new EmptyBorder(2, 16, 2, 0));
            }
        }
        details.put(type, more);
        card.add(left(more));
        return left(card);
    }

    private void saveLengths() {
        List<String> all = new ArrayList<>();
        lengths.forEach((type, pair) -> all.add(type.name() + "=" + pair[0].getValue() + ":" + pair[1].getValue()));
        save("videoLengths", String.join(",", all));
    }

    private void update() {
        ReplayRecorder.Status now = recorder.status();
        boolean mine = now == ReplayRecorder.Status.RECORDING || now == ReplayRecorder.Status.PAUSED;
        String time = String.format("%d:%02d of %d:00", recorder.seconds() / 60, recorder.seconds() % 60, ReplayRecorder.MAX_LONG / 60);
        String text = now == ReplayRecorder.Status.READY ? "Ready"
            : now == ReplayRecorder.Status.LOGGED_OUT ? "Log in to record"
            : now == ReplayRecorder.Status.CLIPPING ? "Recording a clip..."
            : now == ReplayRecorder.Status.RECORDING ? "Recording, " + time
            : now == ReplayRecorder.Status.PAUSED ? "Paused, " + time
            : "Off: see Screenshots, in the settings";
        status.setText(text);
        status.setToolTipText(now == ReplayRecorder.Status.OFF
            ? "Turn on Capture video clips under Screenshots in the plugin settings. It also needs Use API, under Advanced." : null);
        status.setForeground(now == ReplayRecorder.Status.RECORDING ? RED
            : now == ReplayRecorder.Status.PAUSED ? EMBER : TEXT_MUTED);
        start.setEnabled(now == ReplayRecorder.Status.READY || now == ReplayRecorder.Status.CLIPPING);
        pause.setEnabled(mine);
        pause.setText(now == ReplayRecorder.Status.PAUSED ? "Resume" : "Pause");
        stop.setEnabled(mine);
        Keybind key = config.videoHotkey();
        clip.setText(Keybind.NOT_SET.equals(key) ? "Clip now" : "Clip now (" + key + ")");
        clip.setEnabled(now == ReplayRecorder.Status.READY);
        boxes.forEach((type, box) -> {
            boolean tracked = SubmissionManager.tracks(config, type);
            box.setEnabled(tracked);
            untracked.get(type).setVisible(!tracked);
            details.get(type).setVisible(tracked && box.isSelected());
        });
    }

    private void save(String key, Object value) {
        configManager.setConfiguration(DropTrackerConfig.GROUP, key, String.valueOf(value));
    }

    private static JCheckBox check(String text, boolean on, Consumer<Boolean> changed) {
        JCheckBox box = plain(new JCheckBox(text, on));
        box.setFont(FontManager.getRunescapeSmallFont());
        box.setForeground(TEXT);
        box.setBackground(SURFACE_1);
        box.addActionListener(e -> changed.accept(box.isSelected()));
        left(box);
        return box;
    }

    private static JSpinner number(int value, int min, int max, int step, Consumer<Object> changed) {
        JSpinner spinner = new JSpinner(new SpinnerNumberModel(Math.max(min, Math.min(max, value)), min, max, step));
        spinner.setFont(FontManager.getRunescapeSmallFont());
        spinner.addChangeListener(e -> changed.accept(spinner.getValue()));
        // As wide as the longest value would need otherwise, which is billions of gp.
        spinner.setPreferredSize(new Dimension(max > 100 ? 90 : 42, 22));
        return spinner;
    }

    private static JComponent seconds(JSpinner before, JSpinner after) {
        JPanel row = row();
        row.add(small("Before", TEXT_MUTED));
        row.add(before);
        row.add(small("After", TEXT_MUTED));
        row.add(after);
        row.add(small("sec", TEXT_MUTED));
        return row;
    }

    private static JComponent line(String text, JSpinner value) {
        JPanel row = row();
        row.add(small(text, TEXT_MUTED));
        row.add(value);
        return row;
    }

    private static JPanel row() {
        JPanel row = new FitPanel(new FlowLayout(FlowLayout.LEFT, 4, 2));
        row.setBackground(SURFACE_1);
        left(row);
        return row;
    }

}
