package io.droptracker.events;

import java.util.*;
import java.util.regex.*;

import com.google.common.annotations.VisibleForTesting;
import com.google.inject.Inject;

import lombok.extern.slf4j.Slf4j;
import net.runelite.api.Item;
import net.runelite.api.ItemContainer;
import net.runelite.api.gameval.InventoryID;
import net.runelite.client.game.ItemManager;
import net.runelite.client.game.ItemStack;
import net.runelite.client.util.Text;

/**
 * Tracks treasure trail COMPLETIONS: the moment the final step hands over the
 * reward casket, not the moment the casket is opened. A casket can be banked,
 * so an event that counts openings can be won with caskets stacked before it
 * began; a completion cannot be stacked.
 *
 * No game message marks the final step, so the signal is the inventory: in
 * the same tick (or within {@link Tracker#WINDOW_TICKS}) a trail item of a
 * tier (clue scroll, challenge scroll, puzzle box) leaves and a "Reward
 * casket (tier)" arrives. A step that swaps one clue for the next leaves the
 * per-tier trail count unchanged, so only the last step matches.
 *
 * Moving items by hand can fake that swap (drop the clue and pick a casket up,
 * or bank one and withdraw the other), so nothing counts for a few ticks after
 * any take/drop/bank-style click. Clue scrolls and caskets cannot be traded.
 *
 * Submitted as a drop of the casket from "Treasure Trail (Tier)" (an npc_list
 * row seeded server-side), so event tasks can require it like any item.
 *
 * Invoked manually from DropTrackerPlugin's event subscriptions (handlers in
 * this package are not registered on the RuneLite event bus).
 */
@Slf4j
public class ClueCompletionHandler extends BaseEventHandler {

    public static final String SOURCE_PREFIX = "Treasure Trail";

    private static final Pattern TRAIL_ITEM = Pattern.compile(
        "^(?:Clue scroll|Challenge scroll|Puzzle box) \\((beginner|easy|medium|hard|elite|master)\\)$",
        Pattern.CASE_INSENSITIVE);
    private static final Pattern CASKET_ITEM = Pattern.compile(
        "^Reward casket \\((beginner|easy|medium|hard|elite|master)\\)$",
        Pattern.CASE_INSENSITIVE);

    /** Menu options that move an item in or out of the inventory by hand
     *  ("cast" covers Telekinetic Grab). */
    private static final String[] ITEM_MOVE_OPTIONS = {"take", "drop", "destroy", "withdraw", "deposit", "cast"};

    private final DropHandler dropHandler;
    private final ItemManager itemManager;
    private final Tracker tracker = new Tracker();
    private final Map<Integer, String> nameCache = new HashMap<>();

    @Inject
    public ClueCompletionHandler(DropHandler dropHandler, ItemManager itemManager) {
        this.dropHandler = dropHandler;
        this.itemManager = itemManager;
    }

    @Override
    public boolean isEnabled() {
        return config.trackActivities();
    }

    public void onMenuOptionClicked(String option) {
        if (option != null && isItemMoveOption(Text.removeTags(option))) {
            tracker.blockUntil(client.getTickCount() + Tracker.BLOCK_TICKS);
        }
    }

    public void onItemContainerChanged(int containerId, ItemContainer container) {
        if (containerId != InventoryID.INV || container == null) {
            return;
        }
        Map<String, Integer> trail = new HashMap<>();
        Map<String, Integer> caskets = new HashMap<>();
        Map<String, Integer> casketIds = new HashMap<>();
        for (Item item : container.getItems()) {
            if (item.getId() <= 0) {
                continue;
            }
            String name = nameCache.computeIfAbsent(item.getId(),
                id -> itemManager.getItemComposition(id).getName());
            String tier = tierOf(TRAIL_ITEM, name);
            if (tier != null) {
                trail.merge(tier, item.getQuantity(), Integer::sum);
                continue;
            }
            tier = tierOf(CASKET_ITEM, name);
            if (tier != null) {
                caskets.merge(tier, item.getQuantity(), Integer::sum);
                casketIds.put(tier, item.getId());
            }
        }
        for (String tier : tracker.onInventory(client.getTickCount(), trail, caskets)) {
            if (!isEnabled() || !plugin.isTracking) {
                continue;
            }
            log.debug("Treasure trail completed: {}", tier);
            dropHandler.onActivityLoot(sourceName(tier),
                Collections.singletonList(new ItemStack(casketIds.get(tier), 1)));
        }
    }

    /** Forget the inventory on logout, so the next account starts fresh. */
    public void reset() {
        tracker.reset();
    }

    @VisibleForTesting
    static boolean isItemMoveOption(String option) {
        String lower = option.trim().toLowerCase(Locale.ROOT);
        for (String prefix : ITEM_MOVE_OPTIONS) {
            if (lower.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    @VisibleForTesting
    static String trailTier(String itemName) {
        return tierOf(TRAIL_ITEM, itemName);
    }

    @VisibleForTesting
    static String casketTier(String itemName) {
        return tierOf(CASKET_ITEM, itemName);
    }

    /** "hard" -> "Treasure Trail (Hard)". */
    @VisibleForTesting
    static String sourceName(String tier) {
        return SOURCE_PREFIX + " (" + Character.toUpperCase(tier.charAt(0)) + tier.substring(1) + ")";
    }

    private static String tierOf(Pattern pattern, String name) {
        if (name == null) {
            return null;
        }
        Matcher m = pattern.matcher(name.trim());
        return m.matches() ? m.group(1).toLowerCase(Locale.ROOT) : null;
    }

    /**
     * The pure part: per-tier inventory counts in, completed tiers out. A trail
     * item lost and a casket gained within {@link #WINDOW_TICKS} of each other,
     * in either order, is one completion.
     */
    @VisibleForTesting
    static class Tracker {
        static final int WINDOW_TICKS = 2;
        static final int BLOCK_TICKS = 3;

        private Map<String, Integer> lastTrail;
        private Map<String, Integer> lastCaskets;
        private final Map<String, Integer> lossTick = new HashMap<>();
        private final Map<String, Integer> gainTick = new HashMap<>();
        private int blockedUntil = Integer.MIN_VALUE;

        void blockUntil(int tick) {
            blockedUntil = Math.max(blockedUntil, tick);
        }

        void reset() {
            lastTrail = null;
            lastCaskets = null;
            lossTick.clear();
            gainTick.clear();
            blockedUntil = Integer.MIN_VALUE;
        }

        List<String> onInventory(int tick, Map<String, Integer> trail, Map<String, Integer> caskets) {
            List<String> completed = new ArrayList<>();
            if (lastTrail == null) {
                /* First snapshot after login: nothing to compare against */
                lastTrail = new HashMap<>(trail);
                lastCaskets = new HashMap<>(caskets);
                return completed;
            }
            boolean blocked = tick <= blockedUntil;
            Set<String> tiers = new HashSet<>(trail.keySet());
            tiers.addAll(lastTrail.keySet());
            tiers.addAll(caskets.keySet());
            tiers.addAll(lastCaskets.keySet());
            for (String tier : tiers) {
                int trailDelta = trail.getOrDefault(tier, 0) - lastTrail.getOrDefault(tier, 0);
                int casketDelta = caskets.getOrDefault(tier, 0) - lastCaskets.getOrDefault(tier, 0);
                if (blocked) {
                    lossTick.remove(tier);
                    gainTick.remove(tier);
                    continue;
                }
                boolean lost = trailDelta < 0;
                /* A trail ends with exactly one casket; more at once is a withdrawal */
                boolean gained = casketDelta == 1;
                if (lost && gained) {
                    lossTick.remove(tier);
                    gainTick.remove(tier);
                    completed.add(tier);
                } else if (gained && within(lossTick.remove(tier), tick)) {
                    completed.add(tier);
                } else if (lost && within(gainTick.remove(tier), tick)) {
                    completed.add(tier);
                } else if (lost) {
                    lossTick.put(tier, tick);
                } else if (gained) {
                    gainTick.put(tier, tick);
                }
            }
            lastTrail = new HashMap<>(trail);
            lastCaskets = new HashMap<>(caskets);
            return completed;
        }

        private static boolean within(Integer earlier, int tick) {
            return earlier != null && tick - earlier <= WINDOW_TICKS;
        }
    }
}
