package io.droptracker.ui.pages;

import static io.droptracker.ui.DropTrackerTheme.*;
import io.droptracker.DropTrackerConfig;
import io.droptracker.api.*;
import io.droptracker.models.api.*;
import io.droptracker.ui.*;
import io.droptracker.ui.components.*;
import net.runelite.api.Client;
import net.runelite.client.game.ItemManager;
import net.runelite.client.util.LinkBrowser;
import javax.annotation.Nullable;

import okhttp3.*;

import javax.imageio.ImageIO;
import javax.swing.*;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.util.concurrent.CompletableFuture;

public class GroupPanel extends SearchPage {
    private final DropTrackerPanel panel;

    private int currentGroupId = 2; // Track group ID instead of URL

    /**
     * Name of the group currently shown in the detail view. Used to make sure a
     * late-arriving async enrichment doesn't clobber a newer view.
     */
    private String activeDetailGroupName;

    public GroupPanel(Client client, DropTrackerConfig config, DropTrackerApi api, ItemManager itemManager, DropTrackerPanel panel) {
        super(client, config, api, itemManager);
        this.panel = panel;
        // Redirects off: group icons load from a hardcoded base, and following a
        // redirect would let the response choose the host instead.
    }

    public JPanel create() {
        return create("DropTracker - Groups", "Search for a group", () -> performGroupSearch(""));
    }

    @Override
    protected void showDefaultState() {
        activeDetailGroupName = null;
        contentPanel.removeAll();

        JPanel defaultPanel = defaultPanel();
        defaultPanel.add(instructions("Search for a group by name above"));
        defaultPanel.add(gap(5));

        addLeaderboard(defaultPanel, "Loading top groups…", api::getTopGroups, "Top Groups", "Name", this::showGroupDetailsFromRow);

        defaultPanel.add(buttonRow(PanelElements.createExternalLinkButton("Register your group", "Put your clan on the DropTracker from here", false, panel::openRegister), 0));
        defaultPanel.add(gap(5));
        defaultPanel.add(buttonRow(PanelElements.createExternalLinkButton("View All Groups", "Click to visit the group page", true, () -> LinkBrowser.browse(DropTrackerUrls.web("groups").toString())), 0));
        defaultPanel.add(Box.createVerticalGlue());
        show(defaultPanel);
    }


    public void performGroupSearch(String directQuery) {
        String searchQuery = directQuery.equalsIgnoreCase("") ? searchField.getText().trim() : directQuery;

        if (searchQuery.isEmpty()) {
            JOptionPane.showMessageDialog(contentPanel, "Please enter a group name to search for.");
            return;
        }

        runSearch("Searching for group…", () -> api.searchCard("/group_search", searchQuery), this::showGroupCard,
            "Group '" + searchQuery + "' was not found.");
    }

    @Override
    protected void showSearchError(String message) {
        activeDetailGroupName = null;
        super.showSearchError(message);
    }

    /**
     * Instantly shows the preview card a top-groups row carries (name, rank,
     * total loot, members, top member), then swaps in the full card from
     * /group_search once it arrives. Never blocks on the network.
     */
    private void showGroupDetailsFromRow(PanelCard.Row row) {
        final String groupName = row.getName();
        if (groupName == null || groupName.trim().isEmpty()) {
            return;
        }
        if (row.getCard() == null) {
            performGroupSearch(groupName);
            return;
        }
        showGroupCard(row.getCard());

        // Enrich in the background; drop the result if the user has navigated away.
        CompletableFuture.supplyAsync(() -> {
            try {
                return api.searchCard("/group_search", groupName);
            } catch (Exception e) {
                return null;
            }
        }).thenAccept(full -> SwingUtilities.invokeLater(() -> {
            if (full != null && groupName.equals(activeDetailGroupName)) {
                showGroupCard(full);
            }
        }));
    }

    private void showGroupCard(PanelCard card) {
        activeDetailGroupName = card.getTitle();
        if (card.getGroupId() != null) {
            currentGroupId = card.getGroupId();
            PanelElements.loadLootboardForGroup(currentGroupId);
        }
        PanelElements.cachedGroupName = card.getTitle();
        showCard(card);
    }

    @Override
    protected JComponent cardIcon(PanelCard card) {
        BufferedImage placeholderImg = new BufferedImage(50, 50, BufferedImage.TYPE_INT_ARGB);
        JLabel groupIcon = new JLabel(new ImageIcon(placeholderImg));
        groupIcon.setBackground(SURFACE_2);
        fixedSize(groupIcon, 50, 50);
        loadGroupIcon(groupIcon, card.getIconPath());
        return groupIcon;
    }

    @Override
    protected void onCardAction(String type, String value) {
        if ("player".equals(type) && value != null) {
            panel.openPlayer(value);
        } else if ("lootboard".equals(type)) {
            PanelElements.showLootboardForGroup(client, currentGroupId);
        }
    }



    /**
     * Downloads the group icon, scales it to 50×50, then swaps it into the given label.
     * This runs off the EDT to avoid blocking the UI.
     *
     * @param imagePath path under {@code /img/} supplied by the API, e.g.
     *                  {@code "clans/2/icon.png"}. Not a URL — the host is decided
     *                  by {@link DropTrackerUrls#image}.
     */
    private void loadGroupIcon(JLabel iconLabel, String imagePath) {
        if (imagePath == null || imagePath.trim().isEmpty()) {
            return; // nothing to load
        }

        // we can't load gifs in swing panels natively, so we swap for a png alternative hoping it exists
        String pngPath = imagePath.replace(".gif", ".png");
        HttpUrl pngUrl = DropTrackerUrls.image(pngPath);
        HttpUrl originalUrl = DropTrackerUrls.image(imagePath);

        CompletableFuture.supplyAsync(() -> {
            BufferedImage image = PanelElements.fetchImage(pngUrl);
            return image != null || pngPath.equals(imagePath) ? image : PanelElements.fetchImage(originalUrl);
        }).thenAccept(image -> {
            if (image != null) {
                SwingUtilities.invokeLater(() -> iconLabel.setIcon(new ImageIcon(image.getScaledInstance(50, 50, Image.SCALE_SMOOTH))));
            }
        });
    }


}
