package io.droptracker.service;

import io.droptracker.models.api.GroupConfig;

import java.util.*;

/**
 * Whether a kill lands on a kill count milestone one of the player's groups
 * announces (first kill, every Nth kill), so its post can carry a screenshot
 * (ticket #622). The server decides what is announced
 * (data/submissions/kc_milestones.py); this repeats its test on the same count
 * it will be sent, which is why it is a crossing and not "a multiple of N".
 *
 * <p>Only kills the game counts out loud have a count at all, so an ordinary
 * monster never gets here.
 */
class KcMilestones {

    enum Shot { NONE, CAPTURE, REUSE }

    /** A kill's drop and kill time are sent separately and either may be the one
     *  the server announces, so for this long both carry the picture. */
    static final long SAME_KILL_MS = 10_000;

    /** Counted by the game, but not bosses: never announced. */
    private static final List<String> NOT_BOSSES =
        List.of("clue scroll", "guardians of the rift", "hallowed sepulchre");

    /** Per account and source: the highest count seen, and when it was captured (0 = it was not). */
    private final Map<String, long[]> seen = new HashMap<>();

    synchronized Shot check(long account, String source, int kc, List<GroupConfig> groups, long now) {
        if (source == null || kc <= 0 || groups == null) {
            return Shot.NONE;
        }
        String name = KCService.getCacheKey(net.runelite.http.api.loottracker.LootRecordType.NPC, source)
            .toLowerCase(Locale.ROOT);
        // The kill count line leaves off the article, the loot has it.
        name = name.startsWith("the ") ? name.substring(4) : name;
        if (NOT_BOSSES.stream().anyMatch(name::contains)) {
            return Shot.NONE;
        }
        String key = account + "|" + name;
        long[] last = seen.get(key);
        if (last != null && kc <= last[0]) {
            long age = now - last[1];
            if (kc < last[0] || age > SAME_KILL_MS) {
                return Shot.NONE;
            }
            // While the frame can still be shared, asking for one costs no second capture.
            return age <= ScreenshotPrivacyService.REUSE_WINDOW_MS ? Shot.CAPTURE : Shot.REUSE;
        }
        long previous = last != null ? last[0] : kc - 1;
        boolean due = false;
        for (GroupConfig group : groups) {
            int interval = group.getKcMilestoneInterval();
            due |= kc == 1 ? group.isKcMilestoneFirst()
                : interval > 0 && kc / interval > previous / interval;
        }
        seen.put(key, new long[]{kc, due ? now : 0});
        return due ? Shot.CAPTURE : Shot.NONE;
    }
}
