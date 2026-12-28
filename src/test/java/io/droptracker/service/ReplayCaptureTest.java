package io.droptracker.service;

import static org.junit.Assert.*;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import io.droptracker.models.submissions.SubmissionType;
import java.io.*;
import java.lang.reflect.Proxy;
import java.nio.file.*;
import java.util.*;
import java.util.zip.GZIPOutputStream;
import net.runelite.api.*;
import net.runelite.api.coords.*;
import net.runelite.api.events.*;
import org.junit.Test;

/** Drives the capture against a made-up fight, and checks the rows the server's converter relies on. */
public class ReplayCaptureTest {
	/** An API object that answers from a map; everything else is 0, false or null. */
	@SuppressWarnings("unchecked")
	static <T> T fake(Class<T> type, Map<String, Object> answers) {
		return (T) Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type}, (proxy, method, args) -> {
			if (method.getName().equals("equals")) {
				return proxy == args[0];
			}
			if (method.getName().equals("hashCode")) {
				return System.identityHashCode(proxy);
			}
			Object value = answers.get(method.getName());
			Class<?> r = method.getReturnType();
			return value != null || !r.isPrimitive() || r == void.class ? value
				: r == boolean.class ? (Object) false : r == long.class ? (Object) 0L : r == double.class ? (Object) 0.0 : r == float.class ? (Object) 0f : r == short.class ? (Object) (short) 0 : (Object) 0;
		});
	}

	@Test
	public void recordsAFight() throws Exception {
		int baseX = 3080, baseY = 9870; // Edgeville dungeon
		Map<String, Object> viewA = new HashMap<>(), selfA = new HashMap<>(), npcA = new HashMap<>(), clientA = new HashMap<>();
		WorldView view = fake(WorldView.class, viewA);
		Player self = fake(Player.class, selfA);
		NPC npc = fake(NPC.class, npcA);
		Client client = fake(Client.class, clientA);
		int[] slots = new int[12];
		Arrays.fill(slots, 0);
		slots[4] = 256 + 18;
		slots[5] = 256 + 26;
		slots[7] = 256 + 36;
		slots[8] = 256;
		slots[9] = 256 + 33;
		slots[10] = 256 + 42;
		slots[11] = 256 + 10;
		slots[3] = PlayerComposition.ITEM_OFFSET + 4151;
		viewA.put("getBaseX", baseX);
		viewA.put("getBaseY", baseY);
		viewA.put("getScene", fake(Scene.class, Map.of()));
		viewA.put("npcs", indexed(npc));
		viewA.put("players", indexed(self));
		viewA.put("getGraphicsObjects", fake(net.runelite.api.Deque.class, Map.of("iterator", Collections.emptyIterator())));
		selfA.putAll(Map.of("getWorldView", view, "getWorldLocation", new WorldPoint(baseX + 20, baseY + 20, 0),
			"getLocalLocation", new LocalPoint(20 * 128 + 64, 20 * 128 + 64), "getAnimation", 1658, "getPoseAnimation", 808,
			"getIdlePoseAnimation", 808, "getHealthRatio", 20, "getSkullIcon", -1, "getName", "Tester", "getId", 7));
		selfA.put("getInteracting", npc);
		selfA.put("getOverheadIcon", HeadIcon.MELEE);
		selfA.put("getPlayerComposition", fake(PlayerComposition.class, Map.of("getEquipmentIds", slots, "getColors", new int[5],
			"getTransformedNpcId", -1)));
		npcA.putAll(Map.of("getWorldView", view, "getWorldLocation", new WorldPoint(baseX + 22, baseY + 20, 0),
			"getLocalLocation", new LocalPoint(22 * 128 + 64, 20 * 128 + 64), "getAnimation", -1, "getPoseAnimation", 4650,
			"getIdlePoseAnimation", 4650, "getHealthRatio", 15, "getHealthScale", 30, "getIndex", 4321));
		npcA.put("getInteracting", self);
		npcA.put("getCurrentOrientation", 512);
		npcA.put("getTransformedComposition", fake(NPCComposition.class, Map.of("getId", 2098)));
		clientA.putAll(Map.of("getLocalPlayer", self, "getGameState", GameState.LOGGED_IN, "getRevision", 243,
			"getBoostedSkillLevel", 70, "getRealSkillLevel", 99));

		Map<String, Object> cannon = new HashMap<>(Map.of("getId", 6, "getConfig", 10, "getHash", 77L, "getSceneMinLocation", new Point(0, 0)));
		TileItem bones = fake(TileItem.class, Map.of("getId", 526, "getQuantity", 1)), more = fake(TileItem.class, Map.of("getId", 526, "getQuantity", 2));
		Tile tile = fake(Tile.class, Map.of("getGameObjects", new GameObject[] {fake(GameObject.class, Map.of("getId", 500)), null},
			"getGroundItems", List.of(bones, more), "getWorldLocation", new WorldPoint(baseX, baseY, 0)));
		Tile armed = fake(Tile.class, Map.of("getGameObjects", new GameObject[] {fake(GameObject.class, cannon)}));
		viewA.put("getMapRegions", new int[] {9776});
		viewA.put("getScene", fake(Scene.class, Map.of("getTiles", new Tile[][][] {{{tile, armed}}})));
		clientA.put("getObjectDefinition", fake(ObjectComposition.class, Map.of("getImpostorIds", new int[] {600, 601},
			"getImpostor", fake(ObjectComposition.class, Map.of("getId", 601)))));
		clientA.putAll(Map.of("getCameraFpX", 20 * 128 + 64.5f, "getCameraFpY", 12 * 128f, "getCameraFpZ", -900f,
			"getCameraPitch", 2400, "getCameraYaw", 0, "getScale", 700, "getCanvasWidth", 1000, "getCanvasHeight", 600,
			"getViewportWidth", 1000, "getViewportHeight", 600));
		clientA.put("getTextureProvider", fake(TextureProvider.class, Map.of("getBrightness", 0.8)));
		clientA.put("getMinimapZoom", 4.0);
		clientA.put("getPreferences", fake(Preferences.class, Map.of("getSoundEffectVolume", 100, "getAreaSoundEffectVolume", 60)));

		// The clock is real, so this is a short clip: the end is forced rather than waited for.
		ReplayRecorder recorder = new ReplayRecorder(client, null, null, null, null, null, null,
			fake(DropTrackerConfig.class, Map.of("videoBefore", 15, "videoAfter", 5, "videoEvents", "PVP_KILL,BOSS_KILL",
				"videoWholeKill", true, "videoWholeBoss", true, "videoLengths", "PET=15:9")), null, null, null);
		for (int i = 0; i < 30; i++) {
			selfA.put("getAnimationFrame", i % 8);
			npcA.put("getLocalLocation", new LocalPoint((22 * 128) + 64 + i * 4, 20 * 128 + 64));
			recorder.onClientTick(new ClientTick());
			clientA.put("getMouseCanvasPosition", new Point(300 + i * 5, 200));
			clientA.put("getMouseLastPressedMillis", i < 12 ? 1000L : 2000L);
			if (i == 12) {
				MenuEntry entry = fake(MenuEntry.class, Map.of("getType", MenuAction.NPC_SECOND_OPTION));
				recorder.onMenuOptionClicked(new MenuOptionClicked(entry));
				SoundEffectPlayed swing = new SoundEffectPlayed(self);
				swing.setSoundId(2720);
				recorder.onSoundEffectPlayed(swing);
				AreaSoundEffectPlayed far = new AreaSoundEffectPlayed(npc);
				far.setSoundId(511);
				far.setSceneX(22);
				far.setSceneY(20);
				far.setRange(5);
				far.setDelay(10);
				recorder.onAreaSoundEffectPlayed(far);
			}
			if (i == 6 || i == 15) {
				cannon.put("getRenderable", fake(DynamicObject.class, Map.of("getAnimFrame", 3, "getAnimation",
					fake(Animation.class, Map.of("getId", 500 + i)))));
			}
			if (i == 20) {
				recorder.onItemDespawned(new ItemDespawned(tile, bones));
			}
			if (i == 9) {
				recorder.onOverheadTextChanged(new OverheadTextChanged(npc, "Brrr"));
				recorder.onOverheadTextChanged(new OverheadTextChanged(self, "hi"));
				recorder.onOverheadTextChanged(new OverheadTextChanged(fake(Player.class, Map.of("getId", 8)), "hello"));
			}
			if (i == 10) {
				HitsplatApplied hit = new HitsplatApplied();
				hit.setActor(npc);
				hit.setHitsplat(fake(Hitsplat.class, Map.of("getHitsplatType", 16, "getAmount", 23)));
				recorder.onHitsplatApplied(hit);
			}
			Thread.sleep(41);
		}
		Map<String, Object> clip = recorder.export();
		@SuppressWarnings("unchecked")
		List<int[]> rows = (List<int[]>) clip.get("rows");

		int[] scene = rows.get(0), me = first(rows, ReplayRecorder.SELF), it = first(rows, ReplayRecorder.NPC);
		assertEquals(ReplayRecorder.SCENE, scene[0]);
		assertArrayEquals(new int[] {1, baseX, baseY, 0, 0}, Arrays.copyOfRange(scene, 2, 7));
		assertEquals((baseX + 20) * 128 + 64, me[2]);
		assertEquals(1658, me[5]);
		assertEquals(70, me[10]);
		assertEquals(HeadIcon.MELEE.ordinal(), me[12]);
		assertEquals("the opponent is named by index", 4321, me[15]);
		assertEquals("outfit number is last", 0, me[me.length - 1]);
		assertEquals(4321, it[2]);
		assertEquals(2098, it[3]);
		assertEquals(4650, it[9]);
		assertEquals(15, it[12]);
		assertArrayEquals(new int[] {1, 4321, 16, 23}, Arrays.copyOfRange(first(rows, ReplayRecorder.HIT), 2, 6));
		assertTrue(rows.stream().filter(r -> r[0] == ReplayRecorder.SELF).count() >= 25);

		assertEquals("only NPCs are quoted, never players", List.of(4321),
			rows.stream().filter(r -> r[0] == ReplayRecorder.SAY).map(r -> r[2]).collect(java.util.stream.Collectors.toList()));
		assertTrue(String.valueOf(clip.get("own")), ((Map<?, ?>) clip.get("own")).isEmpty());

		int[] eye = first(rows, ReplayRecorder.VIEW);
		assertEquals(((baseX + 20) * 128 + 64) * 16 + 8, eye[2]);
		assertEquals(-900 * 16, eye[4]);
		assertArrayEquals(new int[] {2400, 0, 700}, Arrays.copyOfRange(eye, 5, 8));
		assertEquals("a press and release between ticks shows once", 1,
			rows.stream().filter(r -> r[0] == ReplayRecorder.VIEW && r[10] != 0).count());
		assertEquals("the red cross", 2, first(rows, ReplayRecorder.CLICK)[4]);
		assertArrayEquals(new int[] {2720, 0, 100, -1, -1, 0}, Arrays.copyOfRange(first(rows, ReplayRecorder.SOUND), 2, 8));
		assertArrayEquals("the player's own tile", new int[] {-1, baseX + 20, baseY + 20}, Arrays.copyOfRange(first(rows, ReplayRecorder.TILE), 2, 5));
		assertEquals("a tile is written when it changes", 4, rows.stream().filter(r -> r[0] == ReplayRecorder.TILE).count());
		assertArrayEquals(new int[] {500, 601}, Arrays.copyOfRange(first(rows, ReplayRecorder.FORM), 2, 4));

		assertArrayEquals("every stack of an item on a tile counts", new int[] {baseX, baseY, 0, 526, 3}, Arrays.copyOfRange(first(rows, ReplayRecorder.ITEM), 2, 7));
		assertEquals("one stack gone leaves the other", 2, rows.stream().filter(r -> r[0] == ReplayRecorder.ITEM).reduce((a, b) -> b).get()[6]);
		assertArrayEquals("an object's animation is written when it changes", new int[][] {{baseX, baseY, 0, 6, 10, 506, 3}, {baseX, baseY, 0, 6, 10, 515, 3}},
			rows.stream().filter(r -> r[0] == ReplayRecorder.MOVE).map(r -> Arrays.copyOfRange(r, 2, 9)).toArray());

		viewA.put("getMapRegions", new int[] {11318});
		viewA.put("getScene", fake(Scene.class, Map.of()));
		Thread.sleep(41);
		recorder.onClientTick(new ClientTick());
		assertEquals("markers from before a teleport are still in the clip", Set.of(9776, 11318),
			recorder.regions.values().stream().flatMap(r -> Arrays.stream(r).boxed()).collect(java.util.stream.Collectors.toSet()));

		recorder.join(SubmissionType.DROP, "Drop: Vial", "g1", 0);
		assertEquals("nothing is clipped while clips are off", -1, recorder.export().get("pressed"));
		recorder.recording = true;
		recorder.join(SubmissionType.DROP, "Drop: Vial", "g1", 0);
		int pressed = (int) recorder.export().get("pressed"), ends = (int) recorder.export().get("after");
		Thread.sleep(41);
		recorder.onClientTick(new ClientTick());
		recorder.join(SubmissionType.PET, "Pet: Smolcano", "g2", 0);
		assertEquals("a second moment joins the clip", pressed, recorder.export().get("pressed"));
		assertTrue("and gets its own seconds after", (int) recorder.export().get("after") > ends);
		List<?> moments = (List<?>) recorder.export().get("moments");
		assertEquals(2, moments.size());
		assertArrayEquals(new Object[] {"DROP", "Drop: Vial", "g1", 0}, (Object[]) moments.get(0));
		assertTrue("only what was recorded is claimed", (int) recorder.export().get("before") < 5_000);

		// A kill: hit them, then they die.
		Player victim = fake(Player.class, Map.of("getName", "Victim", "getId", 9)), stranger = fake(Player.class, Map.of("getId", 10));
		HitsplatApplied hit = new HitsplatApplied();
		hit.setActor(victim);
		hit.setHitsplat(fake(Hitsplat.class, Map.of("getAmount", 40)));
		recorder.onHitsplatApplied(hit);
		recorder.onActorDeath(new ActorDeath(victim));
		hit.setHitsplat(fake(Hitsplat.class, Map.of("getAmount", 40, "isMine", true)));
		recorder.onHitsplatApplied(hit);
		recorder.onActorDeath(new ActorDeath(stranger));
		assertEquals("someone else's kill, and someone else's death", 2, ((List<?>) recorder.export().get("moments")).size());
		recorder.onActorDeath(new ActorDeath(victim));
		moments = (List<?>) recorder.export().get("moments");
		assertEquals(3, moments.size());
		assertArrayEquals("without their name", new Object[] {"PVP_KILL", "PvP Kill", ""}, Arrays.copyOf((Object[]) moments.get(2), 3));

		// How far back a clip goes: as far as it is asked to, unless that is too long.
		recorder.join(SubmissionType.KILL_TIME, "Personal Best", "g3", 120_000);
		assertEquals(120_000, recorder.before, 1000);
		recorder.join(SubmissionType.KILL_TIME, "Personal Best", "g4", 3_600_000);
		assertEquals("an hour does not fit", 120_000, recorder.before, 1000);

		// A boss without a kill time: back to the first hit on it, however its count is announced.
		recorder.moments().clear();
		NPC boss = fake(NPC.class, Map.of("getCombatLevel", 1001, "getName", "Nex"));
		hit.setActor(boss);
		recorder.onHitsplatApplied(hit);
		ChatMessage line = new ChatMessage();
		line.setType(ChatMessageType.SPAM);
		line.setMessage("Your Nex kill count is: <col=ff0000>8,391</col>.");
		recorder.onChatMessage(line);
		Thread.sleep(750);
		recorder.onClientTick(new ClientTick());
		assertArrayEquals(new Object[] {"BOSS_KILL", "Boss Kill: Nex", ""}, Arrays.copyOf(recorder.moments().get(0), 3));

		// The player's own recording: a pause leaves no gap, keeps what changed in the world, and nothing else.
		recorder.begin();
		recorder.onClientTick(new ClientTick());
		assertEquals(ReplayRecorder.Status.RECORDING, recorder.status());
		recorder.hold();
		recorder.onClientTick(new ClientTick());
		assertEquals(ReplayRecorder.Status.PAUSED, recorder.status());
		int size = rows(recorder).size(), last = rows(recorder).get(size - 1)[1];
		Thread.sleep(300);
		recorder.onHitsplatApplied(hit);
		recorder.onItemDespawned(new ItemDespawned(tile, bones));
		recorder.join(SubmissionType.PET, "Pet: Smolcano", "g5", 0);
		recorder.onClientTick(new ClientTick());
		assertEquals("only the item", size + 1, rows(recorder).size());
		assertEquals("no moment while paused", 1, recorder.moments().size());
		recorder.hold();
		recorder.onClientTick(new ClientTick());
		Thread.sleep(45);
		recorder.onClientTick(new ClientTick());
		List<int[]> after = rows(recorder);
		assertTrue("it goes on", after.size() > size + 1);
		assertTrue("the pause is cut out", after.get(after.size() - 1)[1] - last < 200);

		// Kept for feeding the converter by hand.
		clip.put("pressed", rows.get(rows.size() - 1)[1]);
		Path out = Paths.get("build", "replay-capture-test.json.gz");
		Files.createDirectories(out.getParent());
		try (Writer w = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(out)))) {
			new Gson().toJson(clip, w);
		}
	}

	@SuppressWarnings("unchecked")
	private static List<int[]> rows(ReplayRecorder recorder) {
		return (List<int[]>) recorder.export().get("rows");
	}

	static IndexedObjectSet<?> indexed(Object... all) {
		return fake(IndexedObjectSet.class, new HashMap<String, Object>() {
			@Override
			public Object get(Object name) {
				return "iterator".equals(name) ? Arrays.asList(all).iterator() : null;
			}
		});
	}

	private static int[] first(List<int[]> rows, int type) {
		return rows.stream().filter(r -> r[0] == type).findFirst().orElseThrow(AssertionError::new);
	}
}
