package io.droptracker.service;

import java.util.*;
import java.util.regex.Pattern;
import io.droptracker.models.PrivacyMode;
import javax.annotation.Nullable;
import lombok.EqualsAndHashCode;
import lombok.RequiredArgsConstructor;
import net.runelite.api.*;
import net.runelite.api.Menu;
import net.runelite.api.Point;
import net.runelite.api.events.ChatMessage;
import net.runelite.api.gameval.InterfaceID;
import net.runelite.api.widgets.*;

/**
 * Lists the parts of the game's interface that are on screen, for {@link ReplayRecorder}.
 *
 * <p>Pictures and numbers are taken from every panel, words only from {@link #READABLE}. In the
 * chatbox only the game's own messages are kept, never what players say or type. Other players'
 * names are replaced, and nothing at all is listed while the bank PIN is on screen.
 *
 * <p>What that leaves out goes in {@link Part#own}, except what is being typed: the player's own clan
 * may see what a screenshot would show it, nobody else. {@link PrivacyMode} hides the same as there.
 */
@RequiredArgsConstructor
class ReplayScreen {
	/** Part types of our own, beside {@link WidgetType}: an open right-click menu, and the action under the mouse. */
	static final int MENU = 20, ACTION = 21;
	private static final int MAX_PARTS = 4_000;
	private static final int VIEWPORT = 1337;

	/** Panels whose words cannot come from another player. */
	private static final Set<Integer> READABLE = Set.of(InterfaceID.TOPLEVEL, InterfaceID.TOPLEVEL_OSRS_STRETCH,
		InterfaceID.TOPLEVEL_PRE_EOC, InterfaceID.ORBS, InterfaceID.INVENTORY, InterfaceID.PRAYERBOOK,
		InterfaceID.MAGIC_SPELLBOOK, InterfaceID.WORNITEMS, InterfaceID.COMBAT_INTERFACE, InterfaceID.STATS,
		InterfaceID.XP_DROPS, InterfaceID.HPBAR_HUD, InterfaceID.BUFF_BAR, InterfaceID.MESSAGEBOX, InterfaceID.OBJECTBOX,
		InterfaceID.CHAT_LEFT, InterfaceID.CHAT_RIGHT, InterfaceID.CHATMENU, InterfaceID.BANKMAIN, InterfaceID.BANKSIDE,
		InterfaceID.QUESTLIST, InterfaceID.SIDE_JOURNAL, InterfaceID.EMOTE, InterfaceID.MUSIC);
	private static final Set<String> CHAT_TABS = Set.of("All", "Game", "Public", "Private", "Channel", "Clan", "Trade", "Group",
		"On", "Off", "Friends", "Hide", "Filtered", "Autochat", "Report");
	private static final EnumSet<ChatMessageType> GAME_CHAT = EnumSet.of(ChatMessageType.GAMEMESSAGE, ChatMessageType.ENGINE,
		ChatMessageType.SPAM, ChatMessageType.ITEM_EXAMINE, ChatMessageType.NPC_EXAMINE, ChatMessageType.OBJECT_EXAMINE,
		ChatMessageType.MESBOX, ChatMessageType.WELCOME, ChatMessageType.LEVELUPMESSAGE);
	private static final Pattern LETTER = Pattern.compile("\\p{L}"), TAG = Pattern.compile("<[^>]*>");
	static final String WITHHELD = "\u2026";

	@RequiredArgsConstructor
	@EqualsAndHashCode
	static final class Part {
		final int[] v;
		@Nullable
		final String text;
		/** The words as the player saw them, where {@link #text} differs. */
		@Nullable
		final String own;
	}

	private final Client client;
	private final Map<Part, Part> known = new HashMap<>();
	/** The game's latest messages, without tags. */
	private final Set<String> said = Collections.newSetFromMap(new LinkedHashMap<String, Boolean>() {
		@Override
		protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) {
			return size() > 200;
		}
	});
	private final List<String> others = new ArrayList<>();
	/** Those the game named in a message: they may be gone while it still shows. */
	private final Set<String> named = new HashSet<>();
	private List<Part> parts;
	private PrivacyMode mode;

	void heard(ChatMessage event) {
		if (GAME_CHAT.contains(event.getType()) && event.getMessage() != null) {
			said.add(plain(event.getMessage()));
			others.stream().filter(name -> plain(event.getMessage()).contains(name.replace('\u00a0', ' '))).forEach(named::add);
		}
	}

	boolean secret() {
		Widget pin = client.getWidget(InterfaceID.BANKPIN_KEYPAD, 0);
		return pin != null && !pin.isHidden();
	}

	void clear() {
		known.clear();
		said.clear();
		named.clear();
	}

	/** What is on screen, in drawing order. Unchanged parts are the same objects as last time. */
	Part[] capture(PrivacyMode mode) {
		this.mode = mode;
		Widget[] roots = client.getWidgetRoots();
		if (secret() || roots == null) {
			return new Part[0];
		}
		if (known.size() > 20_000) {
			known.clear();
		}
		others.clear();
		others.addAll(named);
		for (Player p : client.getLocalPlayer().getWorldView().players()) {
			if (p != client.getLocalPlayer() && p.getName() != null) {
				others.add(p.getName());
			}
		}
		parts = new ArrayList<>();
		int[] all = {0, 0, client.getCanvasWidth(), client.getCanvasHeight()};
		for (Widget root : roots) {
			walk(root, all);
		}
		Menu menu = client.getMenu();
		MenuEntry[] entries = menu == null ? null : menu.getMenuEntries();
		if (entries != null && client.isMenuOpen()) {
			String[] lines = {"", ""};
			for (int i = entries.length - 1; i >= 0; i--) {
				lines[0] += words(entries[i], false) + (i > 0 ? "\n" : "");
				lines[1] += words(entries[i], true) + (i > 0 ? "\n" : "");
			}
			add(new int[] {MENU, menu.getMenuX(), menu.getMenuY(), menu.getMenuWidth(), menu.getMenuHeight()}, lines[0], lines[1]);
		} else if (entries != null && entries.length > 1) {
			MenuEntry first = entries[entries.length - 1];
			String more = entries.length > 2 ? "<col=ffffff> / " + (entries.length - 2) + " more options" : "";
			add(new int[] {ACTION, 0, 0, 0, 0}, words(first, false) + more, words(first, true) + more);
		}
		return parts.toArray(new Part[0]);
	}

	/** Entries on a friend, a clan member or a chat line name people who need not be nearby, so those lose their target. */
	private String words(MenuEntry entry, boolean own) {
		Widget on = entry.getWidget();
		if (own) {
			return entry.getOption() + " " + entry.getTarget();
		}
		boolean open = on == null ? !String.valueOf(entry.getType()).startsWith("RUNELITE")
			: READABLE.contains(WidgetUtil.componentToInterface(on.getId()));
		return anonymous(open ? entry.getOption() + " " + entry.getTarget() : String.valueOf(entry.getOption()));
	}

	/** The client's own order: a layer's fixed parts, those a script made, then the panel opened inside it. */
	private void walk(@Nullable Widget w, int[] clip) {
		if (w == null || w.isSelfHidden() || hidden(w.getId()) || parts.size() >= MAX_PARTS) {
			return;
		}
		Point at = w.getCanvasLocation();
		int x = at.getX(), y = at.getY();
		if (w == client.getDraggedWidget() && client.getMouseCanvasPosition() != null) {
			x = client.getMouseCanvasPosition().getX() - w.getWidth() / 2;
			y = client.getMouseCanvasPosition().getY() - w.getHeight() / 2;
		}
		int left = Math.max(clip[0], x), top = Math.max(clip[1], y);
		int right = Math.min(clip[2], x + w.getWidth()), bottom = Math.min(clip[3], y + w.getHeight());
		int type = w.getType(), content = w.getContentType();
		if (type == WidgetType.LAYER && content <= VIEWPORT) {
			int[] inner = {left, top, right, bottom};
			if (right > left && bottom > top) {
				for (Widget[] children : new Widget[][] {w.getStaticChildren(), w.getDynamicChildren(), w.getNestedChildren()}) {
					for (int i = 0; children != null && i < children.length; i++) {
						walk(children[i], inner);
					}
				}
			}
			return;
		}
		// A line may be one unit high or wide; text may hang out of its box, but not out of its layer.
		boolean loose = type == WidgetType.LINE || type == WidgetType.TEXT;
		if (!loose && (right <= left || bottom <= top)) {
			return;
		}
		int flags = (w.isFilled() ? 1 : 0) | (w.getSpriteTiling() ? 2 : 0) | (w.getTextShadowed() ? 4 : 0)
			| (w.isFlippedHorizontally() ? 8 : 0) | (w.isFlippedVertically() ? 16 : 0);
		add(new int[] {type, x, y, w.getWidth(), w.getHeight(), clip[0], clip[1], clip[2], clip[3], w.getSpriteId(), w.getItemId(),
			w.getItemQuantity(), w.getItemQuantityMode(), w.getTextColor(), w.getOpacity(), flags, w.getFontId(),
			w.getXTextAlignment(), w.getYTextAlignment(), w.getLineHeight(), w.getBorderType(), content, w.getModelType(),
			w.getModelId()}, type == WidgetType.TEXT ? text(w) : null, type == WidgetType.TEXT && !typed(w) ? w.getText() : null);
	}

	/** As in a screenshot: with split chat off, private messages are lines of the transcript. */
	private boolean hidden(int id) {
		return id == InterfaceID.PmChat.CONTAINER && mode.hidesDms() || id == InterfaceID.Chatbox.UNIVERSE && mode.hidesChatbox()
			|| id == InterfaceID.Chatbox.CHATDISPLAY && (mode.hidesMessages()
			|| mode.hidesDms() && client.getWidget(InterfaceID.PmChat.CONTAINER) == null);
	}

	/** The chatbox writes what is being typed above its lines; the bank's title repeats its search. */
	private static boolean typed(Widget w) {
		int group = WidgetUtil.componentToInterface(w.getId());
		return group == InterfaceID.CHATBOX && w.getId() < InterfaceID.Chatbox.SCROLLAREA
			|| group == InterfaceID.BANKMAIN && String.valueOf(w.getText()).startsWith("Showing items");
	}

	private void add(int[] v, @Nullable String text, @Nullable String own) {
		Part part = new Part(v, text, own == null || own.equals(text) ? null : own);
		Part old = known.putIfAbsent(part, part);
		parts.add(old == null ? part : old);
	}

	private String text(Widget w) {
		String raw = w.getText();
		if (raw == null || raw.isEmpty()) {
			return "";
		}
		int group = WidgetUtil.componentToInterface(w.getId());
		String text = plain(raw);
		if (group == InterfaceID.BANKMAIN && text.startsWith("Showing items")) {
			return WITHHELD; // Repeats what was typed into the search.
		}
		if (!LETTER.matcher(text).find() && group != InterfaceID.CHATBOX && group != InterfaceID.PM_CHAT || READABLE.contains(group)) {
			return anonymous(raw);
		}
		// A timestamp may stand before the message.
		return group == InterfaceID.CHATBOX && (CHAT_TABS.contains(text) || said.contains(text)
			|| said.contains(text.replaceFirst("^\\[[0-9: ]+(AM|PM)?] ?", ""))) ? anonymous(raw) : WITHHELD;
	}

	private String anonymous(String text) {
		for (String name : others) {
			String spaced = name.replace('\u00a0', ' ');
			if (text.contains(name) || text.contains(spaced)) {
				// Whole words only, or a player called "Ore" would rewrite every ore.
				text = text.replaceAll("(?<![\\p{L}\\d])(" + Pattern.quote(name) + "|" + Pattern.quote(spaced) + ")(?![\\p{L}\\d])", "Player");
			}
		}
		return text;
	}

	private static String plain(String text) {
		return TAG.matcher(text).replaceAll("").replace('\u00a0', ' ').trim();
	}
}
