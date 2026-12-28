package io.droptracker.api;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** The side panel reads the cache on the UI thread, so a slow request must not hold it up. */
public class PanelDataLockTest {

    @Test
    public void cacheReadsDoNotWaitForARequest() throws Exception {
        CountDownLatch asked = new CountDownLatch(1);
        CountDownLatch answer = new CountDownLatch(1);
        AtomicInteger requests = new AtomicInteger();
        OkHttpClient http = new OkHttpClient.Builder().addInterceptor(chain -> {
            requests.incrementAndGet();
            asked.countDown();
            try {
                answer.await(20, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new java.io.IOException(e);
            }
            return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(ResponseBody.create(MediaType.parse("application/json"),
                            "{\"top_players\":{\"players\":[]},\"top_groups\":{\"groups\":[]}}")).build();
        }).build();
        DropTrackerConfig config = (DropTrackerConfig) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DropTrackerConfig.class}, (proxy, method, args) ->
                        method.getReturnType() == boolean.class ? (Object) method.getName().equals("useApi")
                                : method.getReturnType() == String.class ? "" : null);
        DropTrackerApi api = new DropTrackerApi(config, new Gson(), http, null, null);

        ExecutorService threads = Executors.newFixedThreadPool(3);
        try {
            Future<?> first = threads.submit(() -> api.getTopPlayers());
            assertTrue(asked.await(10, TimeUnit.SECONDS));
            Future<?> second = threads.submit(() -> api.getTopPlayers());

            assertNull(threads.submit(api::getCachedPanelData).get(5, TimeUnit.SECONDS));

            answer.countDown();
            first.get(10, TimeUnit.SECONDS);
            second.get(10, TimeUnit.SECONDS);
            assertNotNull(api.getCachedPanelData());
            assertEquals("both callers share one request", 1, requests.get());
        } finally {
            answer.countDown();
            threads.shutdownNow();
        }
    }
}
