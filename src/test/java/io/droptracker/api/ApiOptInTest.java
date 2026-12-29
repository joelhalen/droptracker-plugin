package io.droptracker.api;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import okhttp3.OkHttpClient;
import org.junit.Test;

import java.lang.reflect.Proxy;

import static org.junit.Assert.assertEquals;

/** Nothing goes to our servers unless Use API is on, whatever an old config still holds. */
public class ApiOptInTest {

    private static String url(boolean useApi, String custom) {
        DropTrackerConfig config = (DropTrackerConfig) Proxy.newProxyInstance(ApiOptInTest.class.getClassLoader(),
                new Class<?>[]{DropTrackerConfig.class}, (proxy, method, args) ->
                        method.getName().equals("useApi") ? (Object) useApi
                                : method.getName().equals("customApiEndpoint") ? custom : null);
        return new DropTrackerApi(config, new Gson(), new OkHttpClient(), null, null).getApiUrl();
    }

    @Test
    public void ourHostsNeedUseApi() {
        for (String custom : new String[]{"", "https://www.droptracker.io", "droptracker.io",
                "https://api.droptracker.io", "https://dev-api.droptracker.io/"}) {
            assertEquals(custom, "", url(false, custom));
        }
        assertEquals(DropTrackerUrls.DEFAULT_API, url(true, ""));
        assertEquals(DropTrackerUrls.DEFAULT_API, url(true, "https://www.droptracker.io"));
        assertEquals("https://dev-api.droptracker.io", url(true, "https://dev-api.droptracker.io"));
    }

    @Test
    public void aCustomHostIsLeftAlone() {
        assertEquals("https://example.com/dt", url(false, "https://example.com/dt"));
    }
}
