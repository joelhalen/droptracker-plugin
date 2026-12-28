package io.droptracker.service;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import io.droptracker.api.DropTrackerUrls;
import io.droptracker.models.CustomWebhookBody;
import io.droptracker.models.submissions.SubmissionType;
import io.droptracker.util.ChatMessageUtil;
import java.io.*;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.Deque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.regex.*;
import java.util.zip.GZIPOutputStream;
import javax.annotation.Nullable;
import javax.inject.*;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.coords.*;
import net.runelite.api.events.*;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.eventbus.*;
import net.runelite.client.game.ItemManager;
import net.runelite.client.input.KeyManager;
import net.runelite.client.util.*;
import okhttp3.*;
import org.apache.commons.lang3.math.NumberUtils;

/**
 * Test build only: while "Capture video clips" is on, keeps the last seconds of
 * what the client drew around the player, and sends them when something the
 * player chose happens or they use the buttons on the Recorder tab.
 *
 * <p>Inert unless the jar carries a replay key ({@link #KEY_FILE}, never in
 * git): without one nothing is registered, recorded or shown.
 *
 * <p>Rows are plain numbers and the server does all interpretation. Other
 * players' names and words are kept apart ("own"), for the player's own clan only. Of the keyboard only {@link #KEYS}
 * is read, so nothing typed (chat, a bank PIN, a password) can end up in a clip.
 * Everything that touches {@link #rows} runs on the client thread.
 */
@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class ReplayRecorder {
	static final String KEY_FILE = "/io/droptracker/replay-key.txt";
	/** The most seconds a clip may hold before and after its moment. The converter has the same limits. */
	public static final int MAX_BEFORE = 45, MAX_AFTER = 15;
	/** The most seconds of a recording the player stops, a whole kill or a fight with a player. */
	public static final int MAX_LONG = 300;
	/** What can be clipped, in the order the Recorder tab lists it. */
	public static final List<SubmissionType> MOMENTS = List.of(SubmissionType.DROP, SubmissionType.KILL_TIME, SubmissionType.BOSS_KILL, SubmissionType.COLLECTION_LOG,
		SubmissionType.COMBAT_ACHIEVEMENT, SubmissionType.PET, SubmissionType.DEATH, SubmissionType.PVP_KILL, SubmissionType.LEVEL_UP,
		SubmissionType.EXPERIENCE_MILESTONE, SubmissionType.QUEST_COMPLETION, SubmissionType.DIARY, SubmissionType.SLAYER_TASK);
	/** The fields that say what a moment was. Never a death's source: that can be another player. */
	private static final List<String> NAMES = List.of("item", "pet_name", "task", "quest_name", "diary_name");
	private static final int SELF_MS = 40;
	private static final int CROWD_MS = 100;
	/** Tiles around the player: actors, then scenery and projectiles. */
	private static final int RANGE = 12;
	private static final int FAR = 24;
	private static final int MAX_ROWS = 200_000;
	private static final Pattern BEST = Pattern.compile("(?:(\\d+):)?(\\d+):(\\d\\d)[^:]{0,40}\\(new personal best\\)");
	/** The game's own count of a boss; laps, harvests and the like have other words. */
	private static final Pattern KILL = Pattern.compile("^Your (?:(.+?) kill|completed (.+?)|(.+?) (?:chest|completion|success)) count is");
	private static final Pattern TIME = Pattern.compile("(?i)^(?!Preparation|.*target time).*?(?:duration|time)\\D*?(?:(\\d+):)?(\\d+):(\\d\\d)");

	/** Row types. The server's converter reads the same numbers. */
	static final int SCENE = 0, SELF = 1, NPC = 2, PLAYER = 3, SPOT = 4, HIT = 5, SHOT = 6, GRAPHIC = 7, OBJECT = 8, ITEM = 9,
		VIEW = 10, CLICK = 11, SOUND = 12, FORM = 13, SCREEN = 14, SAY = 15, FLOORS = 16, TILE = 17, COST = 18, MOVE = 19;
	/** Whose tile a {@link #TILE} row gives, unless it is an NPC's index. */
	private static final int SELF_TILE = -1, HOVERED = -2, DESTINATION = -3;

	/** Bit n of a view's keys is entry n here. The replay page has the same list. */
	private static final int[] KEYS = {KeyCode.KC_LEFT, KeyCode.KC_RIGHT, KeyCode.KC_UP, KeyCode.KC_DOWN,
		KeyCode.KC_SHIFT, KeyCode.KC_CONTROL, KeyCode.KC_ALT, KeyCode.KC_ESCAPE, KeyCode.KC_F1, KeyCode.KC_F2, KeyCode.KC_F3,
		KeyCode.KC_F4, KeyCode.KC_F5, KeyCode.KC_F6, KeyCode.KC_F7, KeyCode.KC_F8, KeyCode.KC_F9, KeyCode.KC_F10,
		KeyCode.KC_F11, KeyCode.KC_F12};

	/** Changes to the world: kept while paused, so that the clip goes on with what is there by then. */
	private static final Set<Integer> LASTING = Set.of(SCENE, FLOORS, FORM, OBJECT, MOVE, ITEM);

	public enum Status { OFF, LOGGED_OUT, READY, CLIPPING, RECORDING, PAUSED }

	private final Client client;
	private final ClientThread clientThread;
	private final EventBus eventBus;
	private final ScheduledExecutorService executor;
	private final OkHttpClient http;
	private final Gson gson;
	private final ReplayMarkers markers;
	private final DropTrackerConfig config;
	private final ChatMessageUtil chat;
	private final ItemManager items;
	private final KeyManager keys;

	/** {@code v} is [type, time, ...]; {@code look} is set for players. */
	@RequiredArgsConstructor
	static final class Row {
		final int[] v;
		final int[] look;
		/** What was on screen, or what an NPC said. */
		ReplayScreen.Part[] parts;
	}

	private String key;
	private HotkeyListener hotkey;
	volatile boolean recording;
	/** Milliseconds the clip being recorded reaches back. */
	int before = 15_000;
	/** Milliseconds in the buffer: as far back as any clip may need to reach. */
	private int keep = before;
	private final Deque<Row> rows = new ArrayDeque<>();
	/** State older than the buffer that still applies: the scene, and what changed in it. */
	private final Map<String, Row> base = new LinkedHashMap<>();
	private final Map<Player, int[]> looks = new WeakHashMap<>();
	private final Map<Projectile, Integer> shots = new IdentityHashMap<>();
	private Scene scene;
	private int loads, plane;
	private int now, nextSelf, nextCrowd;
	private NPC opponent;
	/** The player last hit, and when; and since when, and until when, each player nearby was in view. */
	private Actor foe;
	private int foeAt;
	private final Map<Player, int[]> sight = new WeakHashMap<>();
	/** Since when, and until when, the player has been hitting each NPC. */
	private final Map<NPC, int[]> fights = new WeakHashMap<>();
	/** The boss whose count just went up, when, and how long the game says it took. */
	private String kill;
	private int killAt, killTook, tookAt;
	private int[] lastView;
	private final Map<Integer, Integer> lastTiles = new HashMap<>();
	/** The animation each nearby object was last seen in. */
	private final Map<Long, Integer> moves = new HashMap<>();
	private Map<String, String> settings;
	/** Map regions of every scene in the buffer, by load: markers are saved by region. */
	final Map<Integer, int[]> regions = new HashMap<>();
	/** The next column to look through for {@link #form}, and what was already looked up. */
	private int column;
	private final Set<Integer> seen = new HashSet<>();
	private long lastPress;
	private ReplayScreen screen;
	private ReplayScreen.Part[] lastParts;

	private int pressedAt = -1, endsAt;
	/** What this clip shows: type, name, submission id, and milliseconds after the clip's moment. */
	private final List<Object[]> moments = new ArrayList<>();
	private String name;
	/** What the player is told this clip was, and whether they asked for it. */
	private String label;
	private boolean asked;
	/** The player started this one and stops it; and is it paused. */
	private boolean manual, paused;
	/** The clock stands still while paused, which cuts the pause out of the clip. */
	private long clock, skipped;
	private volatile Status status = Status.OFF;
	private volatile int seconds;

	/** True in builds that carry a replay key. */
	public boolean isAvailable() {
		return key != null;
	}

	public void startUp() {
		try (InputStream in = ReplayRecorder.class.getResourceAsStream(KEY_FILE)) {
			key = in == null ? null : new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
		} catch (IOException e) {
			key = null;
		}
		if (key != null) {
			screen = new ReplayScreen(client);
			hotkey = new HotkeyListener(config::videoHotkey) {
				@Override
				public void hotkeyPressed() {
					clip();
				}
			};
		}
		refresh();
	}

	/** Follows the settings: nothing is recorded while clips are off. */
	public synchronized void refresh() {
		if (key != null) {
			record(config.videoCapture() && config.useApi());
		}
	}

	private void record(boolean on) {
		if (on == recording) {
			return;
		}
		recording = on;
		if (on) {
			eventBus.register(this);
			keys.registerKeyListener(hotkey);
		} else {
			eventBus.unregister(this);
			keys.unregisterKeyListener(hotkey);
			clientThread.invoke(this::clear);
		}
	}

	/** What to tell a player who just turned clips on. */
	public String turnedOn() {
		return key == null ? "Video clips aren't available in this version of the plugin yet."
			: !config.useApi() ? "Video clips need the DropTracker API. Turn on Use API under Advanced in the plugin settings."
			: "Video clips are on. Choose which moments to clip and how long in the DropTracker side panel, under Recorder."
				+ (config.showSidePanel() ? "" : " The side panel is hidden: turn it on under Advanced.");
	}

	public static List<String> chosen(DropTrackerConfig config) {
		return Arrays.asList(config.videoEvents().split(","));
	}

	/** Seconds before and after a moment of this kind. */
	public static int[] length(DropTrackerConfig config, SubmissionType type) {
		Matcher own = Pattern.compile("(?:^|,)" + type.name() + "=(\\d{1,3}):(\\d{1,3})(?:,|$)").matcher(String.valueOf(config.videoLengths()));
		boolean found = own.find();
		return new int[] {within(found ? Integer.parseInt(own.group(1)) : config.videoBefore(), MAX_BEFORE),
			within(found ? Integer.parseInt(own.group(2)) : config.videoAfter(), MAX_AFTER)};
	}

	/** Whether clips of this kind go back to the start of the kill or fight. */
	private static boolean whole(DropTrackerConfig config, SubmissionType type) {
		return type == SubmissionType.KILL_TIME ? config.videoWholeKill() : type == SubmissionType.BOSS_KILL ? config.videoWholeBoss()
			: type == SubmissionType.PVP_KILL && config.videoWholePvp();
	}

	/** Something happened that is being submitted; clips it if the player wants that. */
	void moment(SubmissionType type, CustomWebhookBody webhook) {
		if (!recording || !chosen(config).contains(type.name())) {
			return;
		}
		String[] about = about(type, webhook);
		int took = type == SubmissionType.KILL_TIME ? took(webhook) : 0;
		clientThread.invoke(() -> join(type, about[0], about[1], took));
	}

	/** Milliseconds from just before a kill began until its personal best was announced, or 0. */
	static int took(CustomWebhookBody webhook) {
		int longest = 0;
		for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
			for (CustomWebhookBody.Field field : embed.getFields()) {
				Matcher time = BEST.matcher(String.valueOf(field.getValue()));
				while (time.find()) {
					longest = Math.max(longest, took(time));
				}
			}
		}
		return longest;
	}

	private static int took(Matcher time) {
		return (NumberUtils.toInt(time.group(1)) * 3600 + Integer.parseInt(time.group(2)) * 60 + Integer.parseInt(time.group(3)) + 5) * 1000;
	}

	/** Adds a moment to the clip being recorded, or starts one with it; {@code took} is how long the kill was, if known. */
	void join(SubmissionType type, String what, String id, int took) {
		if (paused || pressedAt < 0 && !start(what, false)) {
			return;
		}
		moments.add(new Object[] {type.name(), what, id, now - pressedAt});
		// A drop and its collection log slot share a clip, and each gets its seconds after.
		int[] length = length(config, type);
		endsAt = Math.max(endsAt, Math.min(now + length[1] * 1000, pressedAt + MAX_AFTER * 1000));
		if (!manual) {
			reach(length[0] * 1000);
			reach(whole(config, type) ? took : 0);
		}
	}

	/** Makes the clip go this far back from now, if that fits. */
	private void reach(int millis) {
		millis -= now - pressedAt;
		if (millis <= MAX_LONG * 1000 - (endsAt - pressedAt)) {
			before = Math.max(before, millis);
		}
	}

	/** The boss of a kill count line, or null. */
	@Nullable
	static String boss(String message) {
		Matcher m = KILL.matcher(message);
		return !m.find() ? null : m.group(1) != null ? m.group(1) : m.group(2) != null ? m.group(2) : m.group(3);
	}

	/** Milliseconds from just before a kill began, by the time in a chat message, or 0. */
	static int time(String message) {
		int longest = 0;
		for (String line : message.split("\n")) {
			Matcher time = TIME.matcher(line);
			longest = Math.max(longest, time.find() ? took(time) : 0);
		}
		return longest;
	}

	/** Clips a boss kill once its lines are in. Many bosses have no kill time: those go back to the player's first hit. */
	private void killed() {
		String boss = kill;
		kill = null;
		NPC body = null;
		for (Map.Entry<NPC, int[]> fight : fights.entrySet()) {
			// A boss outranks whatever came with it.
			if (now - fight.getValue()[1] < 10_000 && (body == null || fight.getKey().getCombatLevel() > body.getCombatLevel())) {
				body = fight.getKey();
			}
		}
		int[] fight = body == null ? null : fights.remove(body);
		join(SubmissionType.BOSS_KILL, SubmissionType.BOSS_KILL.label + ": " + boss, "",
			killTook > 0 ? killTook : fight == null ? 0 : now - fight[0] + 2000);
		killTook = 0;
	}

	/** Extends since when, and until when, something has been going on; it starts over after a gap this long. */
	private <T> int[] span(Map<T, int[]> all, T who, int gap) {
		int[] span = all.computeIfAbsent(who, k -> new int[] {now, now});
		span[0] = now - span[1] > gap ? now : span[0];
		span[1] = now;
		return span;
	}

	/** What a moment is called, and its submission id. */
	static String[] about(SubmissionType type, CustomWebhookBody webhook) {
		String title = "", guid = "";
		long best = -1;
		for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
			String shown = "", id = "";
			long worth = 1;
			for (CustomWebhookBody.Field field : embed.getFields()) {
				if (NAMES.contains(field.getName())) {
					shown = field.getValue();
				} else if ("guid".equals(field.getName())) {
					id = field.getValue();
				} else if (type == SubmissionType.DROP && List.of("value", "quantity").contains(field.getName())) {
					worth *= Math.max(1, NumberUtils.toLong(field.getValue()));
				}
			}
			// A kill's loot arrives together: name the clip after the best of it.
			if (worth > best) {
				best = worth;
				title = shown;
				guid = id;
			}
		}
		return new String[] {title.isEmpty() ? type.label : type.label + ": " + title, guid};
	}

	public synchronized void shutDown() {
		record(false);
	}

	private void clear() {
		rows.clear();
		base.clear();
		looks.clear();
		shots.clear();
		scene = null;
		opponent = null;
		foe = null;
		sight.clear();
		fights.clear();
		kill = null;
		lastView = null;
		lastTiles.clear();
		moves.clear();
		regions.clear();
		lastParts = null;
		if (screen != null) {
			screen.clear();
		}
		if (pressedAt >= 0) {
			finish(label, asked, false, "Recording was turned off.");
			end();
		}
	}

	/** What the recorder is doing, for the Recorder tab. */
	public Status status() {
		return recording ? status : Status.OFF;
	}

	/** How long the player's own recording is so far. */
	public int seconds() {
		return seconds;
	}

	/** Clips the last seconds, and the ones after too. */
	public void clip() {
		clientThread.invoke(() -> {
			if (pressedAt >= 0) {
				// Only the hotkey gets here: the button is greyed out.
				chat.sendChatMessage("Already recording a clip.");
			} else if (start("", true)) {
				before = within(config.videoBefore(), MAX_BEFORE) * 1000;
				endsAt = now + within(config.videoAfter(), MAX_AFTER) * 1000;
			}
		});
	}

	/** Records until {@link #stop}, or {@link #MAX_LONG}. A clip already being recorded becomes this one. */
	public void open() {
		clientThread.invoke(this::begin);
	}

	void begin() {
		if (pressedAt < 0) {
			if (!start("", true)) {
				return;
			}
			before = 1000;
		}
		asked = manual = true;
		endsAt = pressedAt + MAX_LONG * 1000 - before;
	}

	/** Leaves out what happens until this is called again. */
	public void pause() {
		clientThread.invoke(this::hold);
	}

	void hold() {
		paused = manual && !paused;
	}

	public void stop() {
		clientThread.invoke(() -> {
			if (manual) {
				endsAt = now;
			}
		});
	}

	private boolean start(String what, boolean byPlayer) {
		Player self = client.getLocalPlayer();
		if (!recording || rows.isEmpty() || self == null || client.getGameState() != GameState.LOGGED_IN) {
			return false;
		}
		seen.clear();
		column = 0;
		pressedAt = endsAt = now;
		before = 0;
		moments.clear();
		name = self.getName();
		label = what;
		asked = byPlayer;
		return true;
	}

	private void end() {
		pressedAt = -1;
		manual = paused = false;
	}

	private static int within(int seconds, int max) {
		return Math.max(1, Math.min(max, seconds));
	}

	/** Says how it went in the chat: always for a clip the player asked for, and always when it failed. */
	private void finish(String what, boolean byPlayer, boolean ok, String why) {
		if (!ok || byPlayer || config.receiveInGameMessages()) {
			chat.sendChatMessage((ok ? "Clip sent" : "Your clip was not sent") + (what.isEmpty() ? "." : " (" + what + ").") + (ok ? "" : " " + why));
		}
	}

	/* ===================== Capture ===================== */

	/** Notes when recording itself holds the game up, so that a clip can tell. */
	@Subscribe
	public void onClientTick(ClientTick event) {
		long start = System.nanoTime();
		tick();
		int took = (int) ((System.nanoTime() - start) / 1000);
		if (took > 2000 && !rows.isEmpty()) {
			add(new int[] {COST, now, took}, null);
		}
		status = client.getGameState() != GameState.LOGGED_IN && client.getGameState() != GameState.LOADING ? Status.LOGGED_OUT
			: paused ? Status.PAUSED : manual ? Status.RECORDING : pressedAt >= 0 ? Status.CLIPPING : Status.READY;
		seconds = manual ? (now - pressedAt) / 1000 : 0;
	}

	private void tick() {
		long time = System.nanoTime() / 1_000_000L;
		skipped += paused ? time - clock : 0;
		clock = time;
		now = (int) (time - skipped & Integer.MAX_VALUE);
		if (pressedAt >= 0 && now >= endsAt) {
			send();
		}
		if (markers != null) {
			markers.state(client.getGameState());
		}
		if (kill != null && now - killAt > 700) {
			killed();
		}
		if (!ready()) {
			return;
		}
		forms();
		if (paused) {
			return;
		}
		view();
		tiles();
		if (now < nextSelf && nextSelf - now <= SELF_MS) {
			return;
		}
		nextSelf = now + SELF_MS;
		boolean crowd = now >= nextCrowd || nextCrowd - now > CROWD_MS;
		if (crowd) {
			nextCrowd = now + CROWD_MS;
			if (pressedAt < 0 && config != null) {
				keep = within(config.videoBefore(), MAX_BEFORE);
				for (String moment : chosen(config)) {
					for (SubmissionType type : MOMENTS) {
						if (type.name().equals(moment)) {
							keep = Math.max(keep, whole(config, type) ? MAX_LONG : length(config, type)[0]);
						}
					}
				}
				keep *= 1000;
			}
		}
		if (crowd && screen != null) {
			ReplayScreen.Part[] parts = screen.capture(config.privacyMode());
			if (!Arrays.equals(parts, lastParts)) {
				add(SCREEN, parts);
				lastParts = parts;
			}
		}
		Player self = client.getLocalPlayer();
		WorldView view = self.getWorldView();
		WorldPoint at = self.getWorldLocation();
		pickOpponent(self, view, at);

		HeadIcon prayer = self.getOverheadIcon();
		int[] v = row(SELF, 18);
		actor(v, 2, self);
		v[10] = client.getBoostedSkillLevel(Skill.HITPOINTS);
		v[11] = client.getRealSkillLevel(Skill.HITPOINTS);
		v[12] = prayer == null ? -1 : prayer.ordinal();
		v[13] = self.getSkullIcon();
		v[14] = self.getHealthRatio() >= 0 ? 1 : 0;
		v[15] = opponent == null ? -1 : opponent.getIndex();
		v[16] = crowd ? 1 : 0;
		v[17] = client.getGameCycle();
		add(v, look(self));

		if (!crowd) {
			if (opponent != null) {
				npc(opponent);
			}
			return;
		}
		spots(self);
		for (NPC npc : view.npcs()) {
			if (npc == opponent || near(npc, at)) {
				npc(npc);
				spots(npc);
			}
		}
		for (Player player : view.players()) {
			if (player != self && player.getPlayerComposition() != null && near(player, at)) {
				int[] p = row(PLAYER, 12);
				span(sight, player, 5000);
				p[2] = player.getId();
				actor(p, 3, player);
				p[11] = player.getHealthRatio();
				add(p, look(player));
				spots(player);
			}
		}
		moves(view, at);
		int cycle = client.getGameCycle();
		for (GraphicsObject g : view.getGraphicsObjects()) {
			LocalPoint p = g.getLocation();
			if (g.finished() || g.getLevel() != plane || g.getStartCycle() > cycle || p == null
				|| p.distanceTo(self.getLocalLocation()) > FAR * Perspective.LOCAL_TILE_SIZE) {
				continue;
			}
			add(new int[] {GRAPHIC, now, g.getId(), worldX(view, p), worldY(view, p),
				Perspective.getTileHeight(client, p, plane) - g.getZ(), g.getAnimationFrame()}, null);
		}
	}

	/** Logged in with a scene; also notes a new scene or floor before anything is recorded in it. */
	private boolean ready() {
		Player self = client.getLocalPlayer();
		if (client.getGameState() != GameState.LOGGED_IN || self == null || self.getPlayerComposition() == null
			|| self.getLocalLocation() == null || self.getWorldView() == null) {
			return false;
		}
		WorldView view = self.getWorldView();
		int level = self.getWorldLocation().getPlane();
		if (view.getScene() == scene && level == plane) {
			return true;
		}
		if (view.getScene() != scene) {
			scene = view.getScene();
			loads++;
			opponent = null;
			shots.clear();
		}
		plane = level;
		int[][] chunks = view.isInstance() ? view.getInstanceTemplateChunks()[plane] : new int[0][];
		int[] v = row(SCENE, 7 + chunks.length * (chunks.length == 0 ? 0 : chunks[0].length));
		v[2] = loads;
		v[3] = view.getBaseX();
		v[4] = view.getBaseY();
		v[5] = plane;
		v[6] = chunks.length;
		int i = 7;
		for (int[] column : chunks) {
			for (int chunk : column) {
				v[i++] = chunk;
			}
		}
		add(v, null);
		// The other floors of an instance are pieced together separately.
		if (view.isInstance()) {
			int[][][] all = view.getInstanceTemplateChunks();
			for (int z = 0; z < all.length; z++) {
				int[] chunk = Arrays.stream(all[z]).flatMapToInt(Arrays::stream).toArray();
				if (z != plane && Arrays.stream(chunk).anyMatch(c -> c != -1)) {
					add(join(new int[] {FLOORS, now, loads, z}, chunk), null);
				}
			}
		}
		lastView = null;
		lastTiles.clear();
		moves.clear();
		lastParts = null;
		regions.put(loads, view.getMapRegions());
		seen.clear();
		column = 0;
		return true;
	}

	/** Camera, mouse and control keys, whenever one of them changed. */
	private void view() {
		WorldView view = client.getLocalPlayer().getWorldView();
		// Where someone clicks on the PIN screen is the PIN.
		boolean secret = screen != null && screen.secret();
		Point mouse = secret ? null : client.getMouseCanvasPosition();
		int[] v = row(VIEW, 23);
		// Sixteenths of a unit: whole ones make a close camera tremble.
		v[2] = (int) Math.round((view.getBaseX() * Perspective.LOCAL_TILE_SIZE + (double) client.getCameraFpX()) * 16);
		v[3] = (int) Math.round((view.getBaseY() * Perspective.LOCAL_TILE_SIZE + (double) client.getCameraFpY()) * 16);
		v[4] = Math.round(client.getCameraFpZ() * 16);
		v[5] = client.getCameraPitch();
		v[6] = client.getCameraYaw();
		v[7] = client.getScale();
		v[8] = mouse == null ? -1 : mouse.getX();
		v[9] = mouse == null ? -1 : mouse.getY();
		// A press and release between two ticks still shows.
		long press = client.getMouseLastPressedMillis();
		v[10] = secret ? 0 : client.getMouseCurrentButton() == 0 && press != lastPress && lastPress != 0 ? 1 : client.getMouseCurrentButton();
		lastPress = press;
		for (int i = 0; i < KEYS.length; i++) {
			v[11] |= client.isKeyPressed(KEYS[i]) ? 1 << i : 0;
		}
		v[12] = client.getCanvasWidth();
		v[13] = client.getCanvasHeight();
		v[14] = client.getViewportXOffset();
		v[15] = client.getViewportYOffset();
		v[16] = client.getViewportWidth();
		v[17] = client.getViewportHeight();
		v[18] = client.getVarbitValue(VarbitID.OPTION_HIDE_ROOFTOPS);
		v[19] = client.getSkyboxColor();
		v[20] = client.getPreferences().getAreaSoundEffectVolume();
		v[21] = (int) (client.getMinimapZoom() * 100);
		v[22] = (int) (client.getTextureProvider().getBrightness() * 1000);
		if (lastView == null || !Arrays.equals(lastView, 2, v.length, v, 2, v.length)) {
			add(v, null);
			lastView = v;
		}
	}

	/** Where the server has the player, what the mouse is over and where the player walks to. */
	private void tiles() {
		Player self = client.getLocalPlayer();
		WorldView view = self.getWorldView();
		boolean shown = client.getVarbitValue(VarbitID.CUTSCENE_STATUS) != 1;
		tile(SELF_TILE, shown ? self.getWorldLocation() : null);
		Tile hovered = shown ? view.getSelectedSceneTile() : null;
		tile(HOVERED, hovered == null ? null : hovered.getWorldLocation());
		LocalPoint to = shown ? client.getLocalDestinationLocation() : null;
		tile(DESTINATION, to == null ? null : WorldPoint.fromLocal(view, to.getX(), to.getY(), plane));
	}

	private void tile(int whose, @Nullable WorldPoint at) {
		int x = at == null ? -1 : at.getX(), y = at == null ? -1 : at.getY();
		Integer last = lastTiles.put(whose, x << 16 | y);
		if (last == null || last != (x << 16 | y)) {
			add(new int[] {TILE, now, whose, x, y}, null);
		}
	}

	/** What already lies on the ground, and what objects that depend on this player's progress (patches, doors) show, a few columns a tick. */
	private void forms() {
		Tile[][][] tiles = scene == null ? null : scene.getTiles();
		if (tiles == null || plane >= tiles.length) {
			return;
		}
		for (int end = column + 8; column < Math.min(end, tiles[plane].length); column++) {
			for (Tile tile : tiles[plane][column]) {
				if (tile != null) {
					form(tile.getWallObject());
					form(tile.getDecorativeObject());
					form(tile.getGroundObject());
					for (GameObject o : tile.getGameObjects()) {
						form(o);
					}
					if (tile.getGroundItems() != null) {
						tile.getGroundItems().forEach(item -> item(tile, item, item.getQuantity()));
					}
				}
			}
		}
	}

	/** Animations the server puts on objects, such as a cannon turning; no event tells. */
	private void moves(WorldView view, WorldPoint at) {
		Tile[][][] tiles = scene.getTiles();
		if (tiles == null || plane >= tiles.length) {
			return;
		}
		int midX = at.getX() - view.getBaseX(), midY = at.getY() - view.getBaseY();
		for (int x = Math.max(0, midX - FAR); x <= Math.min(midX + FAR, tiles[plane].length - 1); x++) {
			for (int y = Math.max(0, midY - FAR); y <= Math.min(midY + FAR, tiles[plane][x].length - 1); y++) {
				for (GameObject o : tiles[plane][x][y] == null ? new GameObject[0] : tiles[plane][x][y].getGameObjects()) {
					if (o == null) {
						continue;
					}
					DynamicObject moving = o.getRenderable() instanceof DynamicObject ? (DynamicObject) o.getRenderable() : null;
					int id = moving == null || moving.getAnimation() == null ? -1 : moving.getAnimation().getId();
					Integer last = moves.put(o.getHash(), id);
					if (id != (last == null ? -1 : last)) {
						Point corner = o.getSceneMinLocation();
						add(new int[] {MOVE, now, view.getBaseX() + corner.getX(), view.getBaseY() + corner.getY(), plane, o.getId(),
							o.getConfig() & 31, id, id < 0 ? 0 : moving.getAnimFrame()}, null);
					}
				}
			}
		}
	}

	private void form(@Nullable TileObject o) {
		if (o != null && seen.add(o.getId())) {
			int shape = shape(o.getId());
			if (shape != o.getId()) {
				add(new int[] {FORM, now, o.getId(), shape}, null);
			}
		}
	}

	/** The object an id shows right now, or -1 for nothing. */
	private int shape(int id) {
		ObjectComposition def = client.getObjectDefinition(id);
		if (def == null || def.getImpostorIds() == null) {
			return id;
		}
		def = def.getImpostor();
		return def == null ? -1 : def.getId();
	}

	/** The mark the game leaves where you click: 1 the yellow cross, 2 the red one. */
	@Subscribe
	public void onMenuOptionClicked(MenuOptionClicked event) {
		if (markers != null) {
			markers.clicked(event);
		}
		Point mouse = client.getMouseCanvasPosition();
		String action = String.valueOf(event.getMenuAction());
		int kind = action.equals("WALK") ? 1
			: action.matches("((ITEM_USE|WIDGET_TARGET)_ON_)?(GAME_OBJECT|NPC|PLAYER|GROUND_ITEM)(_.*)?") ? 2 : 0;
		if (kind > 0 && mouse != null && ready() && (screen == null || !screen.secret())) {
			add(new int[] {CLICK, now, mouse.getX(), mouse.getY(), kind}, null);
		}
	}

	@Subscribe
	public void onChatMessage(ChatMessage event) {
		if (screen != null) {
			screen.heard(event);
		}
		if ((event.getType() == ChatMessageType.GAMEMESSAGE || event.getType() == ChatMessageType.SPAM) && !paused) {
			String message = Text.removeTags(event.getMessage()), boss = boss(message);
			// Its count and its time come together, in either order.
			int took = time(message);
			if (took > 0) {
				killTook = now - tookAt > 2000 ? took : Math.max(killTook, took);
				tookAt = now;
			}
			if (boss != null && chosen(config).contains(SubmissionType.BOSS_KILL.name())) {
				killTook = now - tookAt > 2000 ? 0 : killTook;
				kill = boss;
				killAt = now;
			}
		}
	}

	/** What a player says goes to the player's own clan at most, under -1 - their index. */
	@Subscribe
	public void onOverheadTextChanged(OverheadTextChanged event) {
		int kind = kind(event.getActor());
		if (event.getOverheadText() != null && ready() && (kind == 1 || kind == 2 && !config.privacyMode().hidesMessages())) {
			int index = index(event.getActor());
			Row row = new Row(new int[] {SAY, now, kind == 1 ? index : -1 - index}, null);
			row.parts = new ReplayScreen.Part[] {new ReplayScreen.Part(new int[0], kind == 1 ? event.getOverheadText() : "",
				kind == 1 ? null : event.getOverheadText())};
			add(row);
		}
	}

	/** A player who dies soon after a hit of ours counts as our kill. Their name stays out of it. */
	@Subscribe
	public void onActorDeath(ActorDeath event) {
		if (foe != null && event.getActor() == foe && now - foeAt < 10_000) {
			int[] seen = sight.get(foe);
			foe = null;
			if (chosen(config).contains(SubmissionType.PVP_KILL.name())) {
				join(SubmissionType.PVP_KILL, SubmissionType.PVP_KILL.label, "",
					seen == null ? 0 : Math.min(now - seen[0], (MAX_LONG - MAX_AFTER) * 1000));
			}
		}
	}

	@Subscribe
	public void onSoundEffectPlayed(SoundEffectPlayed event) {
		if (!event.isConsumed() && ready()) {
			add(new int[] {SOUND, now, event.getSoundId(), event.getDelay(), client.getPreferences().getSoundEffectVolume(), -1, -1, 0}, null);
		}
	}

	@Subscribe
	public void onAreaSoundEffectPlayed(AreaSoundEffectPlayed event) {
		if (!event.isConsumed() && ready()) {
			WorldView view = client.getLocalPlayer().getWorldView();
			add(new int[] {SOUND, now, event.getSoundId(), event.getDelay(), client.getPreferences().getAreaSoundEffectVolume(),
				view.getBaseX() + event.getSceneX(), view.getBaseY() + event.getSceneY(), event.getRange()}, null);
		}
	}

	private void pickOpponent(Player self, WorldView view, WorldPoint at) {
		if (self.getInteracting() instanceof NPC) {
			opponent = (NPC) self.getInteracting();
		}
		if (opponent != null && (opponent.getWorldView() != view || opponent.getWorldLocation().distanceTo(at) > FAR)) {
			opponent = null;
		}
		if (opponent == null) {
			for (NPC npc : view.npcs()) {
				if (npc.getInteracting() == self) {
					opponent = npc;
					return;
				}
			}
		}
	}

	private static boolean near(Actor actor, WorldPoint at) {
		return actor.getLocalLocation() != null && actor.getWorldLocation().distanceTo(at) <= RANGE;
	}

	private void npc(NPC npc) {
		NPCComposition shape = npc.getTransformedComposition();
		if (shape == null || npc.getLocalLocation() == null) {
			return;
		}
		int[] archives = npc.getOverheadArchiveIds();
		short[] sprites = npc.getOverheadSpriteIds();
		int icons = archives == null || sprites == null ? 0 : Math.min(8, Math.min(archives.length, sprites.length));
		int[] v = row(NPC, 14 + icons * 2);
		v[2] = npc.getIndex();
		v[3] = shape.getId();
		actor(v, 4, npc);
		v[12] = npc.getHealthRatio();
		v[13] = npc.getHealthScale();
		for (int i = 0; i < icons; i++) {
			v[14 + i * 2] = archives[i];
			v[15 + i * 2] = sprites[i];
		}
		add(v, null);
		tile(npc.getIndex(), npc.getWorldLocation());
	}

	/** Eight numbers: position in 1/128 tiles, heading, action, its frame, stance, its frame, is the stance a movement. */
	private static void actor(int[] v, int i, Actor a) {
		LocalPoint p = a.getLocalLocation();
		v[i] = worldX(a.getWorldView(), p);
		v[i + 1] = worldY(a.getWorldView(), p);
		v[i + 2] = a.getCurrentOrientation() & 2047;
		v[i + 3] = a.getAnimation();
		v[i + 4] = a.getAnimationFrame();
		v[i + 5] = a.getPoseAnimation();
		v[i + 6] = a.getPoseAnimationFrame();
		v[i + 7] = a.getPoseAnimation() != a.getIdlePoseAnimation() ? 1 : 0;
	}

	private void spots(Actor actor) {
		if (actor.getSpotAnims() == null || actor.getLocalLocation() == null) {
			return;
		}
		for (ActorSpotAnim spot : actor.getSpotAnims()) {
			if (spot.getStartCycle() <= client.getGameCycle() && spot.getId() >= 0) {
				add(new int[] {SPOT, now, kind(actor), index(actor), spot.getId(), spot.getFrame(), spot.getHeight()}, null);
			}
		}
	}

	/** -1 nobody, 0 the recording player, 1 an NPC, 2 another player. */
	private int kind(@Nullable Actor actor) {
		return actor == null ? -1 : actor == client.getLocalPlayer() ? 0 : actor instanceof NPC ? 1 : 2;
	}

	private static int index(@Nullable Actor actor) {
		return actor instanceof NPC ? ((NPC) actor).getIndex() : actor instanceof Player ? ((Player) actor).getId() : -1;
	}

	/** What a player looks like: gender, NPC form, worn slots, colours, then recoloured slots. */
	private int[] look(Player player) {
		PlayerComposition c = player.getPlayerComposition();
		int[] slots = c.getEquipmentIds();
		int[] colors = c.getColors();
		ColorTextureOverride[] overrides = c.getColorTextureOverrides();
		int[] out = new int[4 + slots.length + colors.length];
		out[0] = c.getGender();
		out[1] = c.getTransformedNpcId();
		out[2] = slots.length;
		System.arraycopy(slots, 0, out, 3, slots.length);
		out[3 + slots.length] = colors.length;
		System.arraycopy(colors, 0, out, 4 + slots.length, colors.length);
		for (int i = 0; overrides != null && i < Math.min(slots.length, overrides.length); i++) {
			if (overrides[i] != null) {
				out = append(append(append(out, new short[] {(short) i}), overrides[i].getColorToReplaceWith()),
					overrides[i].getTextureToReplaceWith());
			}
		}
		// Rows of an unchanged outfit share one array.
		int[] last = looks.get(player);
		if (Arrays.equals(last, out)) {
			return last;
		}
		looks.put(player, out);
		return out;
	}

	private static int[] append(int[] to, @Nullable short[] values) {
		int n = values == null ? 0 : values.length;
		int[] out = Arrays.copyOf(to, to.length + 1 + n);
		out[to.length] = values == null ? -1 : n;
		for (int i = 0; i < n; i++) {
			out[to.length + 1 + i] = values[i];
		}
		return out;
	}

	@Subscribe
	public void onHitsplatApplied(HitsplatApplied event) {
		Hitsplat hit = event.getHitsplat();
		if (hit.isMine() && kind(event.getActor()) == 2) {
			foe = event.getActor();
			foeAt = now;
		}
		if (hit.isMine() && event.getActor() instanceof NPC) {
			span(fights, (NPC) event.getActor(), 30_000);
		}
		if (ready()) {
			add(new int[] {HIT, now, kind(event.getActor()), index(event.getActor()), hit.getHitsplatType(), hit.getAmount()}, null);
		}
	}

	@Subscribe
	public void onProjectileMoved(ProjectileMoved event) {
		Projectile p = event.getProjectile();
		WorldPoint from = p.getSourcePoint();
		WorldPoint to = p.getTargetPoint();
		if (!ready() || shots.containsKey(p) || from == null || to == null
			|| client.getLocalPlayer().getWorldLocation().distanceTo(from) > FAR) {
			return;
		}
		int cycle = client.getGameCycle();
		shots.values().removeIf(end -> end < cycle);
		shots.put(p, p.getEndCycle());
		add(new int[] {SHOT, now, p.getId(), (p.getStartCycle() - cycle) * 20, (p.getEndCycle() - p.getStartCycle()) * 20,
			from.getX(), from.getY(), to.getX(), to.getY(), kind(p.getSourceActor()), index(p.getSourceActor()),
			kind(p.getTargetActor()), index(p.getTargetActor())}, null);
	}

	@Subscribe
	public void onGameObjectSpawned(GameObjectSpawned e) {
		object(e.getTile(), e.getGameObject(), e.getGameObject().getConfig(), true);
	}

	@Subscribe
	public void onGameObjectDespawned(GameObjectDespawned e) {
		object(e.getTile(), e.getGameObject(), e.getGameObject().getConfig(), false);
	}

	@Subscribe
	public void onGroundObjectSpawned(GroundObjectSpawned e) {
		object(e.getTile(), e.getGroundObject(), e.getGroundObject().getConfig(), true);
	}

	@Subscribe
	public void onGroundObjectDespawned(GroundObjectDespawned e) {
		object(e.getTile(), e.getGroundObject(), e.getGroundObject().getConfig(), false);
	}

	@Subscribe
	public void onWallObjectSpawned(WallObjectSpawned e) {
		object(e.getTile(), e.getWallObject(), e.getWallObject().getConfig(), true);
	}

	@Subscribe
	public void onWallObjectDespawned(WallObjectDespawned e) {
		object(e.getTile(), e.getWallObject(), e.getWallObject().getConfig(), false);
	}

	@Subscribe
	public void onDecorativeObjectSpawned(DecorativeObjectSpawned e) {
		object(e.getTile(), e.getDecorativeObject(), e.getDecorativeObject().getConfig(), true);
	}

	@Subscribe
	public void onDecorativeObjectDespawned(DecorativeObjectDespawned e) {
		object(e.getTile(), e.getDecorativeObject(), e.getDecorativeObject().getConfig(), false);
	}

	/** A change to the scenery. The load itself fires these too, but not while logged in, so {@link #ready} skips it. */
	private void object(Tile tile, TileObject o, int config, boolean spawned) {
		if (!ready() || o.getPlane() != plane || o.getLocalLocation() == null) {
			return;
		}
		Point corner = o instanceof GameObject ? ((GameObject) o).getSceneMinLocation() : tile.getSceneLocation();
		WorldView view = client.getLocalPlayer().getWorldView();
		int x = view.getBaseX() + corner.getX();
		int y = view.getBaseY() + corner.getY();
		WorldPoint at = client.getLocalPlayer().getWorldLocation();
		if (Math.max(Math.abs(x - at.getX()), Math.abs(y - at.getY())) > FAR) {
			return;
		}
		boolean corners = o instanceof WallObject && ((WallObject) o).getRenderable2() != null;
		add(new int[] {OBJECT, now, x, y, plane, o.getId(), config & 31, (config >> 6 & 3) * 512, spawned ? shape(o.getId()) : -1,
			worldX(view, o.getLocalLocation()), worldY(view, o.getLocalLocation()), -o.getZ(), corners ? 1 : 0}, null);
	}

	@Subscribe
	public void onItemSpawned(ItemSpawned e) {
		item(e.getTile(), e.getItem(), e.getItem().getQuantity());
	}

	@Subscribe
	public void onItemDespawned(ItemDespawned e) {
		item(e.getTile(), e.getItem(), 0);
	}

	@Subscribe
	public void onItemQuantityChanged(ItemQuantityChanged e) {
		item(e.getTile(), e.getItem(), e.getNewQuantity());
	}

	/** How many of an item a tile holds now, over all its stacks; with what Ground Items goes by to label it. */
	private void item(Tile tile, TileItem item, int quantity) {
		if (ready()) {
			WorldPoint at = tile.getWorldLocation();
			long total = quantity;
			for (TileItem other : tile.getGroundItems() == null ? List.<TileItem>of() : tile.getGroundItems()) {
				total += other != item && other.getId() == item.getId() ? other.getQuantity() : 0;
			}
			add(new int[] {ITEM, now, at.getX(), at.getY(), at.getPlane(), item.getId(), (int) Math.min(total, Integer.MAX_VALUE),
				items == null ? 0 : (int) items.getItemPrice(item.getId()), item.getOwnership(), client.getVarbitValue(VarbitID.IRONMAN)}, null);
		}
	}

	private static int worldX(WorldView view, LocalPoint p) {
		return view.getBaseX() * Perspective.LOCAL_TILE_SIZE + p.getX();
	}

	private static int worldY(WorldView view, LocalPoint p) {
		return view.getBaseY() * Perspective.LOCAL_TILE_SIZE + p.getY();
	}

	/* ===================== Buffer ===================== */

	private int[] row(int type, int length) {
		int[] v = new int[length];
		v[0] = type;
		v[1] = now;
		return v;
	}

	private void add(int type, ReplayScreen.Part[] parts) {
		Row row = new Row(new int[] {type, now}, null);
		row.parts = parts;
		add(row);
	}

	void add(int[] v, @Nullable int[] look) {
		add(new Row(v, look));
	}

	private void add(Row row) {
		if (paused && !LASTING.contains(row.v[0])) {
			return;
		}
		rows.addLast(row);
		int start = pressedAt >= 0 ? pressedAt - Math.max(keep, before) : row.v[1] - keep;
		while (rows.peekFirst().v[1] < start || rows.size() > MAX_ROWS) {
			Row old = rows.removeFirst();
			retire(old, base);
			if (old.v[0] == SCENE) {
				regions.keySet().removeIf(load -> load < old.v[2]);
			}
		}
	}

	private static void retire(Row row, Map<String, Row> base) {
		int[] v = row.v;
		if (v[0] == SCENE) {
			Row old = base.get("scene");
			if (old == null || old.v[2] != v[2]) {
				base.clear();
			}
			base.put("scene", row);
		} else if (v[0] == FLOORS) {
			base.put("z" + v[2] + "," + v[3], row);
		} else if (v[0] == VIEW) {
			base.put("view", row);
		} else if (v[0] == SCREEN) {
			base.put("screen", row);
		} else if (v[0] == TILE) {
			base.put("t" + v[2], row);
		} else if (v[0] == FORM) {
			base.put("f" + v[2], row);
		} else if (v[0] == OBJECT) {
			base.put("o" + v[2] + "," + v[3] + "," + v[4] + "," + v[5] + "," + v[6], row);
		} else if (v[0] == MOVE) {
			base.put("m" + v[2] + "," + v[3] + "," + v[4] + "," + v[5] + "," + v[6], row);
		} else if (v[0] == ITEM) {
			String at = "i" + v[2] + "," + v[3] + "," + v[4] + "," + v[5];
			if (v[6] == 0) {
				base.remove(at);
			} else {
				base.put(at, row);
			}
		}
	}

	/** The clip's rows, oldest first, after what still applied when it began. */
	private List<Row> window() {
		Map<String, Row> state = new LinkedHashMap<>(base);
		List<Row> all = new ArrayList<>();
		for (Row row : rows) {
			if (row.v[1] < pressedAt - before) {
				retire(row, state);
			} else {
				all.add(row);
			}
		}
		all.addAll(0, state.values());
		return all;
	}

	private Map<String, Object> head() {
		Map<String, Object> clip = new LinkedHashMap<>();
		clip.put("v", 1);
		clip.put("name", name);
		clip.put("moments", new ArrayList<>(moments));
		clip.put("revision", client.getRevision());
		clip.put("world", client.getWorld());
		clip.put("pressed", pressedAt);
		// Less than asked for when recording started only just before.
		clip.put("before", Math.max(0, Math.min(before, pressedAt - rows.peekFirst().v[1])));
		clip.put("after", endsAt - pressedAt);
		clip.put("settings", settings);
		return clip;
	}

	List<Object[]> moments() {
		return moments;
	}

	Map<String, Object> export() {
		return pack(head(), window());
	}

	/** Numbers outfits and parts of the screen. A long clip has many, so not on the client thread. */
	private static Map<String, Object> pack(Map<String, Object> clip, List<Row> all) {
		Map<IntBuffer, Integer> ids = new LinkedHashMap<>();
		Map<ReplayScreen.Part, Integer> parts = new LinkedHashMap<>();
		int[] shown = new int[0];
		List<int[]> out = new ArrayList<>();
		for (Row row : all) {
			int[] v = row.v;
			if (row.look != null) {
				Integer id = ids.computeIfAbsent(IntBuffer.wrap(row.look), k -> ids.size());
				v = Arrays.copyOf(v, v.length + 1);
				v[v.length - 1] = id;
			}
			if (row.parts != null) {
				int[] now = Arrays.stream(row.parts).mapToInt(p -> parts.computeIfAbsent(p, k -> parts.size())).toArray();
				v = v[0] == SCREEN ? change(v[1], shown, now) : join(v, now);
				shown = v[0] == SCREEN ? now : shown;
			}
			out.add(v);
		}
		List<int[]> outfits = new ArrayList<>();
		ids.keySet().forEach(look -> outfits.add(look.array()));
		clip.put("looks", outfits);
		clip.put("rows", out);
		List<int[]> values = new ArrayList<>();
		List<String> texts = new ArrayList<>();
		Map<Integer, String> own = new LinkedHashMap<>();
		for (ReplayScreen.Part part : parts.keySet()) {
			if (part.own != null) {
				own.put(texts.size(), part.own);
			}
			values.add(part.v);
			texts.add(part.text == null ? "" : part.text);
		}
		clip.put("parts", values);
		clip.put("texts", texts);
		clip.put("own", own);
		return clip;
	}

	/** [SCREEN, time, how many stay at the start, how many stay at the end, what goes between]. */
	private static int[] change(int time, int[] old, int[] now) {
		int max = Math.min(old.length, now.length), start = 0, end = 0;
		while (start < max && old[start] == now[start]) {
			start++;
		}
		while (end < max - start && old[old.length - 1 - end] == now[now.length - 1 - end]) {
			end++;
		}
		return join(new int[] {SCREEN, time, start, end}, Arrays.copyOfRange(now, start, now.length - end));
	}

	private static int[] join(int[] a, int[] b) {
		int[] out = Arrays.copyOf(a, a.length + b.length);
		System.arraycopy(b, 0, out, a.length, b.length);
		return out;
	}

	private void send() {
		settings = markers.settings(regions.values().stream().flatMapToInt(Arrays::stream).toArray());
		settings.put("gpu", String.valueOf(client.isGpu()));
		Map<String, Object> clip = head();
		List<Row> all = window();
		String what = label;
		boolean byPlayer = asked;
		end();
		executor.execute(() -> {
			try {
				ByteArrayOutputStream bytes = new ByteArrayOutputStream();
				try (Writer out = new OutputStreamWriter(new GZIPOutputStream(bytes), StandardCharsets.UTF_8)) {
					gson.toJson(pack(clip, all), out);
				}
				Request request = new Request.Builder().url(DropTrackerUrls.web("replay-lab"))
					.header("Authorization", "Bearer " + key)
					.post(RequestBody.create(MediaType.parse("application/gzip"), bytes.toByteArray())).build();
				try (Response response = http.newCall(request).execute()) {
					finish(what, byPlayer, response.isSuccessful(), response.code() == 429 ? "Too many clips are waiting on the server."
						: "The server refused it (" + response.code() + ").");
				}
			} catch (Exception e) {
				log.debug("Replay upload failed", e);
				finish(what, byPlayer, false, "The DropTracker could not be reached.");
			}
		});
	}
}
