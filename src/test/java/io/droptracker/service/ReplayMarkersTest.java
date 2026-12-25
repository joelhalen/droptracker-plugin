package io.droptracker.service;

import static org.junit.Assert.*;

import java.util.*;
import net.runelite.api.*;
import net.runelite.api.events.MenuOptionClicked;
import net.runelite.client.plugins.groundmarkers.GroundMarkerPlugin;
import net.runelite.client.plugins.npchighlight.NpcIndicatorsPlugin;
import net.runelite.client.plugins.objectindicators.ObjectIndicatorsPlugin;
import net.runelite.client.plugins.tileindicators.TileIndicatorsPlugin;
import org.junit.Test;

public class ReplayMarkersTest {
	@Test
	public void sendsMarkersOfTheLoadedMapOnly() {
		Map<String, String> out = ReplayMarkers.settings(Set.of("groundMarker"), new int[] {12850},
			prefix -> List.of(prefix + "region_12850", prefix + "region_1", prefix + "borderWidth"), (group, key) -> key + "!");
		assertEquals(Set.of("groundMarker", "groundMarker.region_12850", "groundMarker.borderWidth"), out.keySet());
		assertEquals("borderWidth!", out.get("groundMarker.borderWidth"));
	}

	@Test
	public void followsNpcsTaggedOneByOne() {
		ReplayMarkers markers = new ReplayMarkers(null, null);
		markers.clicked(click("Tag"));
		assertEquals(Set.of(77), markers.tagged);
		markers.clicked(click("Un-tag"));
		assertEquals(Set.of(), markers.tagged);
		markers.clicked(click("Tag"));
		markers.state(GameState.LOADING);
		assertEquals("walking into a new area keeps them", Set.of(77), markers.tagged);
		markers.state(GameState.HOPPING);
		assertEquals(Set.of(), markers.tagged);
	}

	/** The plugins are found by name, so a rename in RuneLite has to fail here. */
	@Test
	public void knowsTheFourPlugins() {
		assertEquals("groundMarker,tileindicators,npcindicators,objectindicators", String.join(",",
			ReplayMarkers.GROUPS.get(GroundMarkerPlugin.class.getSimpleName()), ReplayMarkers.GROUPS.get(TileIndicatorsPlugin.class.getSimpleName()),
			ReplayMarkers.GROUPS.get(NpcIndicatorsPlugin.class.getSimpleName()), ReplayMarkers.GROUPS.get(ObjectIndicatorsPlugin.class.getSimpleName())));
	}

	private static MenuOptionClicked click(String option) {
		return new MenuOptionClicked(ReplayCaptureTest.fake(MenuEntry.class, Map.of("getOption", option, "getNpc",
			ReplayCaptureTest.fake(NPC.class, Map.of("getIndex", 77)))));
	}
}
