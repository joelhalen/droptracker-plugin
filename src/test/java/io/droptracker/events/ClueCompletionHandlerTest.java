package io.droptracker.events;

import static org.junit.Assert.*;

import java.util.*;

import org.junit.Before;
import org.junit.Test;

public class ClueCompletionHandlerTest {

    private ClueCompletionHandler.Tracker tracker;

    @Before
    public void setUp() {
        tracker = new ClueCompletionHandler.Tracker();
        /* Primed with one hard clue and nothing else */
        assertTrue(tracker.onInventory(100, counts("hard", 1), counts()).isEmpty());
    }

    private static Map<String, Integer> counts(Object... tierThenCount) {
        Map<String, Integer> m = new HashMap<>();
        for (int i = 0; i < tierThenCount.length; i += 2) {
            m.put((String) tierThenCount[i], (Integer) tierThenCount[i + 1]);
        }
        return m;
    }

    @Test
    public void finalStepSameTickIsACompletion() {
        assertEquals(Collections.singletonList("hard"),
            tracker.onInventory(101, counts(), counts("hard", 1)));
    }

    @Test
    public void finalStepSplitAcrossTicksIsACompletionEitherOrder() {
        assertTrue(tracker.onInventory(101, counts(), counts()).isEmpty());
        assertEquals(Collections.singletonList("hard"),
            tracker.onInventory(102, counts(), counts("hard", 1)));

        ClueCompletionHandler.Tracker other = new ClueCompletionHandler.Tracker();
        other.onInventory(100, counts("elite", 1), counts());
        assertTrue(other.onInventory(101, counts("elite", 1), counts("elite", 1)).isEmpty());
        assertEquals(Collections.singletonList("elite"),
            other.onInventory(102, counts(), counts("elite", 1)));
    }

    @Test
    public void lossAndGainTooFarApartIsNotACompletion() {
        tracker.onInventory(101, counts(), counts());
        assertTrue(tracker.onInventory(110, counts(), counts("hard", 1)).isEmpty());
    }

    @Test
    public void ordinaryStepSwapsClueAndCountsNothing() {
        /* One clue id replaced by the next: the tier count is unchanged */
        assertTrue(tracker.onInventory(101, counts("hard", 1), counts()).isEmpty());
    }

    @Test
    public void banklikeOrFloorMovesNeverCount() {
        tracker.blockUntil(103);
        assertTrue(tracker.onInventory(101, counts(), counts()).isEmpty());
        assertTrue(tracker.onInventory(102, counts(), counts("hard", 1)).isEmpty());
        /* And the blocked loss is not carried past the block either */
        assertTrue(tracker.onInventory(104, counts(), counts("hard", 2)).isEmpty());
    }

    @Test
    public void withdrawingSeveralCasketsIsNotACompletion() {
        assertTrue(tracker.onInventory(101, counts(), counts("hard", 3)).isEmpty());
    }

    @Test
    public void casketGainWithoutAClueIsNotACompletion() {
        assertTrue(tracker.onInventory(101, counts("hard", 1), counts("hard", 1)).isEmpty());
        assertTrue(tracker.onInventory(105, counts("hard", 1), counts("hard", 1)).isEmpty());
    }

    @Test
    public void tiersAreKeptApart() {
        ClueCompletionHandler.Tracker t = new ClueCompletionHandler.Tracker();
        t.onInventory(100, counts("hard", 1, "medium", 1), counts());
        /* A medium clue handed to Watson while an unrelated hard casket arrives */
        assertTrue(t.onInventory(101, counts("hard", 1), counts("hard", 1)).isEmpty());
    }

    @Test
    public void resetForgetsTheInventory() {
        tracker.reset();
        assertTrue(tracker.onInventory(200, counts(), counts("hard", 1)).isEmpty());
    }

    @Test
    public void itemNamesMapToTiers() {
        assertEquals("hard", ClueCompletionHandler.trailTier("Clue scroll (hard)"));
        assertEquals("master", ClueCompletionHandler.trailTier("Challenge scroll (master)"));
        assertEquals("elite", ClueCompletionHandler.trailTier("Puzzle box (elite)"));
        assertNull(ClueCompletionHandler.trailTier("Scroll box (hard)"));
        assertNull(ClueCompletionHandler.trailTier("Reward casket (hard)"));
        assertEquals("beginner", ClueCompletionHandler.casketTier("Reward casket (beginner)"));
        assertNull(ClueCompletionHandler.casketTier("Casket"));
        assertEquals("Treasure Trail (Hard)", ClueCompletionHandler.sourceName("hard"));
    }

    @Test
    public void itemMoveOptions() {
        assertTrue(ClueCompletionHandler.isItemMoveOption("Take"));
        assertTrue(ClueCompletionHandler.isItemMoveOption("Withdraw-1"));
        assertTrue(ClueCompletionHandler.isItemMoveOption("Deposit-All"));
        assertTrue(ClueCompletionHandler.isItemMoveOption("Cast"));
        assertFalse(ClueCompletionHandler.isItemMoveOption("Dig"));
        assertFalse(ClueCompletionHandler.isItemMoveOption("Talk-to"));
        assertFalse(ClueCompletionHandler.isItemMoveOption("Search"));
    }
}
