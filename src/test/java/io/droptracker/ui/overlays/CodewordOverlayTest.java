package io.droptracker.ui.overlays;

import io.droptracker.DropTrackerConfig;
import org.junit.Test;

import java.awt.*;
import java.awt.image.BufferedImage;

import static org.junit.Assert.*;

public class CodewordOverlayTest {
    /** The config's defaults, with its bookkeeping setters stubbed out. */
    private static class Defaults implements DropTrackerConfig {
        @Override public void setPinnedEventId(int eventId) { }
        @Override public void setLastVersionNotified(String v) { }
        @Override public void setLastAccountName(String accountName) { }
        @Override public void setCustomApiEndpoint(String endpoint) { }
        @Override public void setLastAccountHash(String accountHash) { }
    }

    private static Dimension render(boolean display, String word, boolean time) {
        DropTrackerConfig config = new Defaults() {
            @Override public boolean codewordDisplay() { return display; }
            @Override public String codeword() { return word; }
            @Override public boolean codewordTimestamp() { return time; }
        };
        Graphics2D g = new BufferedImage(400, 50, BufferedImage.TYPE_INT_ARGB).createGraphics();
        try {
            return new CodewordOverlay(config).render(g);
        } finally {
            g.dispose();
        }
    }

    @Test
    public void hiddenUntilSwitchedOn() {
        assertNull("off by default", render(new Defaults().codewordDisplay(), "Bingo", true));
        assertNull("blank word draws nothing", render(true, "   ", true));
        assertNull(render(true, null, true));
    }

    @Test
    public void timestampWidensTheLine() {
        Dimension word = render(true, "Bingo", false);
        Dimension both = render(true, "Bingo", true);
        assertNotNull(word);
        assertTrue(word.width > 0 && word.height > 0);
        assertTrue(both.width > word.width);
    }
}
