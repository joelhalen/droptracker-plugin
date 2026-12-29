package io.droptracker.service;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import io.droptracker.testing.RuneLiteStubs;
import java.util.HashMap;
import java.util.Map;
import net.runelite.api.GameState;
import net.runelite.api.NPC;
import org.junit.Test;

/** The game sends the Slayer Kill Log only when it is opened; between reads
 *  the count moves with the kills seen, and is only exact until logout. */
public class SlayerKillLogTest {

    private final Map<String, Integer> saved = new HashMap<>();
    private final SlayerKillLog log = new SlayerKillLog() {
        @Override
        Integer load(String key) {
            return saved.get(key);
        }

        @Override
        void store(String key, int count) {
            saved.put(key, count);
        }
    };

    private void kill(String name, int mine, int others) {
        NPC npc = RuneLiteStubs.npc(1, 443, name, 66);
        log.onHitsplat(npc, mine, true);
        log.onHitsplat(npc, others, false);
        log.onNpcDeath(npc);
        log.onNpcDeath(npc);
    }

    @Test
    public void killsAfterTheReadAreCountedOnceWithNoLootNeeded() {
        log.setCount("Infernal mages", 412);
        kill("Infernal Mage", 60, 0);
        assertEquals(Integer.valueOf(413), log.exact("Infernal Mage"));
    }

    @Test
    public void someoneElsesKillIsNotOurs() {
        log.setCount("Infernal mages", 412);
        kill("Infernal Mage", 10, 50);
        kill("Infernal Mage", 0, 60);
        assertEquals(Integer.valueOf(412), log.exact("Infernal Mage"));
    }

    @Test
    public void afterLogoutTheCountIsOnlyAStartingFigure() {
        log.setCount("Infernal mages", 412);
        log.onGameStateChanged(GameState.HOPPING);
        assertEquals(Integer.valueOf(412), log.exact("Infernal Mage"));
        log.onGameStateChanged(GameState.LOGIN_SCREEN);
        assertNull(log.exact("Infernal Mage"));
        kill("Infernal Mage", 60, 0);
        assertNull(log.exact("Infernal Mage"));
        assertEquals(Integer.valueOf(413), log.lastKnown("Infernal Mage"));
    }

    @Test
    public void aMonsterNeverReadHasNoCount() {
        kill("Goblin", 5, 0);
        assertNull(log.lastKnown("Goblin"));
    }

    @Test
    public void logNamesMatchLootNames() {
        String[][] pairs = {
            {"Aberrant spectres", "Aberrant spectre"}, {"Cave kraken", "Cave kraken"},
            {"Banshees", "Banshee"}, {"Warped Jellies", "Warped Jelly"}, {"Wolves", "Wolf"},
            {"Cyclopes", "Cyclops"}, {"Harpie bug swarms", "Harpie Bug Swarm"},
            {"Infernal mages", "Infernal Mage"},
        };
        for (String[] pair : pairs) {
            assertEquals(SlayerKillLog.nameKey(pair[0]), SlayerKillLog.nameKey(pair[1]));
        }
    }

    @Test
    public void readsTheLogsNumbers() {
        assertEquals(14163, SlayerKillLog.parseCount("14,163"));
        assertEquals(65535, SlayerKillLog.parseCount("Lots! (65535+)"));
        assertEquals(0, SlayerKillLog.parseCount("Lots!"));
        assertEquals(0, SlayerKillLog.parseCount(""));
    }
}
