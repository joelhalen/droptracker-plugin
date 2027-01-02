package io.droptracker.service;

import static org.junit.Assert.*;

import io.droptracker.models.PrivacyMode;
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
	private PrivacyMode mode = PrivacyMode.NONE;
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
		return Arrays.stream(screen.capture(mode)).map(p -> p.text).collect(Collectors.toList());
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
		assertEquals("Attack Zulrah\nFollow Player\nMessage\nLookup", screen.capture(mode)[0].text);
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
		ReplayScreen.Part[] parts = screen.capture(mode);
		assertEquals(1, parts.length);
		assertEquals(4151, parts[0].v[10]);
		assertSame("an unchanged part is the same object", parts[0], screen.capture(mode)[0]);
	}

	/** Plugins with a popup of their own hide the game's (suggestion #329). */
	@Test
	public void thePopupIsKeptWithItsWordsEvenWhenAPluginHidesIt() {
		world();
		Widget words = widget(InterfaceID.NOTIFICATION_DISPLAY, WidgetType.TEXT, Map.of("getId", InterfaceID.NotificationDisplay.MAIN_TEXT,
			"getText", "New item:<br><br><col=ffffff>Zamorakian spear</col>", "isSelfHidden", true));
		for (boolean closed : new boolean[] {false, true}) {
			client.put("getWidgetRoots", new Widget[] {widget(InterfaceID.NOTIFICATION_DISPLAY, WidgetType.LAYER, Map.of(
				"getId", InterfaceID.NotificationDisplay.CONTENT, "isSelfHidden", closed, "getStaticChildren", new Widget[] {words}))});
			ReplayScreen.Part[] parts = screen.capture(mode);
			assertEquals("closed by the game: " + closed, closed ? 0 : 1, parts.length);
			if (!closed) {
				assertEquals("New item:<br><br><col=ffffff>Zamorakian spear</col>", parts[0].text);
				assertNull(parts[0].own);
			}
		}
	}

	private String own(int id, String text) {
		client.put("getWidgetRoots", new Widget[] {widget(0, WidgetType.TEXT, Map.of("getId", id, "getText", text))});
		ReplayScreen.Part[] parts = screen.capture(mode);
		return parts.length == 0 ? "hidden" : parts[0].own;
	}

	/** The only place other people's names may go, and never what anyone says or types. */
	@Test
	public void keepsNamesApartForTheOwnClanAndDropsChat() {
		world();
		assertNull("chat", own(InterfaceID.Chatbox.LINE0, "Iron Bob: hi"));
		assertNull("private messages", own(InterfaceID.PmChat.PM1, "From Iron Bob: 99"));
		ChatMessage kill = new ChatMessage();
		kill.setType(ChatMessageType.GAMEMESSAGE);
		kill.setMessage("You have defeated Iron Bob!");
		screen.heard(kill);
		assertEquals("the game's own line keeps the name", "You have defeated Iron Bob!",
			own(InterfaceID.Chatbox.LINE0, "You have defeated Iron Bob!"));
		assertEquals("Iron Bob, level 90", own(InterfaceID.HPBAR_HUD << 16, "Iron Bob, level 90"));
		assertNull("the same for everyone", own(InterfaceID.STATS << 16, "99"));
		assertNull("chat input", own(InterfaceID.Chatbox.INPUT, "Me: hunter2*"));
		assertNull("an amount or a name asked for", own(InterfaceID.Chatbox.MES_TEXT2, "hunter2*"));
		assertNull("the bank's search", own(InterfaceID.BANKMAIN << 16, "Showing items: hunter2"));
	}

	@Test
	public void hidesWhatScreenshotsHide() {
		world();
		int[] ids = {InterfaceID.PmChat.CONTAINER, InterfaceID.Chatbox.CHATDISPLAY, InterfaceID.Chatbox.UNIVERSE};
		for (PrivacyMode m : PrivacyMode.values()) {
			mode = m;
			StringBuilder seen = new StringBuilder();
			for (int id : ids) {
				seen.append("hidden".equals(own(id, "words")) ? 0 : 1);
			}
			// The stand-in client has one answer for every widget, so split chat reads as on.
			client.put("getWidget", widget(0, WidgetType.LAYER, Map.of("isHidden", true)));
			assertEquals(m.name(), m == PrivacyMode.NONE ? "111" : m == PrivacyMode.HIDE_DMS ? "011"
				: m == PrivacyMode.HIDE_MESSAGES_AND_DMS ? "001" : "000", seen.toString());
		}
		mode = PrivacyMode.HIDE_DMS;
		client.remove("getWidget");
		assertEquals("with split chat off, private messages are in the transcript", "hidden", own(InterfaceID.Chatbox.CHATDISPLAY, "words"));
	}

	/** A player who was killed is gone while the message about it still shows. */
	@Test
	public void aNameTheGameMentionedStaysHidden() {
		world();
		show(InterfaceID.STATS);
		ChatMessage kill = new ChatMessage();
		kill.setType(ChatMessageType.GAMEMESSAGE);
		kill.setMessage("You have defeated Iron\u00a0Bob!");
		screen.heard(kill);
		Player self = (Player) client.get("getLocalPlayer");
		client.put("getLocalPlayer", ReplayCaptureTest.fake(Player.class, Map.of("getName", "Me", "getWorldView",
			ReplayCaptureTest.fake(WorldView.class, Map.of("players", ReplayCaptureTest.indexed(self))))));
		assertEquals(List.of("You have defeated Player!"), show(InterfaceID.CHATBOX, "You have defeated Iron Bob!"));
	}
}
