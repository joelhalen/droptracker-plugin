package io.droptracker.service;

import com.google.gson.Gson;
import io.droptracker.api.DropTrackerUrls;
import java.io.*;
import java.nio.IntBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.Deque;
import java.util.concurrent.ScheduledExecutorService;
import java.util.function.BiConsumer;
import java.util.zip.GZIPOutputStream;
import javax.annotation.Nullable;
import javax.inject.*;
import javax.swing.SwingUtilities;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.api.coords.*;
import net.runelite.api.events.*;
import net.runelite.api.gameval.VarbitID;
import net.runelite.client.callback.ClientThread;
import net.runelite.client.eventbus.*;
import okhttp3.*;

/**
 * Test build only: keeps the last seconds of what the client drew around the
 * player, and sends them when the player presses the button in Extras.
 *
 * <p>Inert unless the jar carries a replay key ({@link #KEY_FILE}, never in
 * git): without one nothing is registered, recorded or shown.
 *
 * <p>Rows are plain numbers and the server does all interpretation. Other
 * players are recorded without their names. Of the keyboard only {@link #KEYS}
 * is read, so nothing typed (chat, a bank PIN, a password) can end up in a clip.
 * Everything that touches {@link #rows} runs on the client thread.
 */
@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class ReplayRecorder {
	static final String KEY_FILE = "/io/droptracker/replay-key.txt";
	public static final int BEFORE_MS = 25_000;
	public static final int AFTER_MS = 5_000;
	private static final int SELF_MS = 40;
	private static final int CROWD_MS = 100;
	/** Tiles around the player: actors, then scenery and projectiles. */
	private static final int RANGE = 12;
	private static final int FAR = 24;
	private static final int MAX_ROWS = 80_000;

	/** Row types. The server's converter reads the same numbers. */
	static final int SCENE = 0, SELF = 1, NPC = 2, PLAYER = 3, SPOT = 4, HIT = 5, SHOT = 6, GRAPHIC = 7, OBJECT = 8, ITEM = 9,
		VIEW = 10, CLICK = 11, SOUND = 12, FORM = 13, SCREEN = 14, SAY = 15, FLOORS = 16, TILE = 17, COST = 18;
	/** Whose tile a {@link #TILE} row gives, unless it is an NPC's index. */
	private static final int SELF_TILE = -1, HOVERED = -2, DESTINATION = -3;

	/** Bit n of a view's keys is entry n here. The replay page has the same list. */
	private static final int[] KEYS = {KeyCode.KC_LEFT, KeyCode.KC_RIGHT, KeyCode.KC_UP, KeyCode.KC_DOWN,
		KeyCode.KC_SHIFT, KeyCode.KC_CONTROL, KeyCode.KC_ALT, KeyCode.KC_ESCAPE, KeyCode.KC_F1, KeyCode.KC_F2, KeyCode.KC_F3,
		KeyCode.KC_F4, KeyCode.KC_F5, KeyCode.KC_F6, KeyCode.KC_F7, KeyCode.KC_F8, KeyCode.KC_F9, KeyCode.KC_F10,
		KeyCode.KC_F11, KeyCode.KC_F12};

	private final Client client;
	private final ClientThread clientThread;
	private final EventBus eventBus;
	private final ScheduledExecutorService executor;
	private final OkHttpClient http;
	private final Gson gson;
	private final ReplayMarkers markers;

	/** {@code v} is [type, time, ...]; {@code look} is set for players. */
	@RequiredArgsConstructor
	static final class Row {
		final int[] v;
		final int[] look;
		/** What was on screen, or what an NPC said. */
		ReplayScreen.Part[] parts;
	}

	private String key;
	private final Deque<Row> rows = new ArrayDeque<>();
	/** State older than the buffer that still applies: the scene, and what changed in it. */
	private final Map<String, Row> base = new LinkedHashMap<>();
	private final Map<Player, int[]> looks = new WeakHashMap<>();
	private final Map<Projectile, Integer> shots = new IdentityHashMap<>();
	private Scene scene;
	private int loads, plane;
	private int now, nextSelf, nextCrowd;
	private NPC opponent;
	private int[] lastView;
	private final Map<Integer, Integer> lastTiles = new HashMap<>();
	private Map<String, String> settings;
	/** Map regions of every scene in the buffer, by load: markers are saved by region. */
	final Map<Integer, int[]> regions = new HashMap<>();
	/** The next column to look through for {@link #form}, and what was already looked up. */
	private int column;
	private final Set<Integer> seen = new HashSet<>();
	private long lastPress;
	private ReplayScreen screen;
	private ReplayScreen.Part[] lastParts;

	private int pressedAt = -1;
	private String name;
	private BiConsumer<Boolean, String> done;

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
			eventBus.register(this);
		}
	}

	public void shutDown() {
		if (key != null) {
			eventBus.unregister(this);
			clientThread.invoke(this::clear);
		}
	}

	private void clear() {
		rows.clear();
		base.clear();
		looks.clear();
		shots.clear();
		scene = null;
		opponent = null;
		lastView = null;
		lastTiles.clear();
		regions.clear();
		lastParts = null;
		if (screen != null) {
			screen.clear();
		}
		pressedAt = -1;
	}

	/** Keeps recording for {@link #AFTER_MS}, then sends. The callback runs on the EDT. */
	public void clip(BiConsumer<Boolean, String> callback) {
		clientThread.invoke(() -> {
			Player self = client.getLocalPlayer();
			if (pressedAt >= 0 || rows.isEmpty() || self == null || client.getGameState() != GameState.LOGGED_IN) {
				finish(callback, false, pressedAt >= 0 ? "Already recording a clip" : "Log in first");
				return;
			}
			seen.clear();
			column = 0;
			pressedAt = now;
			name = self.getName();
			done = callback;
		});
	}

	private static void finish(BiConsumer<Boolean, String> callback, boolean ok, String message) {
		SwingUtilities.invokeLater(() -> callback.accept(ok, message));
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
	}

	private void tick() {
		now = (int) (System.nanoTime() / 1_000_000L & Integer.MAX_VALUE);
		if (pressedAt >= 0 && now - pressedAt >= AFTER_MS) {
			send();
		}
		if (markers != null) {
			markers.state(client.getGameState());
		}
		if (!ready()) {
			return;
		}
		view();
		tiles();
		forms();
		if (now < nextSelf && nextSelf - now <= SELF_MS) {
			return;
		}
		nextSelf = now + SELF_MS;
		boolean crowd = now >= nextCrowd || nextCrowd - now > CROWD_MS;
		if (crowd) {
			nextCrowd = now + CROWD_MS;
		}
		if (crowd && screen != null) {
			ReplayScreen.Part[] parts = screen.capture();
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
				p[2] = player.getId();
				actor(p, 3, player);
				p[11] = player.getHealthRatio();
				add(p, look(player));
				spots(player);
			}
		}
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

	/** What the objects that depend on this player's progress (patches, doors, quest scenery) show, a few columns a tick. */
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
	}

	/** NPCs only: what a player says stays theirs. */
	@Subscribe
	public void onOverheadTextChanged(OverheadTextChanged event) {
		if (event.getActor() instanceof NPC && event.getOverheadText() != null && ready()) {
			Row row = new Row(new int[] {SAY, now, index(event.getActor())}, null);
			row.parts = new ReplayScreen.Part[] {new ReplayScreen.Part(new int[0], event.getOverheadText())};
			add(row);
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

	private void item(Tile tile, TileItem item, int quantity) {
		if (ready()) {
			WorldPoint at = tile.getWorldLocation();
			add(new int[] {ITEM, now, at.getX(), at.getY(), at.getPlane(), item.getId(), quantity}, null);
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
		rows.addLast(row);
		int start = (pressedAt >= 0 ? pressedAt : row.v[1]) - BEFORE_MS;
		while (rows.peekFirst().v[1] < start || rows.size() > MAX_ROWS) {
			retire(rows.removeFirst());
		}
	}

	private void retire(Row row) {
		int[] v = row.v;
		if (v[0] == SCENE) {
			Row old = base.get("scene");
			if (old == null || old.v[2] != v[2]) {
				base.clear();
				regions.keySet().removeIf(load -> load < v[2]);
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
		} else if (v[0] == ITEM) {
			String at = "i" + v[2] + "," + v[3] + "," + v[4] + "," + v[5];
			if (v[6] == 0) {
				base.remove(at);
			} else {
				base.put(at, row);
			}
		}
	}

	/** Everything in the buffer, oldest first, with outfits numbered. */
	Map<String, Object> export() {
		Map<IntBuffer, Integer> ids = new LinkedHashMap<>();
		Map<ReplayScreen.Part, Integer> parts = new LinkedHashMap<>();
		int[] shown = new int[0];
		List<int[]> out = new ArrayList<>();
		List<Row> all = new ArrayList<>(base.values());
		all.addAll(rows);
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
		Map<String, Object> clip = new LinkedHashMap<>();
		clip.put("v", 1);
		clip.put("name", name);
		clip.put("revision", client.getRevision());
		clip.put("world", client.getWorld());
		clip.put("pressed", pressedAt);
		clip.put("looks", outfits);
		clip.put("rows", out);
		List<int[]> values = new ArrayList<>();
		List<String> texts = new ArrayList<>();
		for (ReplayScreen.Part part : parts.keySet()) {
			values.add(part.v);
			texts.add(part.text == null ? "" : part.text);
		}
		clip.put("parts", values);
		clip.put("texts", texts);
		clip.put("settings", settings);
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
		Map<String, Object> clip = export();
		BiConsumer<Boolean, String> callback = done;
		pressedAt = -1;
		executor.execute(() -> {
			try {
				ByteArrayOutputStream bytes = new ByteArrayOutputStream();
				try (Writer out = new OutputStreamWriter(new GZIPOutputStream(bytes), StandardCharsets.UTF_8)) {
					gson.toJson(clip, out);
				}
				Request request = new Request.Builder().url(DropTrackerUrls.web("replay-lab"))
					.header("Authorization", "Bearer " + key)
					.post(RequestBody.create(MediaType.parse("application/gzip"), bytes.toByteArray())).build();
				try (Response response = http.newCall(request).execute()) {
					finish(callback, response.isSuccessful(), response.isSuccessful()
						? "Sent (" + bytes.size() / 1024 + " KB). Thank you! The DropTracker team can watch it in a moment."
						: response.code() == 429 ? "A few clips are still waiting. Try again in a minute."
						: "The server refused the clip (" + response.code() + ")");
				}
			} catch (Exception e) {
				log.debug("Replay upload failed", e);
				finish(callback, false, "Could not send the clip: " + e.getMessage());
			}
		});
	}
}
