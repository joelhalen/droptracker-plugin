package io.droptracker.events;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

import javax.inject.Inject;

import com.google.common.cache.*;

import io.droptracker.models.CustomWebhookBody;
import io.droptracker.models.submissions.Drop;
import io.droptracker.service.*;
import io.droptracker.util.*;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.coords.WorldPoint;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.events.*;
import net.runelite.client.game.*;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.http.api.loottracker.LootRecordType;

@Slf4j
public class DropHandler extends BaseEventHandler {

    @Inject
    private KCService kcService;

    @Inject
    private ItemManager itemManager;

    @Inject
    private EventNotificationService eventNotificationService;

    /** One in-flight untradeable-list reload at a time: a busy player killing
     *  through an outage would otherwise queue a fetch per drop. */
    private final AtomicBoolean untradeableReloadInFlight = new AtomicBoolean(false);

    /**
     * Short-lived record of boss loot already submitted, keyed by
     * accountHash|canonicalSource|itemSignature. RuneLite fires more than one
     * loot event for multi-part / server-loot bosses (e.g. a granular
     * NpcLootReceived AND a generic LootReceived for Grotesque Guardians), so
     * the same kill reaches processDropEvent twice with identical items. We
     * submit the first and drop the rest within the window. The window is far
     * shorter than the minimum time to re-kill any of these bosses, and this is
     * scoped to boss sources only (isMultiPathLootSource), so ordinary NPCs that
     * are legitimately multi-killed in one tick are never de-duplicated.
     */
    private static final Cache<String, Boolean> recentBossLoot = CacheBuilder.newBuilder()
            .expireAfterWrite(5, TimeUnit.SECONDS)
            .maximumSize(256L)
            .build();

    /** RuneLite's name for opened PvP loot keys; the server files these as PvP loot. */
    static final String LOOT_CHEST = "Loot Chest";

    /** Loot keys already sent, by container and contents: reopening the chest shows the
     *  same unclaimed keys again. Five keys at most are held, so a few openings' worth. */
    private final Cache<String, Boolean> sentLootKeys = CacheBuilder.newBuilder()
            .maximumSize(25L)
            .build();

    /*
     * NOTE: These handlers are NOT registered on the RuneLite event bus — they are
     * invoked manually by DropTrackerPlugin's own @Subscribe methods, which also
     * dispatch KCService. Do not call KCService from here, or kill counts get
     * incremented twice per event.
     */
	public void onNpcLootReceived(NpcLootReceived event) {
		if (!plugin.isTracking) {
			return;
		}
		NPC npc = event.getNpc();
		Collection<ItemStack> items = event.getItems();
		processDropEvent(npc.getName(), "npc", LootRecordType.NPC, items);
	}

	public void onPlayerLootReceived(PlayerLootReceived playerLootReceived) {
		if (!plugin.isTracking) {
			return;
		}
		Player victim = playerLootReceived.getPlayer();
		processDropEvent(victim.getName(), "pvp", LootRecordType.PLAYER, playerLootReceived.getItems(), pvpContext(victim));
	}

	/**
	 * The Wilderness loot chest opened (interface 742): one item container per held
	 * loot key, 558-562. RuneLite's own "Loot Chest" event only fires with its Loot
	 * Tracker plugin on, and not at all while any key is left in the inventory, so
	 * about half of PKers never sent their key loot. Each key's contents go once.
	 */
	public void onLootChestOpened() {
		if (!plugin.isTracking) {
			return;
		}
		for (List<ItemStack> key : unsentLootKeys()) {
			processDropEvent(LOOT_CHEST, "pvp", LootRecordType.EVENT, key);
		}
	}

	/** The chest's keys not sent yet, each marked sent. */
	List<List<ItemStack>> unsentLootKeys() {
		List<List<ItemStack>> keys = new ArrayList<>();
		for (int id = 558; id <= 562; id++) {
			ItemContainer container = client.getItemContainer(id);
			if (container == null) {
				continue;
			}
			List<ItemStack> items = new ArrayList<>();
			for (Item item : container.getItems()) {
				if (item.getId() > 0 && item.getQuantity() > 0) {
					items.add(new ItemStack(item.getId(), item.getQuantity()));
				}
			}
			String key = id + "|" + ItemStacks.signature(items);
			if (!items.isEmpty() && sentLootKeys.getIfPresent(key) == null) {
				sentLootKeys.put(key, Boolean.TRUE);
				keys.add(items);
			}
		}
		return keys;
	}

	/** Whom and where, sent with every item of a PvP kill so the server can file it (6.1.9). */
	private Map<String, Object> pvpContext(Player victim) {
		Map<String, Object> fields = new HashMap<>();
		fields.put("victim_combat_level", victim.getCombatLevel());
		fields.put("world", client.getWorld());
		Player local = client.getLocalPlayer();
		WorldPoint point = local != null ? local.getWorldLocation() : null;
		if (point != null) {
			fields.put("region_id", point.getRegionID());
			if (client.getVarbitValue(VarbitID.INSIDE_WILDERNESS) > 0) {
				fields.put("wilderness_level", wildernessLevel(point.getY()));
			}
		}
		return fields;
	}

	/** Eight tiles per level: the surface from y=3520, the dungeons below it from y=9920. */
	static int wildernessLevel(int y) {
		return Math.max(1, ((y > 6400 ? y - 9920 : y - 3520) / 8) + 1);
	}

	public void onServerNpcLoot(ServerNpcLoot event) {
		if (!plugin.isTracking) {
			return;
		}
		var comp = event.getComposition();
		log.debug("onServerNpcLoot: processing {} (npcId={})", comp.getName(), comp.getId());
		processDropEvent(comp.getName(), "npc", LootRecordType.NPC, event.getItems());
	}

	public void onLootReceived(LootReceived lootReceived) {
		if (!plugin.isTracking) {
			return;
		}
		/* Opened loot keys are read off the chest itself (onLootChestOpened) */
		if (LOOT_CHEST.equals(lootReceived.getName())) {
			return;
		}
		/* A select few npc loot sources will arrive here, instead of npclootreceived events */
		String npcName = NpcUtilities.getStandardizedSource(lootReceived, plugin);
		if (lootReceived.getType() == LootRecordType.NPC && NpcUtilities.SPECIAL_NPC_NAMES.contains(npcName)) {
			// Remap sub-NPC names to the canonical encounter name. processDropEvent
			// also canonicalises, but doing it here keeps the pre-canonical name
			// out of downstream logic and mirrors the historical behaviour.
			npcName = NpcUtilities.canonicalizeSpecialSource(npcName);

			processDropEvent(npcName, "npc", LootRecordType.NPC, lootReceived.getItems());
			return;
		}
		if (lootReceived.getType() != LootRecordType.EVENT && lootReceived.getType() != LootRecordType.PICKPOCKET) {
			return;
		}
		processDropEvent(npcName, "other", lootReceived.getType(), lootReceived.getItems());
	}

	/**
	 * Entry point for activity loot that never fires a RuneLite loot event
	 * (deep sea trawling catches, Pyramid Plunder sceptres).
	 * The source name must exist in the server's npc_list, or the submission
	 * is rejected server-side.
	 */
	public void onActivityLoot(String sourceName, Collection<ItemStack> items) {
		if (!plugin.isTracking || items.isEmpty()) {
			return;
		}
		processDropEvent(sourceName, "other", LootRecordType.EVENT, items);
	}

    private void processDropEvent(String rawNpcName, String sourceType, LootRecordType lootRecordType, Collection<ItemStack> items) {
		processDropEvent(rawNpcName, sourceType, lootRecordType, items, null);
	}

    private void processDropEvent(String rawNpcName, String sourceType, LootRecordType lootRecordType, Collection<ItemStack> items, Map<String, Object> extraFields) {
		final Collection<ItemStack> finalItems = new ArrayList<>(items);
		if (!plugin.isTracking) {
			return;
		}
		// Collapse every loot path to one canonical boss name (e.g. "Dusk" ->
		// "Grotesque Guardians") so the record, the KC lookup and the dedup key
		// all agree regardless of which RuneLite event delivered the kill.
		final String npcName = NpcUtilities.canonicalizeSpecialSource(rawNpcName);
		// Cross-handler de-duplication: a multi-part / server-loot boss fires
		// more than one loot event per kill, so the same items reach here twice.
		// Submit the first, drop identical repeats within the window. Scoped to
		// boss sources only, so normal per-death AoE multi-kills are unaffected.
		if (NpcUtilities.isMultiPathLootSource(npcName)) {
			String dedupKey = getAccountHash() + "|" + npcName + "|" + ItemStacks.signature(finalItems);
			if (recentBossLoot.getIfPresent(dedupKey) != null) {
				log.debug("Suppressing duplicate loot submission for {} (already submitted this kill)", npcName);
				return;
			}
			recentBossLoot.put(dedupKey, Boolean.TRUE);
		}
		if (NpcUtilities.LONG_TICK_NPC_NAMES.contains(npcName)){
			plugin.ticksSinceNpcDataUpdate -= 30;
		}
        plugin.lastDrop = new Drop(npcName, lootRecordType, finalItems);
		/* These lists are normally loaded off-thread at startup. When that
		   failed, this used to fetch them INLINE — but processDropEvent runs
		   on the game client thread (straight off @Subscribe), and the fetch is
		   a synchronous OkHttp call with a 5s connect / 10s read timeout. So
		   the one situation where the list is missing (the server was
		   unreachable at startup, and probably still is) froze the client for
		   up to 15 seconds on EVERY drop — and since a failed fetch returns
		   null, the guard never cleared and it happened again on the next one.
		   Kick a reload off-thread instead; the consumer loop below already
		   null-guards both lists, so this drop simply goes un-flagged. */
		if ((plugin.valuedItemIds == null || plugin.untradeableItemIds == null)
				&& executor != null && untradeableReloadInFlight.compareAndSet(false, true)) {
			executor.submit(() -> {
				try {
					if (plugin.valuedItemIds == null) {
						plugin.valuedItemIds = api.getValuedUntradeables();
					}
					if (plugin.untradeableItemIds == null) {
						plugin.untradeableItemIds = api.getNotableUntradeables();
					}
				} catch (Exception e) {
					log.debug("Untradeable list reload failed: {}", e.getMessage());
				} finally {
					untradeableReloadInFlight.set(false);
				}
			});
		}
		/* Items required by one of the player's active events (from the last
		/event_state snapshot) are always screenshotted for proof — this
		overrides the "Screenshot untradeables" toggle. API users only:
		webhook-only clients never poll event state, so their coverage is
		whatever the toggle + notable-untradeables list provide. */
		final Set<Integer> eventItemIds = config.useApi()
			? eventNotificationService.getEventScreenshotItemIds()
			: Collections.emptySet();
		final AtomicReference<Boolean> untradeableScreenshot = new AtomicReference<>(false);
		clientThread.invokeLater(() -> {
			// Gather all game state info needed
			List<ItemStack> stackedItems = new ArrayList<>(ItemStacks.stack(finalItems));
			String localPlayerName = getPlayerName();
			if (localPlayerName == null) {
				/* No identity, no submission: the drop cannot be attributed to
				   anyone, and this bails before the screenshot work below. */
				return;
			}
			AtomicLong totalValue = new AtomicLong(0);
			List<CustomWebhookBody.Embed> embeds = new ArrayList<>();
			AtomicLong singleValue = new AtomicLong(0);
			
			for (ItemStack item : stackedItems) {
				int itemId = item.getId();
				/* Check if the itemId exists in the valued list we obtained */
				if (plugin.valuedItemIds != null && plugin.valuedItemIds.contains(itemId)) {
					untradeableScreenshot.set(true);
				} else if (config.screenshotUntradeables() && plugin.untradeableItemIds != null
						&& plugin.untradeableItemIds.contains(itemId)) {
					/* Notable untradeable (0gp) drop — toggle-gated screenshot */
					untradeableScreenshot.set(true);
				} else if (eventItemIds.contains(itemId)) {
					/* Event-required item — forced for proof, regardless of toggles */
					untradeableScreenshot.set(true);
				}
				int qty = item.getQuantity();
				long price = itemManager.getItemPrice(itemId);
				ItemComposition itemComposition = itemManager.getItemComposition(itemId);
				totalValue.addAndGet(qty * price);
				singleValue.addAndGet(price);
				CustomWebhookBody.Embed itemEmbed = createEmbed(localPlayerName + " received some drops:", "drop");
				itemEmbed.setImage(plugin.itemImageUrl(itemId));
				Map<String, Object> fieldData = new HashMap<>();
				fieldData.put("source_type", sourceType);
				fieldData.put("item", itemComposition.getName());
				fieldData.put("id", itemComposition.getId());
				fieldData.put("quantity", qty);
				fieldData.put("value", price);
				fieldData.put("source", npcName);
				
				if (npcName != null) {
					Integer killCount = kcService.getKillCountWithStorage(lootRecordType, npcName);
					fieldData.put("killcount", killCount != null ? killCount : 0);
					kcService.addDisplayCount(fieldData, killCount, lootRecordType, npcName);
				}
				if (extraFields != null) {
					fieldData.putAll(extraFields);
				}
				
				addFields(itemEmbed, fieldData);
				embeds.add(itemEmbed);
			}

			// Now do the heavy work off the client thread
			executor.submit(() -> {
				try {
					CustomWebhookBody customWebhookBody = createWebhookBody(localPlayerName + " received some drops:");
					customWebhookBody.getEmbeds().addAll(embeds);

					if (!customWebhookBody.getEmbeds().isEmpty()) {
						long valueToSend = totalValue.get();
						Boolean valueModified = untradeableScreenshot.get();
						sendData(customWebhookBody, valueToSend, singleValue.get(), valueModified);
					}
				} catch (Exception e) {
					log.error("Error processing drop event", e);
				}
			});
		});
	}

}
