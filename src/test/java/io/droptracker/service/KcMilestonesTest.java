package io.droptracker.service;

import com.google.gson.Gson;
import io.droptracker.models.api.GroupConfig;
import org.junit.Test;

import java.util.Collections;
import java.util.List;

import static io.droptracker.service.KcMilestones.Shot.*;
import static org.junit.Assert.assertEquals;

/** Which kills get a screenshot for a group's kill count milestone (ticket #622). */
public class KcMilestonesTest {

    private final KcMilestones milestones = new KcMilestones();
    private long now = 1_000_000;

    private static List<GroupConfig> group(String json) {
        return Collections.singletonList(new Gson().fromJson(json, GroupConfig.class));
    }

    private static final List<GroupConfig> HUNDREDS =
        group("{\"kc_milestone_first\":true,\"kc_milestone_interval\":100}");

    private KcMilestones.Shot kill(String source, int kc, List<GroupConfig> groups) {
        return milestones.check(1, source, kc, groups, now);
    }

    @Test
    public void firstAndEveryNthKill() {
        assertEquals(CAPTURE, kill("Shellbane gryphon", 1, HUNDREDS));
        assertEquals(NONE, kill("Shellbane gryphon", 2, HUNDREDS));
        assertEquals(CAPTURE, kill("Dagannoth Rex", 4000, HUNDREDS));
        assertEquals(NONE, kill("Dagannoth Rex", 4001, HUNDREDS));
    }

    @Test
    public void aSkippedCountStillCrosses() {
        assertEquals(NONE, kill("Zulrah", 99, HUNDREDS));
        assertEquals(CAPTURE, kill("Zulrah", 101, HUNDREDS));
    }

    @Test
    public void aGroupWithoutMilestonesOrAnOldServerAsksForNothing() {
        assertEquals(NONE, kill("Zulrah", 1, group("{}")));
        assertEquals(NONE, kill("Vorkath", 100, group("{}")));
        assertEquals(NONE, kill("Kraken", 1, group("{\"kc_milestone_interval\":1}")));
        assertEquals(NONE, kill("Kraken", 5, null));
    }

    @Test
    public void killsWithoutACountAndNonBossesAreLeftAlone() {
        assertEquals(NONE, kill("Goblin", 0, HUNDREDS));
        assertEquals(NONE, kill("Clue Scroll (Easy)", 1, HUNDREDS));
        assertEquals(NONE, kill("Guardians of the Rift", 100, HUNDREDS));
    }

    @Test
    public void oneCapturePerKillAcrossItsTwoSubmissions() {
        // The count line says "Crystalline Hunllef" or "Whisperer", the loot otherwise.
        assertEquals(CAPTURE, kill("Whisperer", 100, HUNDREDS));
        now += 600;
        assertEquals("still the same frame", CAPTURE, kill("The Whisperer", 100, HUNDREDS));
        now += 3000;
        assertEquals(REUSE, kill("The Whisperer", 100, HUNDREDS));
        now += 60_000;
        assertEquals("a raid chest opened later", NONE, kill("The Whisperer", 100, HUNDREDS));
    }

    @Test
    public void anotherAccountHasItsOwnCounts() {
        assertEquals(NONE, milestones.check(1, "Zulrah", 500 + 1, HUNDREDS, now));
        assertEquals(CAPTURE, milestones.check(2, "Zulrah", 1, HUNDREDS, now));
    }
}
