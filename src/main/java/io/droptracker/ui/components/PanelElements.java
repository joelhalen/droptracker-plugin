package io.droptracker.ui.components;

import static java.awt.BorderLayout.*;
import static io.droptracker.ui.DropTrackerTheme.*;
import io.droptracker.*;
import io.droptracker.api.*;
import io.droptracker.models.submissions.RecentSubmission;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Client;
import net.runelite.client.game.ItemManager;
import net.runelite.client.ui.*;
import net.runelite.client.util.*;
import okhttp3.*;

import javax.annotation.Nullable;
import javax.imageio.ImageIO;
import javax.swing.*;
import javax.swing.border.*;
import java.awt.*;
import java.awt.event.*;
import java.awt.image.BufferedImage;
import java.util.function.Consumer;
import java.util.List;
import java.util.concurrent.CompletableFuture;

@Slf4j
public class PanelElements {


    private static final ImageIcon COLLAPSED_ICON = icon("collapse", TEXT_MUTED);
    private static final ImageIcon EXPANDED_ICON = icon("expand", TEXT_MUTED);
    private static final ImageIcon BOARD_ICON = icon("board", null);
    private static final ImageIcon EXTERNAL_LINK_ICON = icon("external-link", TEXT_MUTED);
    public static @Nullable BufferedImage cachedLootboardImage;
    public static String cachedGroupName = "All Players";
    private static Integer cachedGroupId = null; // Track which group's lootboard is currently cached
    private static long cachedLootboardAtMs = 0;

    /**
     * Shared RuneLite OkHttpClient, set once at panel construction. These UI
     * helpers are static, so the client is injected via {@link #setHttpClient}
     * rather than a constructor.
     *
     * <p>Redirects are disabled: every URL we fetch is built from a hardcoded base
     * in {@link DropTrackerUrls}, and following a redirect would hand that decision
     * back to the server.
     */
    private static OkHttpClient httpClient;

    /**
     * Whether the user has switched on API connections. Lootboards are served from
     * our own host, so every fetch below is gated on this: with the API integration
     * disabled the plugin makes no request to a droptracker.io host at all.
     *
     * <p>Kept in sync by the panel being rebuilt whenever {@code useApi} changes,
     * which calls {@link #setHttpClient} again.
     */
    private static boolean apiEnabled;

    public static void setHttpClient(OkHttpClient client, boolean apiEnabled) {
        httpClient = client == null ? null : client.newBuilder()
            .followRedirects(false)
            .followSslRedirects(false)
            .build();
        PanelElements.apiEnabled = apiEnabled;
        // Preload the default global group (2) lootboard now that a client exists.
        // The static initializer can't do this because it runs before the client is set.
        loadLootboardForGroup(2);
    }

    /**
     * Fetches an image through the shared OkHttpClient. Takes an {@link HttpUrl}
     * rather than a String so that a raw value from an API response cannot reach
     * here — callers must go through {@link DropTrackerUrls} to get one.
     * A non-image body decodes to null; any failure returns null.
     */
    @Nullable
    public static BufferedImage fetchImage(@Nullable HttpUrl imageUrl) {
        if (httpClient == null || imageUrl == null) {
            return null;
        }
        Request request = new Request.Builder().url(imageUrl).build();
        try (Response response = httpClient.newCall(request).execute()) {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                return null;
            }
            return ImageIO.read(body.byteStream());
        } catch (Exception e) {
            log.debug("Image fetch failed for {}: {}", imageUrl, e.getMessage());
            return null;
        }
    }

    /** Lootboards regenerate server-side; refetch after this long instead of caching forever. */
    private static final long LOOTBOARD_CACHE_TTL_MS = 10 * 60 * 1000;

    private static boolean isLootboardCacheValid(int groupId) {
        return cachedGroupId != null && cachedGroupId == groupId && cachedLootboardImage != null
            && (System.currentTimeMillis() - cachedLootboardAtMs) < LOOTBOARD_CACHE_TTL_MS;
    }

    private static ImageIcon icon(String file, @Nullable Color tint) {
        BufferedImage image = ImageUtil.loadImageResource(DropTrackerPlugin.class, "util/" + file + ".png");
        return new ImageIcon((tint != null ? ImageUtil.recolorImage(image, tint) : image).getScaledInstance(16, 16, Image.SCALE_SMOOTH));
    }

    /**
     * Get the collapsed icon for collapsible panels
     *
     * @return ImageIcon for collapsed state
     */
    public static ImageIcon getCollapsedIcon() {
        return COLLAPSED_ICON;
    }

    /**
     * Get the expanded icon for collapsible panels
     *
     * @return ImageIcon for expanded state
     */
    public static ImageIcon getExpandedIcon() {
        return EXPANDED_ICON;
    }

    /** Small "opens externally" icon (16x16), for buttons that leave the client. */
    public static ImageIcon getExternalLinkIcon() {
        return EXTERNAL_LINK_ICON;
    }

    // Method to load lootboard for a specific group ID
    public static void loadLootboardForGroup(int groupId) {
        loadLootboardForGroup(groupId, null);
    }

    /**
     * {@code /img/clans/<groupId>/lb/lootboard.png} on the hardcoded website host,
     * or null when the API integration is switched off — the single choke point
     * that keeps a disabled plugin from touching our host.
     */
    @Nullable
    private static HttpUrl lootboardUrl(int groupId) {
        if (!apiEnabled) {
            return null;
        }
        return DropTrackerUrls.image("clans/" + groupId + "/lb/lootboard.png");
    }

    // Method to load lootboard for a specific group ID with callback
    public static void loadLootboardForGroup(int groupId, Runnable onComplete) {
        // Check if we already have this group cached
        if (isLootboardCacheValid(groupId)) {
            if (onComplete != null) {
                SwingUtilities.invokeLater(onComplete);
            }
            return;
        }

        HttpUrl imageUrl = lootboardUrl(groupId);
        if (imageUrl == null) {
            if (onComplete != null) {
                SwingUtilities.invokeLater(onComplete);
            }
            return;
        }

        CompletableFuture.supplyAsync(() -> fetchImage(imageUrl)).thenAccept(image -> {
            SwingUtilities.invokeLater(() -> {
                cachedLootboardImage = image;
                cachedGroupId = groupId;
                cachedLootboardAtMs = System.currentTimeMillis();
                // Call the completion callback
                if (onComplete != null) {
                    onComplete.run();
                }
            });
        });
    }

    /**
     * Creates a styled container for submission icons with border and background,
     * with optional enter/exit effects (if an image is provided for the submission)
     */
    public static JLabel createStyledIconContainer(boolean withEffects) {
        JLabel container = new JLabel();
        container.setVerticalAlignment(SwingConstants.CENTER);
        container.setHorizontalAlignment(SwingConstants.CENTER);
        fixedSize(container, 32, 32);

        // Add styling with border and background
        container.setOpaque(true);
        container.setBackground(SURFACE_2);
        container.setBorder(new StrokeBorder(new BasicStroke(1), SURFACE_3));

        // Add hover effect
        if (withEffects) {
            onHover(container, () -> {
                container.setBackground(SURFACE_3);
                container.setCursor(Cursor.getPredefinedCursor(Cursor.HAND_CURSOR));
            }, () -> {
                container.setBackground(SURFACE_2);
                container.setCursor(Cursor.getDefaultCursor());
            });
        }

        return container;
    }

    private static JDialog imageDialog(JFrame parentFrame, String title) {
        JDialog imageDialog = new JDialog(parentFrame, title, false);
        imageDialog.setDefaultCloseOperation(JDialog.DISPOSE_ON_CLOSE);
        return imageDialog;
    }

    /** Fills a fresh image dialog with a click-to-close loading message. */
    private static JLabel showLoading(JDialog imageDialog, JFrame parentFrame, String text) {
        JLabel loadingLabel = bold(text, TEXT);
        loadingLabel.setHorizontalAlignment(JLabel.CENTER);
        loadingLabel.setVerticalAlignment(JLabel.CENTER);
        loadingLabel.setPreferredSize(new Dimension(400, 300));
        loadingLabel.setBackground(SURFACE_1);
        loadingLabel.setOpaque(true);
        addCloseListener(loadingLabel, imageDialog);

        imageDialog.add(loadingLabel);
        imageDialog.pack();
        imageDialog.setLocationRelativeTo(parentFrame);
        return loadingLabel;
    }

    /** Swaps the loading message for the image, or turns it into {@code failure}. */
    private static void showLoaded(JDialog imageDialog, JLabel loadingLabel, JFrame parentFrame,
                                   @Nullable BufferedImage image, String failure) {
        if (image != null) {
            imageDialog.getContentPane().remove(loadingLabel);
            displayImageInDialog(imageDialog, image, parentFrame);
        } else {
            loadingLabel.setText(failure);
            loadingLabel.setForeground(RED);
        }
        refreshView(imageDialog);
    }

    // Method to show lootboard popup for a specific group ID
    public static void showLootboardForGroup(Client client, int groupId) {
        if (cachedGroupName == null) {
            cachedGroupName = "All Players";
        }
        final JFrame parentFrame = getParentFrame(client);
        JDialog imageDialog = imageDialog(parentFrame, cachedGroupName + " - Lootboard");

        // Check if we already have the right group cached
        if (isLootboardCacheValid(groupId)) {
            displayImageInDialog(imageDialog, cachedLootboardImage, parentFrame);
            refreshView(imageDialog);
            imageDialog.setVisible(true);
            return;
        }

        JLabel loadingLabel = showLoading(imageDialog, parentFrame, "Loading group " + groupId + " lootboard...");

        // Start loading BEFORE showing the dialog to avoid modality blocking
        loadLootboardForGroup(groupId, () -> showLoaded(imageDialog, loadingLabel, parentFrame,
            cachedLootboardImage, "Failed to load group " + groupId + " lootboard"));

        imageDialog.setVisible(true);
    }

    /**
     * Generic remote-image pop-out (same machinery as the lootboard dialog):
     * loading placeholder, async fetch via ImageIO (non-image bodies decode to
     * null and show an error instead), click/Esc to close. Used by the Events
     * tab for server-rendered board images.
     */
    public static void showRemoteImage(Client client, String title, @Nullable HttpUrl imageUrl) {
        showUrlImage(client, title, "Loading " + title + "...", imageUrl, null);
    }

    // Method to show submission image popup
    /** Opens a submission's screenshot, or its video when that is all there is. */
    private static void showSubmission(Client client, String submissionType, @Nullable HttpUrl screenshot, @Nullable HttpUrl video) {
        if (screenshot == null) {
            LinkBrowser.browse(video.toString());
            return;
        }
        showUrlImage(client, getSubmissionDialogTitle(submissionType), "Loading " + submissionType + " image...", screenshot, video);
    }

    private static void showUrlImage(Client client, String title, String loadingText, @Nullable HttpUrl imageUrl, @Nullable HttpUrl video) {
        final JFrame parentFrame = getParentFrame(client);
        JDialog imageDialog = imageDialog(parentFrame, title);
        if (video != null) {
            // Videos are only in the clan's Discord, which decides who may watch.
            JButton watch = button("Watch video in Discord");
            watch.addActionListener(e -> LinkBrowser.browse(video.toString()));
            imageDialog.add(watch, SOUTH);
        }
        JLabel loadingLabel = showLoading(imageDialog, parentFrame, loadingText);
        loadUrlImage(imageUrl, imageDialog, loadingLabel, parentFrame);
        imageDialog.setVisible(true);
    }

    private static String getSubmissionDialogTitle(String submissionType) {
        switch (submissionType.toLowerCase()) {
            case "drop":
                return "Drop Submission";
            case "clog":
                return "Collection Log Submission";
            case "pb":
                return "Personal Best Submission";
            default:
                return "Submission";
        }
    }


    private static void loadUrlImage(@Nullable HttpUrl imageUrl, JDialog imageDialog, JLabel loadingLabel, JFrame parentFrame) {
        if (imageUrl == null) {
            loadingLabel.setText("No image URL available");
            loadingLabel.setForeground(RED);
            return;
        }

        CompletableFuture.supplyAsync(() -> fetchImage(imageUrl)).thenAccept(image ->
            SwingUtilities.invokeLater(() -> showLoaded(imageDialog, loadingLabel, parentFrame, image,
                "Failed to load image... (likely a bug on our end)")));
    }

    /**
     * Stat tile mirroring the web stat tiles: small muted label above a bold gold value.
     * Sized by the surrounding grid; intended for 2-column stat grids.
     */
    public static JPanel createStatBox(String label, String value) {
        JPanel box = vbox(SURFACE_2);
        box.setBorder(cardBorder(5, 5, 5, 5));

        JLabel nameLabel = small(label, TEXT_MUTED);
        center(nameLabel);

        JLabel valueLabel = bold(value, GOLD);
        center(valueLabel);
        // Long values are cut to the tile; the tooltip has them whole.
        valueLabel.setToolTipText(tip(value));

        box.add(nameLabel);
        box.add(valueLabel);

        return box;
    }

    /** Body text that the server fills in once it has loaded. */
    private static JPanel loadedText(String initial, Consumer<Consumer<String>> load) {
        JPanel panel = new JPanel(new BorderLayout());
        panel.setBackground(SURFACE_1);
        JTextArea area = bodyText(initial, TEXT_MUTED);
        area.setBorder(new EmptyBorder(5, 5, 5, 5));
        panel.add(area, CENTER);
        load.accept(text -> {
            area.setText(text);
            refreshView(area);
        });
        return panel;
    }

    public static JPanel getLatestWelcomeContent(DropTrackerApi api) {
        return loadedText("Welcome to the DropTracker!", api::getLatestWelcomeString);
    }

    public static JPanel getLatestUpdateContent(DropTrackerApi api) {
        return loadedText("Loading updates...", api::getLatestUpdateString);
    }

    /** Read-only, wrapping, see-through body text. */
    public static JTextArea bodyText(String text, Color color) {
        JTextArea area = new JTextArea(text);
        area.setWrapStyleWord(true);
        area.setLineWrap(true);
        area.setOpaque(false);
        area.setEditable(false);
        area.setFocusable(false);
        area.setForeground(color);
        area.setFont(FontManager.getRunescapeSmallFont());
        return area;
    }

    /** A vertical-only scroll pane without a border. */
    public static JScrollPane scroll(JComponent view, Color background) {
        JScrollPane scroll = new JScrollPane(view, JScrollPane.VERTICAL_SCROLLBAR_AS_NEEDED, JScrollPane.HORIZONTAL_SCROLLBAR_NEVER);
        scroll.setBorder(null);
        scroll.setBackground(background);
        scroll.getViewport().setBackground(background);
        return scroll;
    }
    /**
     * A panel that never grows past its preferred height. In a vertical
     * BoxLayout a plain JPanel reports an unbounded maximum size and swallows
     * every leftover pixel — the cause of cards (and their headers) stretching
     * far below their content.
     */
    public static JPanel heightCappedPanel() {
        return new JPanel() {
            @Override
            public Dimension getMaximumSize() {
                return new Dimension(PluginPanel.PANEL_WIDTH, getPreferredSize().height);
            }
        };
    }

    public static JPanel createCollapsiblePanel(String title, JPanel content, boolean isUnderlined) {
        JPanel panel = heightCappedPanel();
        panel.setLayout(new BoxLayout(panel, BoxLayout.Y_AXIS));
        panel.setBackground(SURFACE_1);
        panel.setBorder(BorderFactory.createLineBorder(SURFACE_3, 1));
        left(panel);

        // Header strip: darker bar with the title and chevron; the whole strip
        // toggles, and its height is pinned to its content.
        JPanel headerPanel = new FitPanel(new BorderLayout());
        headerPanel.setBackground(SURFACE_2);
        headerPanel.setBorder(new EmptyBorder(6, 8, 6, 8));

        JLabel titleLabel = bold(title, isUnderlined ? GOLD : TEXT);

        headerPanel.add(titleLabel, WEST);

        JPanel contentWrapper = new JPanel(new BorderLayout());
        contentWrapper.setBackground(SURFACE_1);
        contentWrapper.setBorder(new EmptyBorder(4, 6, 6, 6));
        contentWrapper.add(content, CENTER);

        // Height follows automatically: the panel's maximum size is derived
        // from its preferred size, which excludes hidden content.
        addToggle(headerPanel, false, collapsed -> {
            contentWrapper.setVisible(!collapsed);
            refreshView(panel);
        });
        onHover(headerPanel, () -> headerPanel.setBackground(SURFACE_3), () -> headerPanel.setBackground(SURFACE_2));

        panel.add(headerPanel);
        panel.add(contentWrapper);

        return panel;
    }

    /** Puts a chevron at the end of a header and makes the whole header open and close its section. */
    public static void addToggle(JPanel header, boolean startCollapsed, Consumer<Boolean> onToggle) {
        JLabel chevron = new JLabel(startCollapsed ? COLLAPSED_ICON : EXPANDED_ICON);
        header.add(chevron, EAST);
        onClick(header, () -> {
            boolean collapsed = chevron.getIcon() == EXPANDED_ICON;
            chevron.setIcon(collapsed ? COLLAPSED_ICON : EXPANDED_ICON);
            onToggle.accept(collapsed);
        });
    }

    public static JFrame getParentFrame(Client client) {
        try {
            if (SwingUtilities.getWindowAncestor(client.getCanvas()) instanceof JFrame) {
                return (JFrame) SwingUtilities.getWindowAncestor(client.getCanvas());
            }
        } catch (Exception ignored) {
        }
        return null;
    }

    public static JButton createExternalLinkButton(String text, String tooltip, boolean withIcon, Runnable action) {
        JButton button = button(text);
        if (withIcon) {
            button.setIcon(EXTERNAL_LINK_ICON);
        }
        button.setToolTipText(tip(tooltip));
        button.setPreferredSize(new Dimension(150, 30));
        button.addActionListener(e -> action.run());
        return button;
    }

    public static JButton createLootboardButton(String text, String tooltip, Runnable action) {
        JButton button = button(text);
        button.setIcon(BOARD_ICON);
        button.setToolTipText(tip(tooltip));
        button.addActionListener(e -> action.run());
        return button;
    }

    public static JPanel createRecentSubmissionPanel(List<RecentSubmission> recentSubmissions,
                                                     ItemManager itemManager, Client client, boolean forGroup) {
        return createRecentSubmissionPanel(recentSubmissions, itemManager, client, forGroup, true);
    }

    /**
     * {@link #createRecentSubmissionPanel(List, ItemManager, Client, boolean)} with
     * {@code withTitle} off for callers that already sit under a heading of their
     * own (the Events tab's collapsible sections) — the grid alone, no second
     * "Recent Submissions" caption and no space reserved for it.
     */
    public static JPanel createRecentSubmissionPanel(List<RecentSubmission> recentSubmissions,
                                                     ItemManager itemManager, Client client,
                                                     boolean forGroup, boolean withTitle) {
        // Without the title block the container is just the 80px grid inside
        // the 10px top/bottom border.
        final int containerHeight = withTitle ? 150 : 100;

        // Main container with title and submissions
        JPanel container = submissionsContainer(containerHeight);

        // Title panel to ensure centering
        JPanel titlePanel = new JPanel();
        titlePanel.setLayout(new BoxLayout(titlePanel, BoxLayout.Y_AXIS)); // Changed to vertical layout
        titlePanel.setBackground(SURFACE_1);
        titlePanel.setMaximumSize(new Dimension(PluginPanel.PANEL_WIDTH - 40, 50)); // Increased from 20 to 50
        titlePanel.setPreferredSize(new Dimension(PluginPanel.PANEL_WIDTH - 40, 50));

        JLabel title = small("Recent Submissions", TEXT);
        center(title); // Center the title

        titlePanel.add(title);
        titlePanel.add(gap(3));

        titlePanel.add(center(small("Click an icon to see more", TEXT_MUTED)));
        titlePanel.add(gap(8));

        // Submissions panel - use FlowLayout wrapper to center the GridBagLayout
        JPanel submissionWrapper = centeredRow(80);

        submissionWrapper.add(submissionGrid(recentSubmissions, itemManager, client, forGroup));

        // Add components to container
        if (withTitle) {
            container.add(titlePanel);
            container.add(gap(5)); // Small gap between title and submissions
        }
        container.add(submissionWrapper);

        return container;
    }

    /**
     * Placeholder shown in place of the recent submissions grid when there is nothing to
     * display (or when the data is still loading). Matches the dimensions of
     * {@link #createRecentSubmissionPanel} so the layout doesn't jump when data arrives.
     */
    public static JPanel createRecentSubmissionsPlaceholder(String message) {
        JPanel container = submissionsContainer(64);

        JPanel titlePanel = centeredRow(20);
        titlePanel.add(small("Recent Submissions", TEXT));

        JPanel contentWrapper = centeredRow(20);

        JLabel messageLabel = small(message, TEXT_MUTED);
        messageLabel.setHorizontalAlignment(JLabel.CENTER);
        contentWrapper.add(messageLabel);

        container.add(titlePanel);
        container.add(gap(5));
        container.add(contentWrapper);

        return container;
    }

    private static JPanel submissionsContainer(int height) {
        JPanel container = vbox(SURFACE_1);
        container.setBorder(new EmptyBorder(10, 0, 10, 0));
        size(container, PluginPanel.PANEL_WIDTH - 40, height);
        left(container); // Keep consistent with parent
        return container;
    }

    /** A fixed-height, panel-wide row that centers what it holds. */
    private static JPanel centeredRow(int height) {
        JPanel row = new JPanel(new FlowLayout(FlowLayout.CENTER, 0, 0));
        row.setBackground(SURFACE_1);
        size(row, PluginPanel.PANEL_WIDTH - 40, height);
        return row;
    }

    /** Up to two rows of five icons, newest first. */
    private static JPanel submissionGrid(List<RecentSubmission> recentSubmissions, ItemManager itemManager, Client client, boolean forGroup) {
        JPanel panel = new JPanel(new GridBagLayout());
        panel.setBackground(SURFACE_1);
        panel.setPreferredSize(new Dimension(PluginPanel.PANEL_WIDTH - 40, 80));
        GridBagConstraints c = new GridBagConstraints();
        c.weightx = 0.2;
        c.weighty = 0.5;
        c.insets = new Insets(1, 1, 1, 1);

        int added = 0;
        for (RecentSubmission submission : recentSubmissions.subList(0, Math.min(recentSubmissions.size(), 10))) {
            try {
                JLabel icon = submissionIcon(submission, itemManager);
                if (icon != null) {
                    icon.setToolTipText(buildSubmissionTooltip(submission, forGroup));
                    HttpUrl screenshot = submission.submissionImageUrl();
                    HttpUrl video = submission.videoUrl();
                    if (screenshot != null || video != null) {
                        onClick(icon, () -> showSubmission(client, submission.getSubmissionType(), screenshot, video));
                    }
                    c.gridx = added % 5;
                    c.gridy = added++ / 5;
                    panel.add(icon, c);
                }
            } catch (Exception e) {
                log.warn("Failed updating submission panel", e);
            }
        }
        if (added == 0) {
            panel.add(small("No recent submissions to display", TEXT_MUTED), c);
        }
        return panel;
    }

    @Nullable
    private static JLabel submissionIcon(RecentSubmission submission, ItemManager itemManager) {
        boolean effects = submission.submissionImageUrl() != null || submission.videoUrl() != null;
        String type = submission.getSubmissionType();
        if (type.equalsIgnoreCase("drop")) {
            Integer itemId = submission.getDropItemId();
            Integer quantity = submission.getDropQuantity();
            return itemId == null || quantity == null || itemManager == null ? null
                : itemIcon(itemManager.getImage(itemId, quantity, quantity > 1), quantity > 0 ? 1.0f : 0.5f, effects);
        }
        if (type.equalsIgnoreCase("clog")) {
            Integer itemId = submission.getClogItemId();
            return itemId == null || itemManager == null ? null
                : itemIcon(itemManager.getImage(itemId, 1, false), 1.0f, effects);
        }
        // Personal bests, and event completions credited by any other source
        // type (manual, kc, …): the API's image_path is the only icon there is.
        HttpUrl imageUrl = submission.imageUrl();
        if (imageUrl == null) {
            return null;
        }
        boolean isPb = type.equalsIgnoreCase("pb");
        int size = isPb ? 16 : 28;
        JLabel icon = createStyledIconContainer(effects);
        icon.setText(isPb ? "PB" : "");
        icon.setFont(FontManager.getRunescapeSmallFont());
        icon.setForeground(TEXT);
        CompletableFuture.supplyAsync(() -> fetchImage(imageUrl)).thenAccept(image -> SwingUtilities.invokeLater(() -> {
            if (image != null) {
                icon.setText("");
                icon.setIcon(new ImageIcon(image.getScaledInstance(size, size, Image.SCALE_SMOOTH)));
                refreshView(icon);
            }
        }));
        return icon;
    }

    /**
     * A 28px item icon that starts blank and fills in once the sprite loads.
     */
    private static JLabel itemIcon(AsyncBufferedImage sprite, float alpha, boolean effects) {
        final JLabel container = createStyledIconContainer(effects);
        // onLoaded runs on the client thread (and re-posts there when
        // the sprite is already loaded): scale and relayout on the EDT.
        sprite.onLoaded(() -> SwingUtilities.invokeLater(() -> {
            BufferedImage scaled = new BufferedImage(28, 28, BufferedImage.TYPE_INT_ARGB);
            Graphics g = scaled.getGraphics();
            g.drawImage(sprite.getScaledInstance(28, 28, Image.SCALE_SMOOTH), 0, 0, null);
            g.dispose();
            container.setIcon(new ImageIcon(ImageUtil.alphaOffset(scaled, alpha)));
            refreshView(container);
        }));
        return container;
    }

    public static String buildSubmissionTooltip(RecentSubmission submission, boolean forGroup) {
        String type = submission.getSubmissionType();
        String player = escapeHtml(submission.getPlayerName());
        String source = "<i>" + escapeHtml(submission.getSourceName()) + "</i><br>";
        String body;
        if (type.equalsIgnoreCase("pb")) {
            body = "<b>" + escapeHtml(submission.getPbTime()) + "</b> at " + escapeHtml(submission.getSourceName()) + "<br>"
                + player + " - new personal best!<br><br>";
        } else if (type.equalsIgnoreCase("drop")) {
            body = "<b>" + escapeHtml(submission.getDropItemName()) + "</b><br>" + player + "<br>from: " + source;
        } else if (type.equalsIgnoreCase("clog")) {
            // Group tooltips also name where the item came from.
            body = player + " - New Collection Log:<br><b>" + escapeHtml(submission.getClogItemName()) + "</b><br>"
                + (forGroup ? "<i>from: " + escapeHtml(submission.getSourceName()) + "</i><br>" : "");
        } else {
            // An event credit from any other source type: the source name is
            // the task label the server put there; absent parts drop out.
            body = "<b>" + escapeHtml(submission.getDisplayName()) + "</b><br>" + player + "<br>"
                + (submission.getSourceName() != null ? "for: " + source : "")
                + (submission.getValue() != null ? escapeHtml(submission.getValue()) + "<br>" : "");
        }
        return "<html><p style='font-size:10px;'>" + body + "<i>" + escapeHtml(submission.timeSinceReceived()) + "</i></p></html>";
    }



    /**
     * Escapes text that is about to be interpolated into a Swing {@code <html>}
     * string. Swing's HTML renderer resolves {@code <img src>} over the network, so
     * any string that is not a literal in this plugin must come through here
     * before it reaches HTML in a JLabel or tooltip. The HTML 3 set, because
     * that is what Swing renders: it prints the newer named entities literally.
     */
    public static String escapeHtml(String value) {
        return value == null ? "" : org.apache.commons.text.StringEscapeUtils.escapeHtml3(value);
    }

    /**
     * Tooltip text for a string that is not a literal in this plugin. A tooltip
     * is its own component, so turning HTML off on the owner does not reach it;
     * the text is escaped instead. Null or blank gives no tooltip.
     */
    public static String tip(String value) {
        return value == null || value.trim().isEmpty() ? null : "<html>" + escapeHtml(value) + "</html>";
    }

    private static void displayImageInDialog(JDialog imageDialog, BufferedImage image, JFrame parentFrame) {
        // Shrink to 90% of the screen, never enlarge.
        Dimension screen = Toolkit.getDefaultToolkit().getScreenSize();
        double scale = Math.min(1, Math.min(screen.width * 0.9 / image.getWidth(), screen.height * 0.9 / image.getHeight()));
        int width = (int) (image.getWidth() * scale);
        int height = (int) (image.getHeight() * scale);

        JLabel imageLabel = new JLabel(new ImageIcon(scale < 1 ? image.getScaledInstance(width, height, Image.SCALE_SMOOTH) : image));
        imageLabel.setPreferredSize(new Dimension(width, height));
        imageLabel.setBorder(new StrokeBorder(new BasicStroke(2), SURFACE_3));
        imageLabel.setBackground(SURFACE_1);
        imageLabel.setOpaque(true);
        addCloseListener(imageLabel, imageDialog);
        imageLabel.setFocusable(true);
        imageLabel.addKeyListener(new KeyAdapter() {
            @Override
            public void keyPressed(KeyEvent e) {
                if (e.getKeyCode() == KeyEvent.VK_ESCAPE) {
                    imageDialog.dispose();
                }
            }
        });
        imageDialog.add(imageLabel);
        imageDialog.pack();
        imageDialog.setLocationRelativeTo(parentFrame);
        SwingUtilities.invokeLater(imageLabel::requestFocusInWindow);
    }

    // Helper methods to reduce code duplication
    private static void addCloseListener(JLabel label, JDialog dialog) {
        label.addMouseListener(new MouseAdapter() {
            @Override
            public void mouseClicked(MouseEvent e) {
                dialog.dispose();
            }
        });
    }


}
