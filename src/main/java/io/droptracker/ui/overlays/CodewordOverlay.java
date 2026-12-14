package io.droptracker.ui.overlays;

import io.droptracker.DropTrackerConfig;
import net.runelite.client.ui.FontManager;
import net.runelite.client.ui.overlay.*;

import javax.inject.*;
import java.awt.*;
import java.time.ZonedDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;

/**
 * The event codeword plus the UTC time, drawn just above the chatbox so it
 * lands in proof screenshots (suggestion #281). Entirely client-side: the
 * player types the word in the config, so it works with the API off.
 * Movable like any overlay (Alt-drag).
 */
@Singleton
public class CodewordOverlay extends Overlay {
    static final DateTimeFormatter TIME = DateTimeFormatter.ofPattern("dd/MM/yyyy HH:mm 'UTC'");

    private final DropTrackerConfig config;

    @Inject
    public CodewordOverlay(DropTrackerConfig config) {
        this.config = config;
        setPosition(OverlayPosition.BOTTOM_LEFT);
        setPriority(PRIORITY_HIGH);
    }

    @Override
    public Dimension render(Graphics2D g) {
        String word = config.codeword() == null ? "" : config.codeword().trim();
        if (!config.codewordDisplay() || word.isEmpty()) {
            return null;
        }
        String time = config.codewordTimestamp() ? " " + ZonedDateTime.now(ZoneOffset.UTC).format(TIME) : "";
        g.setFont(FontManager.getRunescapeFont());
        FontMetrics fm = g.getFontMetrics();
        int y = fm.getAscent();
        int x = draw(g, word, 0, y, config.codewordColor());
        x = draw(g, time, x, y, config.codewordTimestampColor());
        return new Dimension(x + 1, fm.getHeight() + 1);
    }

    private static int draw(Graphics2D g, String s, int x, int y, Color c) {
        g.setColor(Color.BLACK);
        g.drawString(s, x + 1, y + 1);
        g.setColor(c);
        g.drawString(s, x, y);
        return x + g.getFontMetrics().stringWidth(s);
    }
}
