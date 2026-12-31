package io.droptracker.api;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import net.runelite.api.Client;
import okhttp3.*;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** Asking whether the profile is held on a look, and letting go of it. */
public class ProfilePinTest {
    private final List<Request> sent = new ArrayList<>();

    private DropTrackerApi api(boolean useApi, long account, int code, String body) {
        OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
            sent.add(chain.request());
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(code).message("")
                .body(ResponseBody.create(MediaType.parse("application/json"), body)).build();
        }).build();
        DropTrackerConfig config = (DropTrackerConfig) Proxy.newProxyInstance(getClass().getClassLoader(),
            new Class<?>[]{DropTrackerConfig.class}, (proxy, method, args) ->
                method.getReturnType() == boolean.class ? (Object) (useApi && method.getName().equals("useApi"))
                    : method.getReturnType() == String.class ? "" : null);
        Client client = (Client) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[]{Client.class},
            (proxy, method, args) -> method.getName().equals("getAccountHash") ? (Object) account : null);
        return new DropTrackerApi(config, new Gson(), http, null, client);
    }

    @Test
    public void askingAndLettingGoGoToTheSamePlace() {
        assertEquals(true, api(true, 42, 200, "{\"pinned\":true}").profilePin(false));
        assertEquals(false, api(true, 42, 200, "{\"pinned\":false}").profilePin(true));
        assertEquals("GET", sent.get(0).method());
        assertEquals("DELETE", sent.get(1).method());
        for (Request request : sent) {
            assertTrue(request.url().toString(), request.url().toString().endsWith("/player/model/pin?acc_hash=42"));
        }
    }

    @Test
    public void anythingButAnAnswerIsUnknownRatherThanAutomatic() {
        assertNull(api(true, 42, 404, "{\"error\":\"Not found\"}").profilePin(false));
        assertNull(api(true, 42, 200, "{}").profilePin(false));
        assertNull(api(true, 42, 200, "<html>").profilePin(true));
    }

    @Test
    public void nothingIsSentLoggedOutOrWithTheApiOff() {
        assertNull(api(true, -1, 200, "{\"pinned\":true}").profilePin(false));
        assertNull(api(false, 42, 200, "{\"pinned\":true}").profilePin(false));
        assertEquals(0, sent.size());
    }
}
