package io.droptracker.service;

import com.google.common.annotations.VisibleForTesting;
import io.droptracker.DropTrackerConfig;
import net.runelite.api.Client;
import net.runelite.api.GameState;
import net.runelite.api.NPC;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.Widget;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.util.Text;
import org.jetbrains.annotations.Nullable;

import javax.inject.Inject;
import javax.inject.Singleton;
import java.util.HashMap;
import java.util.Map;

/**
 * Kill counts from the game's Slayer Kill Log (the "Log" option on a slayer
 * helmet, gem or ring).
 *
 * <p>The game holds these counts on its side and sends them only when the
 * player opens the log, so that is the one moment they can be read. From there
 * kills are counted by watching deaths rather than loot: Infernal Mages and
 * others can drop nothing, and RuneLite reports no loot event for those kills.
 *
 * <p>A count is {@link #exact} until the player logs out. After that kills may
 * have been made on another client, so it is only a starting figure.
 *
 * <p>Reading the log's widgets follows Dink
 * (https://github.com/pajlads/DinkPlugin).
 */
@Singleton
public class SlayerKillLog {

    /** Stored per account as {@code slayerkc_<monster>}. */
    public static final String KEY_PREFIX = "slayerkc_";
    private static final String TITLE = "Slayer Kill Log";

    @Inject
    private Client client;
    @Inject
    private ClientThread clientThread;
    @Inject
    private ConfigManager configManager;

    /** Counts read from the log since login, plus the kills seen since. */
    private final Map<String, Integer> counts = new HashMap<>();
    /** Damage dealt to each living NPC: ours, then everyone else's. */
    private final Map<NPC, int[]> damage = new HashMap<>();

    public void onWidgetLoaded(int groupId) {
        if (groupId == InterfaceID.KILL_LOG) {
            // The rows are built by a script that runs after the load event.
            clientThread.invokeAtTickEnd(this::readLog);
        }
    }

    private void readLog() {
        // The boss log shares this interface; its counts come from chat.
        Widget title = client.getWidget(InterfaceID.KillLog.INTERFACE_TITLE);
        Widget names = client.getWidget(InterfaceID.KillLog.NAME);
        Widget kills = client.getWidget(InterfaceID.KillLog.KILL);
        if (title == null || !TITLE.equalsIgnoreCase(Text.removeTags(title.getText()))
                || names == null || kills == null
                || names.getChildren() == null || kills.getChildren() == null) {
            return;
        }
        int rows = Math.min(names.getChildren().length, kills.getChildren().length);
        for (int i = 0; i < rows; i++) {
            Widget name = names.getChildren()[i];
            Widget kill = kills.getChildren()[i];
            if (name != null && kill != null) {
                setCount(name.getText(), parseCount(kill.getText()));
            }
        }
    }

    @VisibleForTesting
    void setCount(String monster, int count) {
        if (count <= 0) {
            return;
        }
        String key = nameKey(monster);
        counts.put(key, count);
        store(key, count);
    }

    public void onHitsplat(NPC npc, int amount, boolean mine) {
        if (amount > 0) {
            damage.computeIfAbsent(npc, n -> new int[2])[mine ? 0 : 1] += amount;
        }
    }

    public void onNpcDespawned(NPC npc) {
        damage.remove(npc);
    }

    public void onNpcDeath(NPC npc) {
        // Removed here, so one death never counts twice.
        int[] dealt = damage.remove(npc);
        if (dealt == null || dealt[0] == 0 || dealt[0] < dealt[1] || npc.getName() == null) {
            return;
        }
        String key = nameKey(npc.getName());
        Integer known = counts.get(key);
        if (known == null) {
            known = load(key);
            if (known != null) {
                store(key, known + 1);
            }
            return;
        }
        counts.put(key, known + 1);
        store(key, known + 1);
    }

    public void onGameStateChanged(GameState state) {
        if (state == GameState.LOGIN_SCREEN) {
            reset();
        } else if (state == GameState.HOPPING) {
            damage.clear();
        }
    }

    public void reset() {
        counts.clear();
        damage.clear();
    }

    /** The game's own count, when the log was opened since login. */
    @Nullable
    public Integer exact(String monster) {
        return counts.get(nameKey(monster));
    }

    /** The last count read, plus kills seen since; may be out of date. */
    @Nullable
    public Integer lastKnown(String monster) {
        return load(nameKey(monster));
    }

    @VisibleForTesting
    @Nullable
    Integer load(String key) {
        return configManager.getRSProfileConfiguration(DropTrackerConfig.GROUP, KEY_PREFIX + key, int.class);
    }

    @VisibleForTesting
    void store(String key, int count) {
        configManager.setRSProfileConfiguration(DropTrackerConfig.GROUP, KEY_PREFIX + key, count);
    }

    /** "6,262" or, at the game's ceiling, "Lots! (65535+)"; 0 if neither. */
    @VisibleForTesting
    static int parseCount(String text) {
        try {
            return Integer.parseInt(Text.removeTags(text).replaceAll("\\D", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** The log names monsters in the plural ("Infernal mages"), loot does not:
     *  both sides reduce to one key. */
    @VisibleForTesting
    static String nameKey(String name) {
        String key = Text.removeTags(name).replace(' ', ' ').toLowerCase().trim();
        if (key.endsWith("wolves") || key.endsWith("elves")) {
            return key.substring(0, key.length() - 3) + "f";
        }
        if (key.endsWith("cyclopes")) {
            return key.substring(0, key.length() - 2) + "s";
        }
        if (key.endsWith("jellies")) {
            return key.substring(0, key.length() - 3) + "y";
        }
        return key.endsWith("s") && !key.endsWith("ss") && !key.endsWith("cyclops")
                ? key.substring(0, key.length() - 1) : key;
    }
}
