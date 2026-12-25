package io.droptracker.service;

import static org.junit.Assert.*;

import java.lang.reflect.Proxy;
import java.util.*;
import net.runelite.api.Client;
import org.junit.Test;

public class ReplayRecorderTest {
	private final Client client = (Client) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Client.class},
		(proxy, method, args) -> method.getReturnType() == int.class ? 243 : null);
	private final ReplayRecorder recorder = new ReplayRecorder(client, null, null, null, null, null, null);

	private static int[] at(int type, int time, int... rest) {
		int[] v = new int[rest.length + 2];
		v[0] = type;
		v[1] = time;
		System.arraycopy(rest, 0, v, 2, rest.length);
		return v;
	}

	@SuppressWarnings("unchecked")
	private List<int[]> rows() {
		return (List<int[]>) recorder.export().get("rows");
	}

	/** Committed code must never record: only a build that was given a key does. */
	@Test
	public void inertWithoutAKey() {
		assertNull(getClass().getResource(ReplayRecorder.KEY_FILE));
		recorder.startUp();
		assertFalse(recorder.isAvailable());
		recorder.shutDown();
	}

	@Test
	public void forgetsOldMovementButKeepsWhatStillApplies() {
		recorder.add(at(ReplayRecorder.SCENE, 0, 1, 3200, 3200, 0, 0), null);
		recorder.add(at(ReplayRecorder.OBJECT, 5, 3205, 3205, 0, 99, 10, 0, 99, 0, 0, 0, 0), null);
		recorder.add(at(ReplayRecorder.OBJECT, 6, 3205, 3205, 0, 99, 10, 0, -1, 0, 0, 0, 0), null);
		recorder.add(at(ReplayRecorder.ITEM, 7, 3201, 3201, 0, 526, 1), null);
		recorder.add(at(ReplayRecorder.ITEM, 8, 3201, 3201, 0, 526, 0), null);
		recorder.add(at(ReplayRecorder.SELF, 9), new int[] {1});
		recorder.add(at(ReplayRecorder.SELF, ReplayRecorder.BEFORE_MS + 100), new int[] {1});
		List<int[]> rows = rows();
		assertEquals("scene, the object's latest state, the recent sample", 3, rows.size());
		assertEquals(ReplayRecorder.SCENE, rows.get(0)[0]);
		assertEquals(-1, rows.get(1)[8]);
		assertEquals(ReplayRecorder.BEFORE_MS + 100, rows.get(2)[1]);
	}

	@Test
	public void aNewSceneDropsTheOldOnesChanges() {
		recorder.add(at(ReplayRecorder.SCENE, 0, 1, 3200, 3200, 0, 0), null);
		recorder.add(at(ReplayRecorder.ITEM, 1, 3201, 3201, 0, 526, 1), null);
		recorder.add(at(ReplayRecorder.SCENE, 2, 2, 3300, 3300, 0, 0), null);
		recorder.add(at(ReplayRecorder.SELF, ReplayRecorder.BEFORE_MS + 100), null);
		List<int[]> rows = rows();
		assertEquals(2, rows.size());
		assertEquals(3300, rows.get(0)[3]);
	}

	@Test
	public void outfitsAreSentOnce() {
		recorder.add(at(ReplayRecorder.SELF, 1), new int[] {1, 2});
		recorder.add(at(ReplayRecorder.SELF, 2), new int[] {3, 4});
		recorder.add(at(ReplayRecorder.SELF, 3), new int[] {1, 2});
		List<int[]> rows = rows();
		assertEquals(0, rows.get(0)[2]);
		assertEquals(1, rows.get(1)[2]);
		assertEquals(0, rows.get(2)[2]);
		assertEquals(2, ((List<?>) recorder.export().get("looks")).size());
	}
}
