package io.droptracker.ui.pages;

import static io.droptracker.ui.DropTrackerTheme.*;
import lombok.AccessLevel;
import lombok.RequiredArgsConstructor;
import lombok.AllArgsConstructor;
import io.droptracker.DropTrackerConfig;
import io.droptracker.api.*;
import io.droptracker.models.api.PanelCard;
import io.droptracker.models.submissions.RecentSubmission;
import io.droptracker.ui.components.*;
import net.runelite.api.Client;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.*;
import net.runelite.client.util.LinkBrowser;

import javax.annotation.Nullable;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;
import java.awt.event.*;
import java.util.List;
import java.util.concurrent.*;
import java.util.function.*;

/**
 * The shell the Players and Groups pages share: a search header over a content
 * area that swaps between the default view, a loading state, an error and a
 * detail card. Both pages lay their detail cards out the same way.
 */
@RequiredArgsConstructor(access = AccessLevel.PACKAGE)
abstract class SearchPage {
    protected final Client client;
    protected final DropTrackerConfig config;
    protected final DropTrackerApi api;
    protected final ItemManager itemManager;

    // UI components that we need to update
    protected JPanel contentPanel;
    protected JTextField searchField;

    protected abstract void showDefaultState();

    protected JPanel create(String title, String searchHint, Runnable onSearch) {
        JPanel mainPanel = vbox(SURFACE_0);

        LeaderboardComponents.HeaderResult headerResult = LeaderboardComponents.createHeaderPanel(title, searchHint, onSearch);
        searchField = headerResult.searchField;

        // Content panel that will change based on state
        contentPanel = vbox(SURFACE_0);
        left(contentPanel);

        showDefaultState();

        mainPanel.add(headerResult.panel);
        mainPanel.add(gap(10));
        mainPanel.add(contentPanel);
        mainPanel.add(Box.createVerticalGlue());
        return mainPanel;
    }

    /** Replaces whatever the content area shows. */
    protected void show(JComponent view) {
        contentPanel.removeAll();
        contentPanel.add(view);
        refreshView(contentPanel);
    }

    /** Clears the search box and goes back to the default view. */
    protected void reset() {
        searchField.setText("");
        showDefaultState();
    }

    protected void showSearchError(String message) {
        show(StateViews.error(message, "Back to Search", this::reset));
    }

    /**
     * Shows {@code loadingText}, runs {@code lookup} off the EDT, then shows
     * the result. Keeps the failure cause so the user can tell "doesn't exist"
     * apart from "the API call failed".
     */
    protected <R> void runSearch(String loadingText, Callable<R> lookup, Consumer<R> onFound, String notFoundMessage) {
        show(StateViews.loading(loadingText));
        CompletableFuture.supplyAsync(() -> {
            try {
                return new SearchOutcome<>(lookup.call(), null);
            } catch (Exception e) {
                return new SearchOutcome<R>(null, e);
            }
        }).thenAccept(outcome -> SwingUtilities.invokeLater(() -> {
            if (outcome.result != null) {
                onFound.accept(outcome.result);
            } else if (outcome.error == null || isNotFound(outcome.error)) {
                showSearchError(notFoundMessage);
            } else {
                showSearchError("Search failed — the DropTracker API could not be reached. Please try again.");
            }
        }));
    }

    private static boolean isNotFound(Exception e) {
        String message = e.getMessage();
        return message != null && message.contains("status: 404");
    }

    @AllArgsConstructor(access = AccessLevel.PACKAGE)
    private static class SearchOutcome<R> {
        final R result;
        final Exception error;

    }

    /* ===================== default view pieces ===================== */

    protected static JPanel defaultPanel() {
        JPanel panel = vbox(SURFACE_0);
        center(panel);
        return panel;
    }

    protected static JLabel instructions(String text) {
        JLabel label = label(text, FontManager.getRunescapeFont(), TEXT_MUTED);
        center(label);
        label.setHorizontalAlignment(JLabel.CENTER);
        return label;
    }

    /** A full-width row holding one centered button. */
    protected static JPanel buttonRow(Component button, int gap) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.CENTER, gap, gap));
        row.setBackground(SURFACE_0);
        center(row);
        row.setMaximumSize(new Dimension(Integer.MAX_VALUE, 30));
        row.setPreferredSize(new Dimension(PluginPanel.PANEL_WIDTH, 30));
        row.add(button);
        return row;
    }

    /* ===================== detail card pieces ===================== */

    protected void addLeaderboard(JPanel page, String loading, Supplier<PanelCard.Top> loader,
                                  String title, String nameColumn, Consumer<PanelCard.Row> onRowClick) {
        if (config.useApi()) {
            JPanel placeholder = StateViews.loading(loading);
            page.add(placeholder);
            page.add(gap(10));
            LeaderboardComponents.loadLeaderboard(placeholder, loader,
                top -> LeaderboardComponents.createLeaderboardTable(title, nameColumn, top.rows(), onRowClick));
        }
    }

    protected static JPanel statsGrid(JComponent... boxes) {
        JPanel stats = new FitPanel(new GridLayout(0, 2, 5, 5));
        stats.setBackground(SURFACE_1);
        left(stats);
        stats.setBorder(new EmptyBorder(10, 0, 10, 0));
        for (JComponent box : boxes) {
            stats.add(box);
        }
        return stats;
    }

    protected static JButton actionButton(String text) {
        JButton button = button(text);
        button.setMargin(new Insets(0, 5, 0, 5));
        return button;
    }

    /** Recent submissions, or a placeholder carrying {@code emptyText}. */
    protected JPanel recent(List<RecentSubmission> submissions, boolean group, String emptyText) {
        return submissions != null && !submissions.isEmpty()
            ? PanelElements.createRecentSubmissionPanel(submissions, itemManager, client, group)
            : PanelElements.createRecentSubmissionsPlaceholder(emptyText);
    }

    /* ===================== server-composed cards ===================== */

    /** The page's own actions: player, lootboard, refresh. */
    protected abstract void onCardAction(String type, @Nullable String value);

    /** The header icon, if this page's cards have one. */
    @Nullable
    protected JComponent cardIcon(PanelCard card) {
        return null;
    }

    /**
     * Draws a detail card the server composed (api/panel_cards.py): every
     * string is escaped or set as plain text, and links are built here, on
     * our own hosts.
     */
    protected void showCard(PanelCard card) {
        JComponent icon = cardIcon(card);
        // Text wraps to what the icon and the clear button leave of the row.
        int width = PluginPanel.PANEL_WIDTH - (icon != null ? 150 : 80);
        JPanel names = vbox(SURFACE_1);
        names.add(left(richLabel(html(card.getTitle(), width), FontManager.getRunescapeBoldFont(),
            TEXT)));
        PanelCard.Subtitle sub = card.getSubtitle();
        if (sub != null) {
            names.add(gap(5));
            JLabel label = small(sub.getText(),
                "good".equals(sub.getTone()) ? GREEN
                    : "warn".equals(sub.getTone()) ? EMBER : TEXT_MUTED);
            label.setToolTipText(html(sub.getTip(), 0));
            names.add(left(label));
        }
        List<String> lines = new java.util.ArrayList<>();
        if (card.getDescription() != null && !card.getDescription().isEmpty()) {
            lines.add(card.getDescription());
        }
        if (card.getListTitle() != null) {
            lines.add(card.getListTitle());
        }
        lines.addAll(card.getList());
        for (String line : lines) {
            names.add(left(smallHtml(html(line, width),
                TEXT_MUTED)));
        }

        // Fitted: the page is as tall as the tallest tab, and the header would take the spare height.
        JPanel header = new FitPanel(new BorderLayout(10, 0));
        header.setBackground(SURFACE_1);
        left(header);
        if (icon != null) {
            header.add(top(icon), BorderLayout.WEST);
        }
        header.add(names, BorderLayout.CENTER);
        header.add(top(LeaderboardComponents.createClearButton(this::reset)), BorderLayout.EAST);

        JPanel stats = vbox(SURFACE_1);
        stats.add(statsGrid(card.getStats().stream().filter(s -> s.getIcons().isEmpty())
            .map(this::statBox).toArray(JComponent[]::new)));
        card.getStats().stream().filter(s -> !s.getIcons().isEmpty()).forEach(s -> stats.add(iconBox(s)));
        // One button per row: two side by side don't fit the panel's width.
        JPanel actions = vbox(SURFACE_1);
        left(actions);
        for (PanelCard.Button b : card.getActions()) {
            Runnable run = () -> perform(b.getAction());
            JButton button;
            if ("lootboard".equals(b.getIcon())) {
                button = PanelElements.createLootboardButton(b.getLabel(), "Click to view the lootboard", run);
            } else {
                button = actionButton(b.getLabel());
                if ("external".equals(b.getIcon())) {
                    button.setIcon(PanelElements.getExternalLinkIcon());
                }
                button.addActionListener(e -> run.run());
            }
            JPanel row = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 2));
            row.setOpaque(false);
            left(row);
            row.add(button);
            row.setMaximumSize(new Dimension(Integer.MAX_VALUE, row.getPreferredSize().height));
            actions.add(row);
        }
        showCard(header, left(stats), recent(card.getRecent(), card.isRecentGroup(), card.getRecentEmpty()),
            actions);
    }


    /** A tile across the card with a row of small pictures, each named on hover. */
    private JComponent iconBox(PanelCard.Stat stat) {
        JPanel box = new FitPanel(new BorderLayout());
        box.setBackground(SURFACE_2);
        box.setBorder(cardBorder(5, 5, 5, 5));
        JLabel name = small(stat.getLabel(), TEXT_MUTED);
        name.setHorizontalAlignment(JLabel.CENTER);
        box.add(name, BorderLayout.NORTH);
        JPanel row = new JPanel(new FlowLayout(FlowLayout.CENTER, 4, 2));
        row.setOpaque(false);
        for (PanelCard.Icon icon : stat.getIcons()) {
            JLabel picture = new JLabel();
            picture.setPreferredSize(new Dimension(20, 20));
            picture.setToolTipText(PanelElements.tip(icon.getTip()));
            onClick(picture, () -> perform(stat.getAction()));
            CompletableFuture.supplyAsync(() -> PanelElements.fetchImage(DropTrackerUrls.image(icon.getPath())))
                .thenAccept(image -> SwingUtilities.invokeLater(() -> picture.setIcon(image == null ? null
                    : new ImageIcon(image.getScaledInstance(20, 20, Image.SCALE_SMOOTH)))));
            row.add(picture);
        }
        box.add(row, BorderLayout.CENTER);
        return left(box);
    }

    /** A stat tile; one with an action is clickable and lights up on hover. */
    private JComponent statBox(PanelCard.Stat stat) {
        JPanel box = PanelElements.createStatBox(stat.getLabel(), stat.getValue());
        if (stat.getAction() != null) {
            box.setToolTipText(html(stat.getTip(), 0));
            onClick(box, () -> perform(stat.getAction()));
            onHover(box, () -> box.setBackground(SURFACE_3), () -> box.setBackground(SURFACE_2));
        }
        return box;
    }

    private void perform(@Nullable PanelCard.Action action) {
        if (action == null || action.getType() == null) {
            return;
        }
        String value = action.getValue();
        if ("web".equals(action.getType()) && value != null) {
            LinkBrowser.browse(DropTrackerUrls.web(value.split("/")).toString());
        } else if ("discord".equals(action.getType())) {
            okhttp3.HttpUrl invite = DropTrackerUrls.discordInvite(value);
            if (invite != null) {
                LinkBrowser.browse(invite.toString());
            }
        } else {
            onCardAction(action.getType(), value);
        }
    }

    /** Escaped for a Swing HTML label (it would fetch a remote {@code <img>}); newlines kept. */
    @Nullable
    private static String html(@Nullable String text, int width) {
        return text == null ? null : "<html>" + (width > 0 ? "<div style='width:" + width + "px'>" : "")
            + PanelElements.escapeHtml(text).replace("\n", "<br/>") + "</html>";
    }

    /** Pins a header piece to the top instead of stretching it down the row. */
    private static JComponent top(JComponent c) {
        JPanel wrap = new JPanel(new BorderLayout());
        wrap.setOpaque(false);
        wrap.add(c, BorderLayout.NORTH);
        return wrap;
    }


    /** Shows a detail card: header, stats, recent submissions, actions. */
    protected void showCard(JPanel header, JPanel stats, JPanel recent, JPanel actions) {
        JPanel card = vbox(SURFACE_1);
        card.setBorder(cardBorder(10, 10, 10, 10));
        card.add(header);
        card.add(gap(10));
        card.add(stats);
        card.add(gap(10));
        card.add(recent);
        card.add(gap(10));
        card.add(actions);
        show(card);
    }
}
