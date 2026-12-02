package io.droptracker.service;
/* Author: https://github.com/pajlads/DinkPlugin */

import com.google.common.cache.*;
import com.google.gson.*;

import io.droptracker.DropTrackerPlugin;
import io.droptracker.models.SerializedDrop;
import io.droptracker.models.submissions.Drop;
import io.droptracker.util.*;
import lombok.extern.slf4j.Slf4j;
import org.jetbrains.annotations.*;
import net.runelite.api.*;
import net.runelite.client.config.*;
import net.runelite.client.events.*;
import net.runelite.client.game.ItemStack;
import net.runelite.client.plugins.chatcommands.ChatCommandsPlugin;
import net.runelite.client.plugins.loottracker.*;
import net.runelite.http.api.loottracker.LootRecordType;
import org.apache.commons.lang3.StringUtils;

import javax.inject.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;

@Slf4j
@Singleton
public class KCService {


    private static final String RL_CHAT_CMD_PLUGIN_NAME = ChatCommandsPlugin.class.getSimpleName().toLowerCase();
    private static final String RL_LOOT_PLUGIN_NAME = LootTrackerPlugin.class.getSimpleName().toLowerCase();
    private static final Pattern CLUE_SCROLL_REGEX = Pattern.compile("You have completed (?<scrollCount>\\d+) (?<scrollType>\\w+) Treasure Trails\\.");

    private ConfigManager configManager;


    private Gson gson;

    @Inject
    private ScheduledExecutorService executor;

    private Rarity rarityService;

    @Inject
    private DropTrackerPlugin plugin;

    /* Field-injected (nullable in tests): re-armed on completion messages so
     * the raid chest re-loot dedup never spans two completions. */
    @Inject
    private RaidLootDeduplicator raidLootDeduplicator;

    private List<Integer> whispererIds = Arrays.asList(12204, 12205, 12206, 12207);


    private static final Cache<String, Integer> killCounts = CacheBuilder.newBuilder()
            .expireAfterAccess(10, TimeUnit.MINUTES)
            .maximumSize(64L)
            .build();

    /** The count the game itself last announced for a source, and when its
     *  loot last arrived. The game's "kill count is" line is the truth; the
     *  cache above is only a running estimate between two of them. */
    private static final Map<String, Integer> announced = new ConcurrentHashMap<>();
    private static final Map<String, Long> lastLootAt = new ConcurrentHashMap<>();

    /** Loot this recently before a kill count line belongs to the same kill. */
    private static final long SAME_KILL_MS = 3000;


    @Inject
    public KCService(ConfigManager configManager, Gson gson,
                     ScheduledExecutorService executor,
                     Rarity rarityService, DropTrackerPlugin plugin) {
        this.configManager = configManager;
        this.gson = gson;
        this.rarityService = rarityService;
        this.executor = executor;
        this.plugin = plugin;
    }

    public void reset() {
        plugin.lastDrop = null;
        KCService.killCounts.invalidateAll();
        announced.clear();
        lastLootAt.clear();
    }

    @SuppressWarnings("deprecation")
    public void onNpcKill(NpcLootReceived event) {
        NPC npc = event.getNpc();
        int id = npc.getId();
        if (whispererIds.contains(id)) {
            return;
        }

        String name = npc.getName();
        if (NpcUtilities.GAUNTLET_BOSS.equals(name) || NpcUtilities.CG_BOSS.equals(name)) {
            // already handled by onGameMessage
            return;
        }
        if (name != null) {
            this.incrementKills(LootRecordType.NPC, name, event.getItems());
        }
    }

    public void onPlayerKill(PlayerLootReceived event) {
        String name = event.getPlayer().getName();
        if (name != null) {
            this.incrementKills(LootRecordType.PLAYER, name, event.getItems());
        }
    }

    public void onLoot(LootReceived event) {
        boolean increment;
        switch (event.getType()) {
            case NPC:
                // Special case: upstream fires LootReceived for the whisperer, but not NpcLootReceived
                increment = "The Whisperer".equalsIgnoreCase(event.getName());
                break;
            case PLAYER:
                increment = false; // handled by PlayerLootReceived
                break;
            default:
                increment = true;
                break;
        }

        if (increment) {
            this.incrementKills(event.getType(), NpcUtilities.getStandardizedSource(event, plugin), event.getItems());
        }
    }
    public void onServerNpcLoot(ServerNpcLoot event) {
        /* Currently only called for Yama events */
        this.incrementKills(LootRecordType.NPC, event.getComposition().getName(), event.getItems());
    }

    public void onGameMessage(String message) {
        // update cached clue casket count
        Map.Entry<String, Integer> clue = parseClue(message);
        if (clue != null) {
            String tier = ucFirst(clue.getKey());
            int count = clue.getValue() - 1; // decremented since onLoot will increment
            killCounts.put("Clue Scroll (" + tier + ")", count);
            return;
        }

        NpcUtilities.parseBoss(message, plugin).ifPresent(pair -> {
            String boss = pair.getKey();
            Integer kc = pair.getValue();

            // A raid completion message means the next reward chest opened is
            // NEW loot — re-arm the chest re-loot dedup for that raid.
            if (raidLootDeduplicator != null) {
                raidLootDeduplicator.onRaidCompletion(boss);
            }

            String cacheKey = getCacheKey(LootRecordType.UNKNOWN, boss);
            noteAnnounced(cacheKey, kc, System.currentTimeMillis());

            if (boss.equals(NpcUtilities.GAUNTLET_BOSS) || boss.equals(NpcUtilities.CG_BOSS) || boss.startsWith(NpcUtilities.TOA) || boss.startsWith(NpcUtilities.TOB) || boss.startsWith(NpcUtilities.COX) || boss.startsWith(NpcUtilities.TFA)) {
                // populate lastDrop to workaround loot tracker quirks
                // (RuneLite fires LootReceived with "The Gauntlet" for both regular and corrupted)
                plugin.lastDrop = new Drop(boss, LootRecordType.EVENT, Collections.emptyList());

                if (!isPluginDisabled(RL_LOOT_PLUGIN_NAME)) {   
                    // onLoot will already increment kc, no need to schedule task below.
                    // this early return also simplifies our test code
                    return;
                }
            }

            // However: we don't know if boss message appeared before/after the loot event.
            // If after, we should store kc. If before, we should store kc - 1.
            // Given this uncertainty, we wait so that the loot event has passed, and then we can store latest kc.

            
            /* -- We are using the executor here -- */
            executor.schedule(() -> settle(cacheKey, kc), 15, TimeUnit.SECONDS);
        });
    }

    /**
     * Takes the game's own count for a source as the truth.
     *
     * <p>The cache is set, never merged with what was there. It used to keep
     * the higher of the two, so one loot event too many (or a wrong starting
     * figure) left every later count too high for good: the server saw
     * players one to seventeen kills above the hiscores for weeks.
     *
     * <p>If this kill's loot has already arrived the cache holds the count
     * itself; otherwise one less, since the loot event adds one.
     */
    @VisibleForTesting
    static void noteAnnounced(String cacheKey, int kc, long now) {
        announced.put(cacheKey, kc);
        Long loot = lastLootAt.get(cacheKey);
        boolean lootArrived = loot != null && now - loot <= SAME_KILL_MS;
        killCounts.put(cacheKey, lootArrived ? kc : kc - 1);
    }

    @VisibleForTesting
    static void noteLoot(String cacheKey, long now) {
        lastLootAt.put(cacheKey, now);
    }

    @VisibleForTesting
    static Integer cached(String cacheKey) {
        return killCounts.getIfPresent(cacheKey);
    }

    @VisibleForTesting
    static void forget() {
        killCounts.invalidateAll();
        announced.clear();
        lastLootAt.clear();
    }

    /** Some seconds on, the kill's loot has arrived or never will (a kill
     *  with no loot): either way the count is the announced one, unless a
     *  newer line has come since. */
    @VisibleForTesting
    static void settle(String cacheKey, int kc) {
        if (Integer.valueOf(kc).equals(announced.get(cacheKey))) {
            killCounts.put(cacheKey, kc);
        }
    }

    @Nullable
    public Integer getKillCount(LootRecordType type, String sourceName) {
        if (sourceName == null) return null;
        // This static method is deprecated - use instance method instead
        return killCounts.getIfPresent(getCacheKey(type, sourceName));
    }

    @Nullable
    public Integer getKillCountWithStorage(LootRecordType type, String sourceName) {
        if (sourceName == null) return null;
        Integer stored = getStoredKillCount(type, sourceName);
        if (stored != null) {
            return killCounts.asMap().merge(getCacheKey(type, sourceName), stored, Math::max);
        }
        return killCounts.getIfPresent(getCacheKey(type, sourceName));
    }

    private void incrementKills(@NotNull LootRecordType type, @NotNull String sourceName, @NotNull Collection<ItemStack> items) {
        String cacheKey = getCacheKey(type, sourceName);
        noteLoot(cacheKey, System.currentTimeMillis());
        killCounts.asMap().compute(cacheKey, (key, cachedKc) -> {
            if (cachedKc != null) {
                // increment kill count
                return cachedKc + 1;
            } else {
                // pull kc from loot tracker or chat commands plugin
                Integer kc = getStoredKillCount(type, sourceName);
                // increment if found
                return kc != null ? kc + 1 : null;
            }
        });
    }

    /**
     * @param type       {@link LootReceived#getType()}
     * @param sourceName {@link NPC#getName()} or {@link LootReceived#getName()}
     * @return the kill count stored by base runelite plugins
     */
    @Nullable
    private Integer getStoredKillCount(@NotNull LootRecordType type, @NotNull String sourceName) {
        // get kc from base runelite chat commands plugin (if enabled)
        if (!isPluginDisabled(RL_CHAT_CMD_PLUGIN_NAME)) {
            Integer kc = configManager.getRSProfileConfiguration("killcount", cleanBossName(sourceName), int.class);
            if (kc != null) {
                return kc - 1; // decremented since chat event typically occurs before loot event
            }
        }

        // No count from the game: send none. Until 6.1.32 a figure was made
        // up here from the Loot Tracker's own tally, scaled up for kills
        // that drop nothing. It is a count of loot seen on this computer,
        // not a kill count, and it reached the server as one (a player 28
        // kills above their real count for a whole session).
        return null;
    }

    /**
     * @param boss {@link LootReceived#getName()}
     * @return lowercase boss name that {@link ChatCommandsPlugin} uses during serialization
     */
    @VisibleForTesting
    static String cleanBossName(String boss) {
        if ("The Gauntlet".equalsIgnoreCase(boss)) return "gauntlet";
        if ("The Corrupted Gauntlet".equalsIgnoreCase(boss) || NpcUtilities.CG_BOSS.equalsIgnoreCase(boss)) return "corrupted gauntlet";
        if ("The Leviathan".equalsIgnoreCase(boss)) return "leviathan";
        if ("The Whisperer".equalsIgnoreCase(boss)) return "whisperer";
        if (boss.startsWith("Barrows")) return "barrows chests";
        if (boss.endsWith("Hallowed Sepulchre)")) return "hallowed sepulchre";
        if (boss.endsWith("Tempoross)")) return "tempoross";
        if (boss.endsWith("Wintertodt)")) return "wintertodt";
        return StringUtils.remove(boss.toLowerCase(), ':');
    }

    @VisibleForTesting
    static String getCacheKey(@NotNull LootRecordType type, @NotNull String sourceName) {
        switch (type) {
            case PICKPOCKET:
                return "pickpocket_" + sourceName;
            case PLAYER:
                return "player_" + sourceName;
            default:
                if ("The Gauntlet".equals(sourceName)) return NpcUtilities.GAUNTLET_BOSS;
                if (NpcUtilities.CG_NAME.equals(sourceName) || "The Corrupted Gauntlet".equals(sourceName)) return NpcUtilities.CG_BOSS;
                return sourceName;
        }
    }
    @Nullable
    public static Map.Entry<String, Integer> parseClue(String gameMessage) {
        Matcher clueMatcher = CLUE_SCROLL_REGEX.matcher(gameMessage);
        if (!clueMatcher.find()) return null;
        String tier = clueMatcher.group("scrollType");
        String count = clueMatcher.group("scrollCount");
        return Map.entry(tier, Integer.parseInt(count));
    }

    public String ucFirst(@NotNull String text) {
        if (text.length() < 2) return text.toUpperCase();
        return Character.toUpperCase(text.charAt(0)) + text.substring(1).toLowerCase();
    }

    protected boolean isPluginDisabled(String simpleLowerClassName) {
        return "false".equals(configManager.getConfiguration(RuneLiteConfig.GROUP_NAME, simpleLowerClassName));
    }
}
