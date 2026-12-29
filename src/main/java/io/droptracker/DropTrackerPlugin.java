/*
BSD 2-Clause License

		Copyright (c) 2022, Jake Barter
		All rights reserved.

		Copyright (c) 2022, pajlads

		Redistribution and use in source and binary forms, with or without
		modification, are permitted provided that the following conditions are met:

		1. Redistributions of source code must retain the above copyright notice, this
		list of conditions and the following disclaimer.

		2. Redistributions in binary form must reproduce the above copyright notice,
		this list of conditions and the following disclaimer in the documentation
		and/or other materials provided with the distribution.

		THIS SOFTWARE IS PROVIDED BY THE COPYRIGHT HOLDERS AND CONTRIBUTORS "AS IS"
		AND ANY EXPRESS OR IMPLIED WARRANTIES, INCLUDING, BUT NOT LIMITED TO, THE
		IMPLIED WARRANTIES OF MERCHANTABILITY AND FITNESS FOR A PARTICULAR PURPOSE ARE
		DISCLAIMED. IN NO EVENT SHALL THE COPYRIGHT HOLDER OR CONTRIBUTORS BE LIABLE
		FOR ANY DIRECT, INDIRECT, INCIDENTAL, SPECIAL, EXEMPLARY, OR CONSEQUENTIAL
		DAMAGES (INCLUDING, BUT NOT LIMITED TO, PROCUREMENT OF SUBSTITUTE GOODS OR
		SERVICES; LOSS OF USE, DATA, OR PROFITS; OR BUSINESS INTERRUPTION) HOWEVER
		CAUSED AND ON ANY THEORY OF LIABILITY, WHETHER IN CONTRACT, STRICT LIABILITY,
		OR TORT (INCLUDING NEGLIGENCE OR OTHERWISE) ARISING IN ANY WAY OUT OF THE USE
		OF THIS SOFTWARE, EVEN IF ADVISED OF THE POSSIBILITY OF SUCH DAMAGE.
*/
package io.droptracker;

import io.droptracker.api.*;
import com.google.inject.Provides;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.ArrayList;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

import javax.annotation.Nullable;
import javax.inject.Inject;
import javax.swing.SwingUtilities;

import io.droptracker.events.*;
import io.droptracker.models.PrivacyMode;
import io.droptracker.models.submissions.Drop;
import io.droptracker.service.*;
import io.droptracker.ui.DropTrackerPanel;
import io.droptracker.ui.overlays.*;
import io.droptracker.util.*;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.api.gameval.NpcID;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.eventbus.Subscribe;
import net.runelite.client.events.*;
import net.runelite.client.plugins.*;
import net.runelite.client.plugins.loottracker.LootReceived;
import net.runelite.client.ui.*;
import net.runelite.client.ui.overlay.OverlayManager;

import net.runelite.client.util.Filepath;
import net.runelite.client.util.ImageUtil;


@Slf4j
@PluginDescriptor(
		name = "DropTracker",
		description = "Track your drops, compete in events, and send Discord webhooks!",
		tags = {"droptracker", "drop", "webhook", "events"},
		internalName = "droptracker",
		legacyDataDirectory = "droptracker"
)
public class DropTrackerPlugin extends Plugin {
	@Inject
	private DropTrackerConfig config;
	@Inject
	private DropTrackerApi api;

	private DropTrackerPanel panel;

	private NavigationButton navButton;

	@Inject
	private KCService kcService;

	@Inject
	private SlayerKillLog slayerKillLog;

	@Inject
	private RaidLootDeduplicator raidLootDeduplicator;

	/* Event Handlers */
	@Inject
	private DropHandler dropHandler;
	@Inject
	private QuestHandler questHandler;
	@Inject
	public ClogHandler clogHandler;
	@Inject
	public CaHandler caHandler;
	@Inject
	public PbHandler pbHandler;
	@Inject
	public PetHandler petHandler;
	@Inject
	public ExperienceHandler experienceHandler;
	@Inject
	public DeathHandler deathHandler;
	@Inject
	public DiaryHandler diaryHandler;
	@Inject
	public TrawlingHandler trawlingHandler;
	@Inject
	public PyramidPlunderHandler pyramidPlunderHandler;
	@Inject
	public SlayerHandler slayerHandler;
	@Inject
	private ConfigSnapshotHandler configSnapshotHandler;

	@Inject
	public ChatMessageUtil chatMessageUtil;
	@Inject
	private SubmissionManager submissionManager;

	/* Screenshot privacy: hides DMs / chat / the whole chatbox for the captured frame */
	@Inject
	private ScreenshotPrivacyService screenshotPrivacyService;

	@Inject
	private ConfigManager configManager;

	@Inject
	private NearbyPlayerTracker nearbyPlayerTracker;

	/* Clan broadcast relay + Discord chat bridge */
	@Inject
	private ClanRelayService clanRelayService;

	/* Server-controlled reference data: which varps/quest ids to read. Fetched
	 * once per session; every consumer tolerates it being absent. */
	@Inject
	private ManifestService manifestService;

	/* Account state sync: the current-state counterpart to the event
	 * submissions. Off unless the user opts in via syncAccountState. */
	@Inject
	private StateSyncService stateSyncService;
	@Inject
	private StateSyncScheduler stateSyncScheduler;
	/* Tells the server when the player logs out, so their hiscores entry is
	 * read while it is fresh. Name and account hash only, on whichever
	 * transport the player uses. */
	@Inject
	private LogoutSignal logoutSignal;
	@Inject
	private CollectionLogScraper collectionLogScraper;

	/* 3D character export; off unless the user opts in. */
	@Inject
	private PlayerModelService playerModelService;

	/* Replay clips; inert unless the build carries a replay key. */
	@Inject
	private ReplayRecorder replayRecorder;

	/* Event notifications + HUD (EVENT_PLUGIN_NOTIFICATIONS_PLAN P2) */
	@Inject
	private EventNotificationService eventNotificationService;
	/* Clan-chat team badges during an event (suggestion #150) */
	@Inject
	private EventTeamIndicatorService eventTeamIndicatorService;
	@Inject
	private EventToastOverlay eventToastOverlay;

	@Inject
	private EventHudOverlay eventHudOverlay;
	@Inject
	private CodewordOverlay codewordOverlay;
	@Inject
	private OverlayManager overlayManager;

	private AtomicBoolean justLoggedIn = new AtomicBoolean(false);

	@Inject
	private ScheduledExecutorService executor;

	@Inject
	private DebugLogger debugLogger;

	@Nullable
	public Drop lastDrop = null;

	private boolean statsLoaded = false; 

	public boolean isTracking = true;
	public int ticksSinceNpcDataUpdate = 0;
	private boolean loginWarningsShown = false;

	private static final BufferedImage PANEL_ICON = ImageUtil.loadImageResource(DropTrackerPlugin.class, "icon.png");


	@Inject
	public WidgetEventHandler widgetEventHandler;

	@Inject
	private ClientToolbar clientToolbar;

	@Inject
	private UrlManager urlManager;

	@Inject
	private Client client;
	@Inject
	private ClientThread clientThread;

	public String pluginVersion = "6.1.53";
	// Add a new flag to track when we need to update on next available tick
	private boolean needsPanelUpdateOnLogin = false;

	private final AtomicReference<GameState> gameState = new AtomicReference<>();

	public ArrayList<Integer> valuedItemIds;
	/** Curated notable untradeables (champion scrolls, boss heads, raid kits, ...);
	 * screenshotted when the "Screenshot untradeables" config is on. */
	public ArrayList<Integer> untradeableItemIds;

	@Override
	protected void startUp() {
		Filepath folder = null;
		try {
			folder = getPluginDirectory();
		} catch (Exception e) {
			log.debug("No data folder, so nothing is saved on this computer: {}", e.toString());
		}
		submissionManager.setDataFolder(folder);
		// Reopen after a plugin disable/enable: shutDown closed it (see DebugLogger.open).
		debugLogger.open(folder);
		migrateLegacyPrivacyConfig();
		api.setOnGroupConfigsLoadedCallback(() -> submissionManager.onGroupConfigsLoaded());
		// Before the panel, which shows a button for it when available.
		replayRecorder.startUp();
		if(config.showSidePanel()) {
			createSidePanel();
		}
		// Preload webhook URLs asynchronously
		executor.submit(() -> urlManager.loadEndpoints());
		// Load untradeable item IDs on startup for screenshotting purposes
		executor.submit(() -> loadUntradeables());

		// Server-controlled reference data. Fetched in the background; nothing
		// blocks on it, and consumers fall back to built-in defaults until it
		// lands (or if it never does).
		manifestService.startUp();

		// Scheduling only; nothing is sent until the manifest has loaded and the
		// player is logged in, and nothing at all if the user has not opted in.
		stateSyncScheduler.startUp();
		logoutSignal.startUp();
		collectionLogScraper.startUp();

		// In-game event notifications + HUD: the overlays render nothing on
		// their own; the service's poll loop idles until the server reports a
		// live event (active_event in the group configs).
		overlayManager.add(eventToastOverlay);
		overlayManager.add(eventHudOverlay);
		overlayManager.add(codewordOverlay);
		eventNotificationService.start();
		// Rides the state poll's "fresh state landed" signal; fetches a roster
		// only when the event's roster_version changes.
		eventTeamIndicatorService.startUp();

		// Seed the clan-channel binding for the Discord chat bridge: enabling
		// the plugin while already logged in and sitting in a clan fires no
		// ClanChannelChanged, so without this the inbound direction (and the
		// ?clan= presence heartbeat) stays dead until the next relog.
		clientThread.invokeLater(() -> {
			clanRelayService.updateClanChannel(client.getClanChannel());
			clanRelayService.updateGuestClanChannel(client.getGuestClanChannel());
		});
		// Same for a slayer task already in progress: no varp changes to
		// announce it, so the handler reads it directly.
		slayerHandler.startUp();

		DebugLogger.log("[DropTrackerPlugin][startup] v" + pluginVersion + ", api=" + config.useApi()
			+ ", panel=" + config.showSidePanel() + ", endpoint=" + config.customApiEndpoint());
	}

	/**
	 * "Hide PMs" (hideWhispers) grew into the Privacy Mode dropdown. A player who
	 * had it enabled keeps DM hiding as their stored mode; the retired key stays
	 * in place (hidden config item) so a plugin downgrade still honors it.
	 */
	private void migrateLegacyPrivacyConfig() {
		if (configManager.getConfiguration(DropTrackerConfig.GROUP, "privacyMode") != null) {
			return;
		}
		if (config.hideDMs()) {
			configManager.setConfiguration(DropTrackerConfig.GROUP, "privacyMode", PrivacyMode.HIDE_DMS);
		}
	}

	private void loadUntradeables() {
		this.valuedItemIds = api.getValuedUntradeables();
		this.untradeableItemIds = api.getNotableUntradeables();
		// Published server-loot npc ids. Must be loaded before the first kill of
		// the session, not lazily on first drop like the item lists: this list
		// gates whether a drop is submitted at all, so a late load would lose
		// the very drops it exists to capture.
		NpcUtilities.setRemoteServerLootNpcIds(api.getServerLootNpcIds());
	}


	private void createSidePanel() {

		panel = injector.getInstance(DropTrackerPanel.class);
		panel.init();

		// Trigger initial UI refreshes so the panel is populated immediately
		SwingUtilities.invokeLater(() -> {
			if (panel != null) {
				panel.updateSentSubmissions();
				panel.updateHomePlayerButton();
				panel.updatePlayerPanel();
			}
		});

		submissionManager.setUpdateCallback(() -> {
			SwingUtilities.invokeLater(() -> {
				if (panel != null) {
					panel.updateSentSubmissions();
				}
			});
		});
		submissionManager.setUpdatesEnabled(true);

		navButton = NavigationButton.builder()
				.tooltip("DropTracker")
				.icon(PANEL_ICON)
				.priority(1)
				.panel(panel)
				.build();

		clientToolbar.addNavigation(navButton);
	}


	public void updatePanelOnLogin(String chatMessage) {
		if (chatMessage.contains("Welcome to Old School RuneScape.")) {
			// Instead of updating immediately, set a flag to update when player is available
			needsPanelUpdateOnLogin = true;
		}
	}


	/** Outbound payload only — embedded in webhook bodies for Discord to render. */
	public String itemImageUrl(int itemId) {
		return DropTrackerUrls.itemCache("icon/" + itemId + ".png").toString();
	}

	@Override
	protected void shutDown() {
		gameState.lazySet(null);

		// Put back any privacy widget mutation still in flight (chatbox hidden
		// mid-capture) before the rest of the teardown.
		screenshotPrivacyService.shutDown();
		replayRecorder.shutDown();

		collectionLogScraper.shutDown();
		logoutSignal.shutDown();
		stateSyncScheduler.shutDown();
		stateSyncService.reset();
		playerModelService.reset();
		manifestService.shutDown();
		eventNotificationService.stop();
		eventTeamIndicatorService.shutDown();
		overlayManager.remove(eventToastOverlay);
		overlayManager.remove(eventHudOverlay);
		overlayManager.remove(codewordOverlay);

		if (navButton != null) {
			clientToolbar.removeNavigation(navButton);
			navButton = null;
		}
		if (panel != null) {
			panel.deinit();
			panel = null;
		}
		// Disable updates while panel is not present
		submissionManager.setUpdatesEnabled(false);
		if (debugLogger != null) {
			debugLogger.close();
		}
		this.resetAll();	
	}

	@Provides
	DropTrackerConfig provideConfig(ConfigManager configManager) {
		return configManager.getConfig(DropTrackerConfig.class);
	}

	protected void resetAll() {
		kcService.reset();
		petHandler.reset();
		slayerHandler.reset();
		configSnapshotHandler.reset();
		loginWarningsShown = false;
	}

	@Subscribe
	public void onConfigChanged(ConfigChanged configChanged) {
		configSnapshotHandler.onConfigChanged(configChanged.getGroup(), configChanged.getKey());
		if (configChanged.getGroup().equalsIgnoreCase(DropTrackerConfig.GROUP)) {
			replayRecorder.refresh();
			if (configChanged.getKey().equals("videoCapture") && config.videoCapture()) {
				String info = replayRecorder.turnedOn();
				// Waits for the login when it was turned on at the login screen.
				clientThread.invokeLater(() -> {
					if (client.getGameState() != GameState.LOGGED_IN) {
						return !config.videoCapture();
					}
					chatMessageUtil.sendChatMessage(info);
					return true;
				});
			}
			if (configChanged.getKey().equals("useApi")) {
				// Recreate the side panel which will reset the callback
				if (panel != null) {
					clientToolbar.removeNavigation(navButton);
					panel.deinit();
					panel = null;
					navButton = null;
					// Disable updates when removing the panel
					submissionManager.setUpdatesEnabled(false);
				}
				if (config.showSidePanel()) {
					createSidePanel();
				}
				if (client.getAccountHash() != -1 && client.getLocalPlayer() != null) {
					// Run off the calling thread; config changes can fire on the EDT and
					// the player search performs blocking network I/O.
					final String localName = client.getLocalPlayer().getName();
					executor.submit(() -> {
						try {
							api.searchCard("/player_search", localName);
						} catch (Exception e) {
							log.debug("Couldn't look the current player up in the DropTracker database");
						}
					});
				}
			} else if (configChanged.getKey().equals("showSidePanel")) {
				if (!config.showSidePanel()) {
					if (panel != null) {
						clientToolbar.removeNavigation(navButton);
						panel.deinit();
						panel = null;
						navButton = null;
						// Disable updates when panel is removed
						submissionManager.setUpdatesEnabled(false);
					}
				} else {
					if (panel == null) {
						createSidePanel();
					}
				}
			}
		}
	}

	@Subscribe
	public void onProfileChanged(net.runelite.client.events.ProfileChanged event) {
		replayRecorder.refresh();
	}

	@Subscribe
	public void onCommandExecuted(CommandExecuted command) {
		chatMessageUtil.onCommandExecuted(command);
		if ("dttest".equals(command.getCommand())) {
			// ::dttest — the server posts a sample drop to the player's clans so
			// a leader can check their channel setup without a real drop (#221).
			String name = getLocalPlayerName();
			long hash = client.getAccountHash();
			executor.submit(() -> chatMessageUtil.sendChatMessage(api.requestTestNotification(name, hash)));
		}
		// ::dtpopup sample pop-ups live in src/test (EventPopupPreview) so they
		// don't ship; to use them, move the class back and route the command here.
	}

	@Subscribe
	public void onScriptPreFired(ScriptPreFired event) {
		if(clogHandler.isEnabled()) {
			clogHandler.onScript(event.getScriptId());
		}
	}

	@Subscribe
	public void onWidgetLoaded(WidgetLoaded widget) {
		if (widget.getGroupId() == 742) {
			dropHandler.onLootChestOpened();
		}
		widgetEventHandler.onWidgetLoaded(widget);
		slayerKillLog.onWidgetLoaded(widget.getGroupId());
		// Also check for quest completion widgets
		questHandler.onWidgetLoaded(widget);
	}

	/** Add support for Yama's special drop mechanics */
	@Subscribe(priority = 1)
    public void onServerNpcLoot(ServerNpcLoot event) {
		NPCComposition eventComp = event.getComposition();
        if (!NpcUtilities.isServerLootNpc(eventComp.getId())) {
            return;
        }
        if (eventComp.getName().equalsIgnoreCase("Yama")) {
			kcService.onServerNpcLoot(event);
		}

        dropHandler.onServerNpcLoot(event);
    }

	@Subscribe(priority=1)
	public void onNpcLootReceived(NpcLootReceived npcLootReceived) {
		int npcId = npcLootReceived.getNpc().getId();
		// Where loot enters the plugin: lets a debug log tell "RuneLite never
		// reported the kill" apart from "we dropped it" (Abyssal Sire, 2026-11-23).
		DebugLogger.log("[Loot][npc] " + npcLootReceived.getNpc().getName() + " id=" + npcId
				+ " items=" + npcLootReceived.getItems().size()
				+ " serverLoot=" + NpcUtilities.isServerLootNpc(npcId)
				+ " tracking=" + isTracking);
		if (npcId == NpcID.YAMA) {
			/* Yama's drop AND kill count are handled entirely by onServerNpcLoot. */
            return;
        }
		// Server-loot NPCs (Maggot King, Hespori, Sailing, ...) are submitted
		// authoritatively by onServerNpcLoot; the client-side NpcLootReceived for
		// them is a redundant duplicate, so skip its drop submission here. Kill
		// count bookkeeping stays on this path unchanged.
		if (!NpcUtilities.isServerLootNpc(npcId)) {
			dropHandler.onNpcLootReceived(npcLootReceived);
		}
		kcService.onNpcKill(npcLootReceived);
	}

	@Subscribe(priority=1)
	public void onPlayerLootReceived(PlayerLootReceived playerLootReceived) {
		dropHandler.onPlayerLootReceived(playerLootReceived);
		kcService.onPlayerKill(playerLootReceived);
	}

	@Subscribe(priority=1)
	public void onLootReceived(LootReceived lootReceived) {
		// A raid reward chest fires LootReceived once when opened in the loot
		// room and again if the unclaimed loot is taken from the collection
		// chest at the bank. Suppress the repeat BEFORE the fan-out: it must
		// reach neither DropHandler (duplicate drop submission) nor KCService
		// (phantom kill count increment).
		if (raidLootDeduplicator.isDuplicateRaidLoot(lootReceived)) {
			return;
		}
		dropHandler.onLootReceived(lootReceived);
		kcService.onLoot(lootReceived);
	}

	@Subscribe(priority = 1)
	public void onChatMessage(ChatMessage message) {
		if (!isTracking) {
			return;
		}
		String chatMessage = submissionManager.sanitize(message.getMessage());
		switch (message.getType()) {
			case WELCOME:
				if (!statsLoaded) {
					updatePanelOnLogin(chatMessage);
				}
				/* Welcome should only be called a single time on each login, 
					so we can call this regardless of whether statsLoaded is true,
					to load/refresh configurations respective to the current player logged in
				*/
				if (config.useApi()) {
					try {
						api.loadGroupConfigs(getLocalPlayerName());
						// Refresh the API panel to show updated group configs
						// Since loading is async, we need to delay the refresh
						if (panel != null) {
							// Initial refresh to show loading state
							SwingUtilities.invokeLater(() -> {
								panel.updateSentSubmissions();
							});

							// Schedule a panel submission update on the executor instead of directly waiting on the thread

							executor.schedule(() -> { panel.updateSentSubmissions(); }, 2, TimeUnit.SECONDS); // Wait 2 seconds for async load

						}
					} catch (IOException e) {
						log.debug("Couldn't refresh api Panel");
					}
				}
				break;
			case GAMEMESSAGE:
				if(pbHandler.isEnabled()){
					pbHandler.onGameMessage(chatMessage);
				}
				if(caHandler.isEnabled()){
					caHandler.onGameMessage(chatMessage);
				}
				if(clogHandler.isEnabled()) {
					clogHandler.onChatMessage(chatMessage);
				}
				if(petHandler.isEnabled()) {
					petHandler.onGameMessage(chatMessage);
				}
				if(diaryHandler.isEnabled()) {
					diaryHandler.onGameMessage(chatMessage);
				}
				if(trawlingHandler.isEnabled()) {
					trawlingHandler.onGameMessage(chatMessage);
				}
				if(pyramidPlunderHandler.isEnabled()) {
					pyramidPlunderHandler.onGameMessage(chatMessage);
				}
				if(slayerHandler.isEnabled()) {
					slayerHandler.onGameMessage(chatMessage);
				}
				break;
			case SPAM:
				// With the game's chat filter on, boss kill counts and kill
				// times arrive as SPAM, and a player who filters would never
				// send a PB (bug #282). KCService already reads every type.
				if(pbHandler.isEnabled()){
					pbHandler.onGameMessage(chatMessage);
				}
				// Trawling catch messages arrive as SPAM when game filtering is on
				if(trawlingHandler.isEnabled()) {
					trawlingHandler.onGameMessage(chatMessage);
				}
				// Slayer completion lines are GAMEMESSAGE; a filtered copy must
				// not be the one that goes missing.
				if(slayerHandler.isEnabled()) {
					slayerHandler.onGameMessage(chatMessage);
				}
				break;
			case FRIENDSCHATNOTIFICATION:
				pbHandler.onFriendsChatNotification(chatMessage);
				break;
			case CLAN_MESSAGE:
			case CLAN_GIM_MESSAGE:
				if (chatMessageUtil.isInjectedClanLine(message.getMessage())) {
					break; // our own announcement line, not the game's
				}
                petHandler.onClanChatNotification(chatMessage);
                // Clan-broadcast relay (group feature): CLAN_MESSAGE only —
                // GIM broadcasts are a different channel and stay local.
                if (message.getType() == ChatMessageType.CLAN_MESSAGE) {
                    clanRelayService.onClanBroadcast(chatMessage, message.getMessage());
                }
                break;
			case CLAN_CHAT:
				// Player lines feed only the Discord chat bridge (opt-in);
				// nothing else in the plugin reads clanmates' chatter.
				clanRelayService.onClanChat(message.getName(), chatMessage);
				break;
			default:
				break;
		}
		kcService.onGameMessage(chatMessage);
	}

	@Subscribe
	public void onClanChannelChanged(ClanChannelChanged event) {
		// Keep the relay's clan binding current even while chat is quiet —
		// presence heartbeats and relayed lines both attach this name. The
		// guest channel feeds only the guest broadcast echo.
		if (event.isGuest()) {
			clanRelayService.updateGuestClanChannel(client.getGuestClanChannel());
		} else {
			clanRelayService.updateClanChannel(client.getClanChannel());
		}
	}

	@Subscribe
	public void onBeforeRender(BeforeRender event) {
		// Drives the fixed-mode chatbox hide/expand/restore cycle; a no-op
		// whenever no "hide entire chatbox" capture is in flight.
		screenshotPrivacyService.onBeforeRender();
	}

	@Subscribe
	public void onGameTick(GameTick event) {
		// Keep the raid roster warm even while tracking is paused so that
		// re-enabling mid-raid still produces complete participant lists.
		nearbyPlayerTracker.onGameTick();
		// Character model export: cheap no-op unless the outfit changed and the
		// player has been standing still.
		playerModelService.onTick();
		// Screenshots deferred a tick so late-announcing bosses are captured
		// with their drop message on screen; drained before the tracking check
		// so a mid-flight toggle can't strand one (see SubmissionManager).
		submissionManager.onGameTick();
		// Slayer task state stays current while tracking is paused; the handler
		// only submits when tracking is on.
		slayerHandler.onTick();
		// Watchdog for a capture whose frame never arrives: ticks keep coming
		// when rendering has stopped, and a stalled cycle holds every later
		// capture behind it.
		screenshotPrivacyService.onGameTick();

		if (!isTracking) {
			return;
		}

		// Check if we need to update panel on login and player is now available
		if (needsPanelUpdateOnLogin && client.getLocalPlayer() != null && client.getLocalPlayer().getName() != null) {
			needsPanelUpdateOnLogin = false; // Clear the flag

			// Use SwingUtilities to ensure UI updates happen on EDT
			String playerName = client.getLocalPlayer().getName();
			if (config.lastAccountName() != null && !config.lastAccountName().equals(playerName)) {
				/* In the case that the player has changed from the last time we stored their name/hash, we need to call the reset method on KCService... */
				kcService.reset();
			}
			config.setLastAccountName(playerName);
			config.setLastAccountHash(String.valueOf(client.getAccountHash()));
			// Load persisted submissions for this account
			submissionManager.loadSubmissions(String.valueOf(client.getAccountHash()));

			// Show login warnings once, now that varbits are guaranteed to be loaded
			if (!loginWarningsShown) {
				loginWarningsShown = true;
				if (config.clogEmbeds() && client.getVarbitValue(VarbitID.OPTION_COLLECTION_NEW_ITEM) == 0) {
					chatMessageUtil.warnClogSetting();
				}
				if (!config.useApi() && config.customApiEndpoint().equalsIgnoreCase("")) {
					chatMessageUtil.warnApiSetting();
				}
				// The update check talks to our API, so it only runs once the user
				// has enabled the integration (or pointed us at their own endpoint).
				if (config.useApi() || !config.customApiEndpoint().equalsIgnoreCase("")) {
					executor.submit(this::checkForPluginUpdates);
				}
			}

			SwingUtilities.invokeLater(() -> {
				try {
					if (panel != null) {
						panel.updatePlayerPanel();

						// Also update the home player button since config might now have player name
						panel.updateHomePlayerButton();
						statsLoaded = true;
					}
				} catch (Exception e) {
					log.debug("Couldn't Load Side Panel UI");
					statsLoaded = true;
				}
			});
		}

		/* Call individual event handlers */
		pbHandler.onTick();
		widgetEventHandler.onGameTick(event);
		petHandler.onTick();

		if (config.trackExperience()) {
			experienceHandler.onTick();
		}
	}

	@Subscribe
	public void onVarbitChanged(VarbitChanged varbitChanged) {
		slayerHandler.onVarbitChanged(varbitChanged);
	}

	@Subscribe
	public void onActorDeath(ActorDeath actorDeath) {
		deathHandler.onActorDeath(actorDeath);
		if (actorDeath.getActor() instanceof NPC) {
			slayerKillLog.onNpcDeath((NPC) actorDeath.getActor());
		}
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied event) {
		Hitsplat hit = event.getHitsplat();
		if (event.getActor() instanceof NPC && (hit.isMine() || hit.isOthers())) {
			slayerKillLog.onHitsplat((NPC) event.getActor(), hit.getAmount(), hit.isMine());
		}
	}

	@Subscribe
	public void onNpcDespawned(NpcDespawned event) {
		slayerKillLog.onNpcDespawned(event.getNpc());
	}

	@Subscribe
	public void onInteractingChanged(InteractingChanged interactingChanged) {
		// Feeds the death handler's killer attribution: the interaction is
		// usually already cleared by the time ActorDeath fires, so the target
		// has to be tracked as it changes.
		deathHandler.onInteractingChanged(interactingChanged);
	}

	@Subscribe
	public void onStatChanged(StatChanged statChanged) {
		if (!isTracking || !config.trackExperience()) {
			return;
		}
		experienceHandler.onStatChanged(statChanged);
	}

	@Subscribe
	public void onGameStateChanged(GameStateChanged gameStateChanged) {
		GameState newState = gameStateChanged.getGameState();

		// Ahead of the LOADING short-circuit and the same-state guard: the
		// team-badge sprite block has to be claimed at LOGIN_SCREEN and
		// released at STARTING, because the client rebuilds its mod-icon
		// array on a restart.
		eventTeamIndicatorService.onGameStateChanged(newState);
		// Also ahead of it: entering or leaving a house is a LOADING transition.
		widgetEventHandler.onGameStateChanged(newState);

		if (newState == GameState.LOADING) {
			return;
		}

		GameState previousState = gameState.getAndSet(newState);
		if (previousState == newState) {
			return;
		}

		// A login or hop re-sends the slayer varps, so a count reading zero
		// then is not a finished task.
		slayerHandler.onGameStateChanged(newState);
		slayerKillLog.onGameStateChanged(newState);
		configSnapshotHandler.onGameStateChanged(newState);

		// Clear per-session handler state so a partially-coalesced PB, pet or
		// collection-log popup from before a logout/hop can't fire stale
		// notifications after the player comes back.
		if (newState == GameState.LOGIN_SCREEN || newState == GameState.HOPPING) {
			pbHandler.reset();
			petHandler.reset();
			clogHandler.reset();
		}

		justLoggedIn.set(newState == GameState.LOGGED_IN);

		if (previousState == GameState.HOPPING) {
			return;
		}

		if (justLoggedIn.get()) {
			return;
		}

		if (!isTracking || !config.trackExperience()) {
			return;
		}
		experienceHandler.onGameStateChanged(gameStateChanged);
	}

	public String getLocalPlayerName() {
		if (client.getLocalPlayer() != null) {
			return client.getLocalPlayer().getName();
		} else {
			return "";
		}
	}

	/**
	 * Best-effort update check against GET /plugin_version (runs on the executor).
	 * Below the server's minimum version: warn every login. Behind the latest
	 * version: prompt once per new version (tracked via lastVersionNotified).
	 */
	private void checkForPluginUpdates() {
		DropTrackerApi.VersionInfo info = api.fetchVersionInfo();
		if (info == null) {
			return;
		}

		if (info.minimumVersion != null && VersionUtil.isOlderThan(pluginVersion, info.minimumVersion)) {
			chatMessageUtil.sendChatMessage("Your DropTracker plugin (v" + pluginVersion
				+ ") is older than the minimum supported version (v" + info.minimumVersion
				+ ") — submissions may be rejected. Please update via the Plugin Hub.");
			if (info.message != null && !info.message.isEmpty()) {
				chatMessageUtil.sendChatMessage(info.message);
			}
			return;
		}

		if (info.latestVersion != null && VersionUtil.isOlderThan(pluginVersion, info.latestVersion)
				&& !info.latestVersion.equals(config.lastVersionNotified())) {
			config.setLastVersionNotified(info.latestVersion);
			chatMessageUtil.sendChatMessage("A new DropTracker version is available (v" + info.latestVersion
				+ ", you have v" + pluginVersion + "). Update via the Plugin Hub for the latest features and fixes.");
			if (info.message != null && !info.message.isEmpty()) {
				chatMessageUtil.sendChatMessage(info.message);
			}
		}
	}

}
