package io.droptracker.service;

import static org.junit.Assert.*;

import io.droptracker.DropTrackerConfig;
import io.droptracker.models.CustomWebhookBody;
import io.droptracker.models.submissions.SubmissionType;
import java.lang.reflect.Proxy;
import java.util.*;
import net.runelite.api.Client;
import org.junit.Test;

public class ReplayRecorderTest {
	private final Client client = (Client) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] {Client.class},
		(proxy, method, args) -> method.getReturnType() == int.class ? 243 : null);
	private final ReplayRecorder recorder = new ReplayRecorder(client, null, null, null, null, null, null, null, null, null, null);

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

	/** Without both settings nothing is registered, which would fail here: there is no event bus. */
	@Test
	public void recordsOnlyWithClipsAndTheApiOn() {
		for (boolean clips : new boolean[] {false, true}) {
			DropTrackerConfig config = (DropTrackerConfig) Proxy.newProxyInstance(getClass().getClassLoader(),
				new Class<?>[] {DropTrackerConfig.class}, (proxy, method, args) ->
					method.getName().equals("videoCapture") ? clips : method.getName().equals("useApi") && !clips);
			ReplayRecorder off = new ReplayRecorder(client, null, null, null, null, null, null, config, null, null, null);
			off.startUp();
			assertFalse(off.recording);
			assertEquals(ReplayRecorder.Status.OFF, off.status());
			off.shutDown();
		}
	}

	@Test
	public void forgetsOldMovementButKeepsWhatStillApplies() {
		recorder.add(at(ReplayRecorder.SCENE, 0, 1, 3200, 3200, 0, 0), null);
		recorder.add(at(ReplayRecorder.OBJECT, 5, 3205, 3205, 0, 99, 10, 0, 99, 0, 0, 0, 0), null);
		recorder.add(at(ReplayRecorder.OBJECT, 6, 3205, 3205, 0, 99, 10, 0, -1, 0, 0, 0, 0), null);
		recorder.add(at(ReplayRecorder.ITEM, 7, 3201, 3201, 0, 526, 1), null);
		recorder.add(at(ReplayRecorder.ITEM, 8, 3201, 3201, 0, 526, 0), null);
		recorder.add(at(ReplayRecorder.SELF, 9), new int[] {1});
		recorder.add(at(ReplayRecorder.SELF, 15_000 + 100), new int[] {1});
		List<int[]> rows = rows();
		assertEquals("scene, the object's latest state, the recent sample", 3, rows.size());
		assertEquals(ReplayRecorder.SCENE, rows.get(0)[0]);
		assertEquals(-1, rows.get(1)[8]);
		assertEquals(15_000 + 100, rows.get(2)[1]);
	}

	@Test
	public void aNewSceneDropsTheOldOnesChanges() {
		recorder.add(at(ReplayRecorder.SCENE, 0, 1, 3200, 3200, 0, 0), null);
		recorder.add(at(ReplayRecorder.ITEM, 1, 3201, 3201, 0, 526, 1), null);
		recorder.add(at(ReplayRecorder.SCENE, 2, 2, 3300, 3300, 0, 0), null);
		recorder.add(at(ReplayRecorder.SELF, 15_000 + 100), null);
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

	@Test
	public void aClipIsNamedAfterTheBestDrop() {
		CustomWebhookBody body = new CustomWebhookBody();
		for (String[] drop : new String[][] {{"Bones", "80", "1", "a"}, {"Coins", "1", "9000", "b"}, {"Rune arrow", "60", "100", "c"}}) {
			CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
			embed.addField("guid", drop[3], true);
			embed.addField("item", drop[0], true);
			embed.addField("value", drop[1], true);
			embed.addField("quantity", drop[2], true);
			embed.addField("source", "Goblin", true);
			body.getEmbeds().add(embed);
		}
		assertArrayEquals(new String[] {"Drop: Coins", "b"}, ReplayRecorder.about(SubmissionType.DROP, body));
	}

	@Test
	public void aKillersNameIsNeverUsed() {
		CustomWebhookBody body = new CustomWebhookBody();
		CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
		embed.addField("guid", "g", true);
		embed.addField("source", "Some player", true);
		body.getEmbeds().add(embed);
		assertArrayEquals(new String[] {"Death", "g"}, ReplayRecorder.about(SubmissionType.DEATH, body));
	}

	private static CustomWebhookBody lines(String... lines) {
		CustomWebhookBody body = new CustomWebhookBody();
		CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
		for (int i = 0; i < lines.length; i++) {
			embed.addField("chat_line_" + (i + 1), new com.google.gson.Gson().toJson(Map.of("m", lines[i])), true);
		}
		body.getEmbeds().add(embed);
		return body;
	}

	@Test
	public void knowsHowLongABestTook() {
		assertEquals((62 + 5) * 1000, ReplayRecorder.took(lines("Your Zulrah kill count is: 50.",
			"Fight duration: <col=ff0000>1:02.40</col> (new personal best).")));
		assertEquals((3600 + 5) * 1000, ReplayRecorder.took(lines("Team size: 3 players Duration: 1:00:00 (new personal best)")));
		assertEquals("the best of several", (372 + 5) * 1000, ReplayRecorder.took(
			lines("Floor 5 time: 2:49.80. Personal best: 2:38.40\nOverall time: 6:12.60 (new personal best)")));
		assertEquals("not a best", 0, ReplayRecorder.took(lines("Fight duration: 1:02. Personal best: 0:58")));
	}

	@Test
	public void readsBossKills() {
		assertEquals("Nex", ReplayRecorder.boss("Your Nex kill count is: 8,391."));
		assertEquals("Theatre of Blood", ReplayRecorder.boss("Your completed Theatre of Blood count is: 12."));
		assertEquals("Barrows", ReplayRecorder.boss("Your Barrows chest count is: 5."));
		assertEquals("Corrupted Gauntlet", ReplayRecorder.boss("Your Corrupted Gauntlet completion count is: 7."));
		assertNull(ReplayRecorder.boss("Your Ape Atoll Agility lap count is: 7."));
		assertNull(ReplayRecorder.boss("Your Herbiboar harvest count is: 7."));
		assertEquals((184 + 5) * 1000, ReplayRecorder.time("Fight duration: 3:04.20. Personal best: 0:59.40"));
		assertEquals(0, ReplayRecorder.time("Overall time target time: 3:04"));
		assertEquals(0, ReplayRecorder.time("Your Nex kill count is: 8,391."));
	}

	@Test
	public void everyMomentHasItsOwnLength() {
		io.droptracker.DropTrackerConfig config = ReplayCaptureTest.fake(io.droptracker.DropTrackerConfig.class,
			Map.of("videoBefore", 20, "videoAfter", 5, "videoLengths", "DROP=10:3,EXPERIENCE_MILESTONE=99:99"));
		assertArrayEquals(new int[] {10, 3}, ReplayRecorder.length(config, SubmissionType.DROP));
		assertArrayEquals("no more than a clip holds", new int[] {45, 15}, ReplayRecorder.length(config, SubmissionType.EXPERIENCE_MILESTONE));
		assertArrayEquals("or the usual one", new int[] {20, 5}, ReplayRecorder.length(config, SubmissionType.PET));
	}

	@Test
	public void aClipLeavesTheLongerBufferAlone() {
		recorder.add(at(ReplayRecorder.SCENE, 0, 1, 3200, 3200, 0, 0), null);
		recorder.add(at(ReplayRecorder.SELF, 100), new int[] {1});
		recorder.add(at(ReplayRecorder.SELF, 9_000), new int[] {1});
		recorder.before = -9_000; // As if pressed at 0 with the clip starting at 9 s, less the -1 of an idle recorder.
		assertEquals("scene and the last sample", 2, rows().size());
		recorder.before = 15_000;
		assertEquals(3, rows().size());
	}
}
