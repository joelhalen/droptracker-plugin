package io.droptracker.service;

import java.util.*;
import java.util.function.*;
import javax.inject.*;
import lombok.RequiredArgsConstructor;
import net.runelite.api.*;
import net.runelite.api.events.*;
import net.runelite.client.config.ConfigManager;
import net.runelite.client.plugins.*;

/**
 * How the player set up their marker plugins: RuneLite's own for ground markers, ground items, tile indicators, and highlighted NPCs
 * and objects, and the Plugin Hub's that add to those. Only their settings and the markers saved for the loaded map are read; the server works out what they mark.
 * Knows nothing about clips, so that it can move to a plugin of its own.
 */
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
class ReplayMarkers {
	static final Map<String, String> GROUPS = Map.of("GroundMarkerPlugin", "groundMarker",
		"TileIndicatorsPlugin", "tileindicators", "NpcIndicatorsPlugin", "npcindicators", "ObjectIndicatorsPlugin", "objectindicators",
		"CornerTileIndicatorsPlugin", "cornertileindicators", "ImprovedTileIndicatorsPlugin", "improvedtileindicators",
		"GroundItemsPlugin", "grounditems");
	private static final String REGION = "region_";

	private final ConfigManager config;
	private final PluginManager plugins;
	/** NPCs tagged one by one. RuneLite keeps those to itself, so this follows the menu. */
	final Set<Integer> tagged = new TreeSet<>();

	void clicked(MenuOptionClicked event) {
		NPC npc = event.getMenuEntry().getNpc();
		if (npc != null && "Tag".equals(event.getMenuOption())) {
			tagged.add(npc.getIndex());
		} else if (npc != null && "Un-tag".equals(event.getMenuOption())) {
			tagged.remove(npc.getIndex());
		}
	}

	/** Indexes are handed out anew on every world. */
	void state(GameState state) {
		if (state == GameState.LOGIN_SCREEN || state == GameState.HOPPING) {
			tagged.clear();
		}
	}

	/** Settings by "group.key", of the plugins that are switched on. */
	Map<String, String> settings(int[] regions) {
		Set<String> on = new HashSet<>();
		for (Plugin plugin : plugins.getPlugins()) {
			String group = GROUPS.get(plugin.getClass().getSimpleName());
			if (group != null && plugins.isPluginActive(plugin)) {
				on.add(group);
			}
		}
		Map<String, String> out = settings(on, regions, config::getConfigurationKeys, config::getConfiguration);
		out.put("font", config.getConfiguration("runelite", "fontType"));
		out.put("tagged", tagged.toString());
		return out;
	}

	static Map<String, String> settings(Set<String> groups, int[] regions, Function<String, List<String>> keys,
		BinaryOperator<String> value) {
		Set<String> loaded = new HashSet<>();
		for (int region : regions) {
			loaded.add(REGION + region);
		}
		Map<String, String> out = new TreeMap<>();
		for (String group : groups) {
			out.put(group, "on");
			for (String full : keys.apply(group + ".")) {
				String key = full.substring(group.length() + 1);
				if (!key.startsWith(REGION) || loaded.contains(key)) {
					out.put(full, value.apply(group, key));
				}
			}
		}
		return out;
	}
}
