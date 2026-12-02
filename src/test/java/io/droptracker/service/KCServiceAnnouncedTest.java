package io.droptracker.service;

import static org.junit.Assert.assertEquals;

import org.junit.Before;
import org.junit.Test;

/**
 * The game's own "kill count is" line is the truth. The running count kept
 * between two of them must never stay above it.
 */
public class KCServiceAnnouncedTest {

    private static final String BOSS = "Vardorvis";

    @Before
    public void forget() {
        KCService.forget();
    }

    @Test
    public void aLineBeforeItsLootLeavesRoomForTheLootToAddOne() {
        KCService.noteAnnounced(BOSS, 704, 10_000);
        assertEquals(Integer.valueOf(703), KCService.cached(BOSS));
    }

    @Test
    public void aLineAfterItsLootIsTheCountItself() {
        KCService.noteLoot(BOSS, 9_000);
        KCService.noteAnnounced(BOSS, 704, 10_000);
        assertEquals(Integer.valueOf(704), KCService.cached(BOSS));
    }

    @Test
    public void oldLootBelongsToAnEarlierKill() {
        KCService.noteLoot(BOSS, 1_000);
        KCService.noteAnnounced(BOSS, 704, 60_000);
        assertEquals(Integer.valueOf(703), KCService.cached(BOSS));
    }

    @Test
    public void aCountThatRanTooHighIsBroughtBackDown() {
        // One loot event too many left the running count two above the game's.
        KCService.noteAnnounced(BOSS, 720, 1_000);
        KCService.settle(BOSS, 720);
        assertEquals(Integer.valueOf(720), KCService.cached(BOSS));
        KCService.noteLoot(BOSS, 100_000);
        KCService.noteAnnounced(BOSS, 704, 100_500);
        assertEquals(Integer.valueOf(704), KCService.cached(BOSS));
    }

    @Test
    public void settlingGivesTheAnnouncedCountWhenNoLootCame() {
        KCService.noteAnnounced(BOSS, 704, 10_000);
        KCService.settle(BOSS, 704);
        assertEquals(Integer.valueOf(704), KCService.cached(BOSS));
    }

    @Test
    public void settlingAnOlderLineDoesNotUndoANewerOne() {
        KCService.noteAnnounced(BOSS, 704, 10_000);
        KCService.noteLoot(BOSS, 20_000);
        KCService.noteAnnounced(BOSS, 705, 20_100);
        KCService.settle(BOSS, 704);
        assertEquals(Integer.valueOf(705), KCService.cached(BOSS));
    }
}
