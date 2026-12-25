package io.droptracker.service;

import static org.junit.Assert.*;

import java.util.*;
import java.util.stream.*;
import net.runelite.api.*;
import net.runelite.api.Point;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.*;
import org.junit.Test;

/** What may and may not leave the player's screen. */
public class ReplayScreenTest {
	private final Map<String, Object> client = new HashMap<>();
	private final ReplayScreen screen = new ReplayScreen(ReplayCaptureTest.fake(Client.class, client));

	private static Widget widget(int group, int type, Map<String, Object> more) {
		Map<String, Object> a = new HashMap<>(Map.of("getId", group << 16, "getType", type, "getCanvasLocation", new Point(10, 10),
			"getWidth", 100, "getHeight", 20, "getSpriteId", -1));
		a.putAll(more);
		return ReplayCaptureTest.fake(Widget.class, a);
	}

	private List<String> show(int group, String... texts) {
		Widget[] lines = Arrays.stream(texts).map(t -> widget(group, WidgetType.TEXT, Map.of("getText", t))).toArray(Widget[]::new);
		client.put("getWidgetRoots", new Widget[] {widget(group, WidgetType.LAYER, Map.of("getDynamicChildren", lines))});
		return Arrays.stream(screen.capture()).map(p -> p.text).collect(Collectors.toList());
	}

	private void world() {
		Map<String, Object> me = new HashMap<>(Map.of("getName", "Me"));
		Player self = ReplayCaptureTest.fake(Player.class, me);
		Player other = ReplayCaptureTest.fake(Player.class, Map.of("getName", "Iron\u00a0Bob"));
		Player ore = ReplayCaptureTest.fake(Player.class, Map.of("getName", "Ore"));
		me.put("getWorldView", ReplayCaptureTest.fake(WorldView.class, Map.of("players", ReplayCaptureTest.indexed(self, other, ore))));
		client.put("getLocalPlayer", self);
		client.put("getCanvasWidth", 800);
		client.put("getCanvasHeight", 600);
	}

	@Test
	public void keepsTheGamesWordsAndNobodyElses() {
		world();
		ChatMessage kc = new ChatMessage();
		kc.setType(ChatMessageType.GAMEMESSAGE);
		kc.setMessage("Your Zulrah kill count is: <col=ff0000>50</col>.");
		screen.heard(kc);
		ChatMessage said = new ChatMessage();
		said.setType(ChatMessageType.PUBLICCHAT);
		said.setMessage("my password is hunter2");
		screen.heard(said);
		assertEquals(List.of("[12:30] Your Zulrah kill count is: <col=ff0000>50</col>.", "\u2026", "\u2026", "\u2026", "All"),
			show(InterfaceID.CHATBOX, "[12:30] Your Zulrah kill count is: <col=ff0000>50</col>.", "my password is hunter2", "Me: typing*",
				"1234", "All"));
		assertEquals("typed amounts and private messages too", List.of("\u2026"), show(InterfaceID.PM_CHAT, "From Iron Bob: 99"));
	}

	@Test
	public void readsOnlyKnownPanels() {
		world();
		assertEquals(List.of("Prayer 99", "43"), show(InterfaceID.STATS, "Prayer 99", "43"));
		assertEquals(List.of("\u2026", "43"), show(InterfaceID.FRIENDS, "Alice", "43"));
		assertEquals(List.of("\u2026", "Tab 1"), show(InterfaceID.BANKMAIN, "Showing items: <col=ff0000>secret", "Tab 1"));
		assertEquals("a neighbour loses the name", List.of("Player, level 90"), show(InterfaceID.HPBAR_HUD, "Iron Bob, level 90"));
		assertEquals("whole words only", List.of("Coal Ores"), show(InterfaceID.INVENTORY, "Coal Ores"));
	}

	@Test
	public void menusDoNotNamePeople() {
		world();
		show(InterfaceID.STATS);
		client.put("isMenuOpen", true);
		Widget friend = widget(InterfaceID.FRIENDS, WidgetType.TEXT, Map.of());
		client.put("getMenu", ReplayCaptureTest.fake(Menu.class, Map.of("getMenuEntries", new MenuEntry[] {
			ReplayCaptureTest.fake(MenuEntry.class, Map.of("getOption", "Lookup", "getTarget", "Alice", "getType", MenuAction.RUNELITE)),
			ReplayCaptureTest.fake(MenuEntry.class, Map.of("getOption", "Message", "getTarget", "Alice", "getWidget", friend, "getType", MenuAction.CC_OP)),
			ReplayCaptureTest.fake(MenuEntry.class, Map.of("getOption", "Follow", "getTarget", "Iron\u00a0Bob", "getType", MenuAction.PLAYER_THIRD_OPTION)),
			ReplayCaptureTest.fake(MenuEntry.class, Map.of("getOption", "Attack", "getTarget", "Zulrah", "getType", MenuAction.NPC_SECOND_OPTION))})));
		assertEquals("Attack Zulrah\nFollow Player\nMessage\nLookup", screen.capture()[0].text);
	}

	@Test
	public void nothingWhileThePinIsOpen() {
		world();
		client.put("getWidget", widget(InterfaceID.BANKPIN_KEYPAD, WidgetType.LAYER, Map.of()));
		assertTrue(show(InterfaceID.STATS, "99").isEmpty());
	}

	@Test
	public void hiddenAndClippedPartsAreLeftOut() {
		world();
		Widget item = widget(InterfaceID.INVENTORY, WidgetType.GRAPHIC, Map.of("getItemId", 4151));
		Widget gone = widget(InterfaceID.INVENTORY, WidgetType.GRAPHIC, Map.of("isSelfHidden", true));
		Widget scrolled = widget(InterfaceID.INVENTORY, WidgetType.GRAPHIC, Map.of("getCanvasLocation", new Point(10, 400)));
		client.put("getWidgetRoots", new Widget[] {widget(InterfaceID.INVENTORY, WidgetType.LAYER, Map.of("getStaticChildren",
			new Widget[] {item, gone, scrolled}))});
		ReplayScreen.Part[] parts = screen.capture();
		assertEquals(1, parts.length);
		assertEquals(4151, parts[0].v[10]);
		assertSame("an unchanged part is the same object", parts[0], screen.capture()[0]);
	}
}
