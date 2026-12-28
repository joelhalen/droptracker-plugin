package io.droptracker.ui.pages;

import static io.droptracker.ui.DropTrackerTheme.*;
import lombok.RequiredArgsConstructor;
import io.droptracker.api.*;
import io.droptracker.DropTrackerConfig;
import io.droptracker.ui.*;
import io.droptracker.ui.components.*;
import net.runelite.api.Client;
import net.runelite.client.ui.*;
import net.runelite.client.util.LinkBrowser;

import javax.annotation.Nullable;
import javax.swing.*;
import javax.swing.border.EmptyBorder;
import java.awt.*;

@RequiredArgsConstructor
public class HomePanel {
    private final DropTrackerConfig config;
    private final DropTrackerApi api;
    private final Client client;
    private final DropTrackerPanel panel;

    // Store references for dynamic updates
    private JPanel homePanel;
    private @Nullable JPanel playerButtonRow;
    private int playerButtonIndex = -1; // Tracks where to insert the button

    public JPanel create() {
        homePanel = vbox(SURFACE_0);
        homePanel.setBorder(new EmptyBorder(5, 0, 5, 0));

        // Set maximum width to prevent expansion
        homePanel.setMaximumSize(new Dimension(PluginPanel.PANEL_WIDTH, Integer.MAX_VALUE));

        // When the API is disabled, lead with a call-to-action explaining what it unlocks.
        if (!config.useApi()) {
            homePanel.add(createApiCtaCard());
            homePanel.add(gap(8));
        }

        final JPanel welcomeMessagePanel = PanelElements.createCollapsiblePanel("Welcome to the DropTracker", PanelElements.getLatestWelcomeContent(api), true);

        final JPanel patchNotesPanel = PanelElements.createCollapsiblePanel("News / Updates", PanelElements.getLatestUpdateContent(api), false);

        homePanel.add(welcomeMessagePanel);
        homePanel.add(gap(8));

        // Global lootboard button row — a 1-cell grid so the button fills the
        // panel's full width instead of hugging its text.
        JButton viewGlobalButton = PanelElements.createLootboardButton("Global Lootboard", "Click to view the global lootboard", () -> PanelElements.showLootboardForGroup(client, 2));
        viewGlobalButton.setMargin(new Insets(3, 3, 3, 3));
        viewGlobalButton.setHorizontalAlignment(SwingConstants.CENTER);

        JPanel buttonPanel = new JPanel(new GridLayout(1, 1, 5, 0));
        buttonPanel.setBackground(SURFACE_0);
        left(buttonPanel);
        buttonPanel.setMaximumSize(new Dimension(PluginPanel.PANEL_WIDTH, 30));
        buttonPanel.add(viewGlobalButton);
        homePanel.add(buttonPanel);

        // Note: playerButtonIndex will be set to the next component index
        playerButtonIndex = homePanel.getComponentCount();

        // Initialize player button (will add if config is available)
        updatePlayerButton();

        homePanel.add(gap(8));
        homePanel.add(patchNotesPanel);
        homePanel.add(gap(8));
        homePanel.add(createQuickLinks());
        // Collect leftover vertical space here instead of stretching the cards.
        homePanel.add(Box.createVerticalGlue());

        return homePanel;
    }

    /**
     * Prominent card shown when the API integration is disabled, explaining what
     * enabling it adds. The rest of the plugin (Discord webhook notifications) still
     * works without it.
     */
    private JPanel createApiCtaCard() {
        JPanel card = vbox(SURFACE_1);
        card.setBorder(accentCardBorder(10, 10, 10, 10));
        card.setMaximumSize(new Dimension(PluginPanel.PANEL_WIDTH, 170));
        left(card);

        JLabel title = bold("Unlock the full DropTracker", GOLD);
        left(title);

        JTextArea body = PanelElements.bodyText(
            "Turn on \"Use API\" (settings, under Advanced) to unlock:\n"
            + "- Live top player & group leaderboards\n"
            + "- Player and group lookups\n"
            + "- Submission tracking with retries\n"
            + "- In-game event updates", TEXT_MUTED);
        body.setBorder(new EmptyBorder(5, 0, 5, 0));
        left(body);

        JButton learnMore = button("Learn more");
        learnMore.setToolTipText("Read about the DropTracker API");
        left(learnMore);
        learnMore.addActionListener(e -> LinkBrowser.browse(DropTrackerUrls.web("docs", "runelite-plugin").toString()));

        card.add(title);
        card.add(body);
        card.add(learnMore);

        return card;
    }

    /** 2x2 grid of quick links: docs, discord, suggestions, bug reports. */
    private JPanel createQuickLinks() {
        JPanel quickAccessPanel = vbox(SURFACE_0);
        left(quickAccessPanel);

        JPanel links = new JPanel(new GridLayout(2, 2, 5, 8));
        links.setBackground(SURFACE_0);
        links.add(linkButton("Read the Docs", "docs"));
        links.add(linkButton("Join Discord", "discord"));
        links.add(linkButton("Suggest Features", "suggestions"));
        links.add(linkButton("Report a Bug", "tickets"));
        quickAccessPanel.add(links);
        quickAccessPanel.setMaximumSize(new Dimension(PluginPanel.PANEL_WIDTH, 68));
        return quickAccessPanel;
    }

    private JButton linkButton(String text, String page) {
        JButton button = button(text);
        button.addActionListener(e -> LinkBrowser.browse(DropTrackerUrls.web(page).toString()));
        button.setMargin(new Insets(0, 0, 0, 0));
        return button;
    }

    /**
     * Updates the player button based on current config state.
     * Can be called dynamically when the config changes.
     */
    public void updatePlayerButton() {
        if (homePanel == null) {
            return; // Panel not initialized yet
        }

        // Remove existing player button if it exists
        if (playerButtonRow != null) {
            homePanel.remove(playerButtonRow);
            playerButtonRow = null;
        }

        // Add player button if the API is on and an account has been seen
        if (config.useApi() && config.lastAccountName() != null && !config.lastAccountName().isEmpty()) {
            playerButtonRow = new JPanel(new GridLayout(1, 1));
            playerButtonRow.setBackground(SURFACE_0);
            left(playerButtonRow);
            playerButtonRow.setMaximumSize(new Dimension(PluginPanel.PANEL_WIDTH, 30));

            JButton playerStatsButton = button("View your Stats");
            playerStatsButton.addActionListener(e -> panel.openPlayer(config.lastAccountName()));
            playerStatsButton.setMargin(new Insets(0, 0, 0, 0));

            playerButtonRow.add(playerStatsButton);

            // Insert at the correct position (after the global lootboard button)
            homePanel.add(playerButtonRow, playerButtonIndex);
        }

        // Refresh the panel
        refreshView(homePanel);
    }
}
