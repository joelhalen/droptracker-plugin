package io.droptracker.ui.pages;

import io.droptracker.service.PlayerModelService;
import org.junit.Test;

import javax.swing.*;
import java.awt.*;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

/** The character card says what the profile does now, and offers only what makes sense from there. */
public class CharacterCardTest {

    private static JPanel card(Boolean pinned, boolean automatic) {
        PlayerModelService service = new PlayerModelService(null, null, null, null, null) {
            @Override
            public boolean isEnabled() {
                return automatic;
            }
        };
        JPanel body = new JPanel();
        ExtrasPanel panel = new ExtrasPanel(null, null, null, service);
        panel.showCharacter(body, Boolean.TRUE);
        panel.showCharacter(body, pinned);
        return body;
    }

    private static List<String> buttons(JPanel body) {
        List<String> found = new ArrayList<>();
        for (Component c : body.getComponents()) {
            if (c instanceof JButton) {
                found.add(((JButton) c).getText());
            }
        }
        return found;
    }

    private static String text(JPanel body) {
        return ((JLabel) body.getComponent(0)).getText();
    }

    @Test
    public void aKeptLookCanBeReplacedOrLetGo() {
        JPanel body = card(true, true);
        assertEquals(List.of("Replace with this look", "Go back to automatic"), buttons(body));
        assertTrue(text(body), text(body).contains("keeps the look you chose"));
    }

    @Test
    public void withNothingKeptThereIsNothingToGoBackFrom() {
        JPanel body = card(false, true);
        assertEquals(List.of("Keep this look"), buttons(body));
        assertTrue(text(body), text(body).contains("follows the gear you wear"));
    }

    @Test
    public void aServerThatDidNotAnswerIsNotTakenForAutomatic() {
        JPanel body = card(null, true);
        assertEquals(List.of("Keep this look"), buttons(body));
        assertFalse(text(body), text(body).contains("follows the gear"));
    }

    @Test
    public void withAutomaticModelsOffTheCardNamesTheSetting() {
        for (boolean pinned : new boolean[]{true, false}) {
            String text = text(card(pinned, false));
            assertTrue(text, text.contains("Send character model"));
            assertFalse(text, text.contains("follows the gear you wear."));
        }
    }
}
