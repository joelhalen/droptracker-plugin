package io.droptracker.ui.pages;

import com.google.gson.Gson;
import io.droptracker.models.api.PanelCard;
import io.droptracker.models.submissions.RecentSubmission;
import org.junit.Test;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The player and group cards on a page far taller than they need. */
public class LookupCardTest {
    private static final String CARD = "{\"title\":\"Alice\",\"list\":[\"- Clan\"],\"stats\":["
        + "{\"label\":\"Total Loot\",\"value\":\"1M GP\"},{\"label\":\"Global Rank\",\"value\":\"#3\"},"
        + "{\"label\":\"Badges\",\"value\":\"2\",\"icons\":[{\"path\":\"a.png\",\"tip\":\"Crown\"},"
        + "{\"path\":\"b.png\",\"tip\":\"Bug <b>Tester\"}]}],\"recent\":[],\"recent_empty\":\"None\"}";

    private static JPanel page() {
        SearchPage page = new SearchPage(null, null, null, null) {
            @Override
            protected void showDefaultState() {
            }

            @Override
            protected void onCardAction(String type, String value) {
            }
        };
        JPanel root = page.create("Players", "Search", () -> { });
        page.showCard(new Gson().fromJson(CARD, PanelCard.class));
        root.setSize(225, 2000);
        for (int i = 0; i < 4; i++) {
            layOut(root);
        }
        return root;
    }

    private static void layOut(Container c) {
        c.doLayout();
        for (Component child : c.getComponents()) {
            if (child instanceof Container) {
                layOut((Container) child);
            }
        }
    }

    private static List<JLabel> labels(Container c) {
        List<JLabel> found = new ArrayList<>();
        for (Component child : c.getComponents()) {
            if (child instanceof JLabel) {
                found.add((JLabel) child);
            } else if (child instanceof Container) {
                found.addAll(labels((Container) child));
            }
        }
        return found;
    }

    private static int top(JPanel root, String text) {
        for (JLabel label : labels(root)) {
            if (label.getText() != null && label.getText().contains(text)) {
                return SwingUtilities.convertPoint(label, 0, 0, root).y;
            }
        }
        throw new AssertionError("no label " + text);
    }

    @Test
    public void spareHeightStaysBelowTheCard() {
        JPanel root = page();
        int gap = top(root, "Total Loot") - top(root, "Clan");
        assertTrue("the stats sit " + gap + "px under the names", gap > 0 && gap < 60);
    }

    @Test
    public void badgesArePicturesNamedOnHover() {
        List<String> tips = new ArrayList<>();
        for (JLabel label : labels(page())) {
            if (label.getToolTipText() != null && label.getText() == null || "".equals(label.getText())) {
                tips.add(label.getToolTipText());
            }
        }
        assertEquals(List.of("<html>Crown</html>", "<html>Bug &lt;b&gt;Tester</html>"), tips);
    }

    @Test
    public void screenshotsAndVideosAreBuiltOnOurOwnAddresses() {
        RecentSubmission s = new Gson().fromJson("{\"screenshot_path\":\"user-upload/3/drop/Kree'arra/a b.png\","
            + "\"video_path\":\"1/2/3\",\"submission_image_path\":\"old.png\"}", RecentSubmission.class);
        assertEquals("https://video.droptracker.io/dt_img/user-upload/3/drop/Kree'arra/a%20b.png", s.submissionImageUrl().toString());
        assertEquals("https://discord.com/channels/1/2/3", s.videoUrl().toString());

        RecentSubmission old = new Gson().fromJson("{\"submission_image_path\":\"old.png\"}", RecentSubmission.class);
        assertEquals("https://www.droptracker.io/img/old.png", old.submissionImageUrl().toString());
        assertNull(old.videoUrl());
        assertNull(new Gson().fromJson("{\"screenshot_path\":\"https://evil.example/a.png\",\"video_path\":\"../x\"}",
            RecentSubmission.class).submissionImageUrl());
    }
}
