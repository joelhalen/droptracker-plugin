package io.droptracker.ui.pages;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import com.google.gson.Gson;
import io.droptracker.models.api.EventView;
import java.util.List;
import org.junit.Test;

/** Which events of the server's listing the Events tab shows under "Coming up". */
public class EventsPanelUpcomingTest {

    private static List<EventView.Event> listing(String json) {
        return new Gson().fromJson(json, EventView.Listing.class).getEvents();
    }

    @Test
    public void onlyEventsThatHaveNotStartedAreComingUp() {
        List<EventView.Event> upcoming = EventsPanel.upcomingOf(listing("{\"events\":["
            + "{\"id\":1,\"name\":\"Live bingo\",\"status\":\"active\"},"
            + "{\"id\":2,\"name\":\"New year race\",\"status\":\"draft\",\"subtitle\":\"Race  ·  Starts in 2d 3h\"},"
            + "{\"id\":3,\"name\":\"Last week\",\"status\":\"past\"},"
            + "{\"id\":4,\"name\":\"Clan bingo\",\"status\":\"draft\"}]}"));

        assertEquals(2, upcoming.size());
        assertEquals("the server's order is kept", 2, upcoming.get(0).getId());
        assertEquals(4, upcoming.get(1).getId());
    }

    @Test
    public void aLongListIsCutShort() {
        StringBuilder json = new StringBuilder("{\"events\":[");
        for (int i = 1; i <= 12; i++) {
            json.append(i > 1 ? "," : "").append("{\"id\":").append(i).append(",\"name\":\"E\",\"status\":\"draft\"}");
        }
        assertEquals(5, EventsPanel.upcomingOf(listing(json.append("]}").toString())).size());
    }

    @Test
    public void nothingListedMeansNothingComingUp() {
        assertTrue(EventsPanel.upcomingOf(null).isEmpty());
        assertTrue(EventsPanel.upcomingOf(listing("{\"events\":[]}")).isEmpty());
    }
}
