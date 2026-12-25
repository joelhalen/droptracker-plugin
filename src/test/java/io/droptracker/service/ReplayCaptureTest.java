package io.droptracker.service;

import static org.junit.Assert.*;

import com.google.gson.Gson;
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
	private static <T> T fake(Class<T> type, Map<String, Object> answers) {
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
				: r == boolean.class ? (Object) false : r == long.class ? (Object) 0L : r == short.class ? (Object) (short) 0 : (Object) 0;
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

		// The clock is real, so this is a short clip: the end is forced rather than waited for.
		ReplayRecorder recorder = new ReplayRecorder(client, null, null, null, null, null);
		for (int i = 0; i < 30; i++) {
			selfA.put("getAnimationFrame", i % 8);
			npcA.put("getLocalLocation", new LocalPoint((22 * 128) + 64 + i * 4, 20 * 128 + 64));
			recorder.onClientTick(new ClientTick());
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

		// Kept for feeding the converter by hand.
		clip.put("pressed", rows.get(rows.size() - 1)[1]);
		Path out = Paths.get("build", "replay-capture-test.json.gz");
		Files.createDirectories(out.getParent());
		try (Writer w = new OutputStreamWriter(new GZIPOutputStream(Files.newOutputStream(out)))) {
			new Gson().toJson(clip, w);
		}
	}

	private static IndexedObjectSet<?> indexed(Object... all) {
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
