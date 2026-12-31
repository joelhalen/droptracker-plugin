package io.droptracker.api;

import com.google.gson.Gson;
import okhttp3.OkHttpClient;
import org.junit.Test;

import static org.junit.Assert.*;

/** "My clips" opens our own website, whatever the server answers. */
public class ClipsPageTest {

    private final DropTrackerApi api = new DropTrackerApi(null, new Gson(), new OkHttpClient(), null, null);

    @Test
    public void theCodeBecomesAPageOnOurWebsite() {
        assertEquals("https://www.droptracker.io/clips/link/abc_DEF-123",
                api.clipsPage("{\"code\":\"abc_DEF-123\",\"expires_in\":300}").toString());
    }

    @Test
    public void anythingElseOpensNothingElsewhere() {
        for (String body : new String[]{"", "[]", "{}", "{\"code\":null}", "<html>", "{\"code\":\"\"}",
                "{\"code\":\"https://evil.example/\"}", "{\"code\":\"../../x\"}"}) {
            try {
                assertEquals(body, "www.droptracker.io", api.clipsPage(body).host());
                assertTrue(body, api.clipsPage(body).encodedPath().startsWith("/clips/link/"));
            } catch (IllegalStateException e) {
                assertEquals("The server gave no link. Try again later.", e.getMessage());
            }
        }
    }
}
