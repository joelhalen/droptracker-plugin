package io.droptracker.service;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import io.droptracker.api.DropTrackerApi;
import io.droptracker.api.UrlManager;
import io.droptracker.models.CustomWebhookBody;
import io.droptracker.models.submissions.SubmissionStatus;
import io.droptracker.models.submissions.SubmissionType;
import io.droptracker.models.submissions.ValidSubmission;
import okhttp3.Dispatcher;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Protocol;
import okhttp3.Response;
import okhttp3.ResponseBody;
import org.junit.Before;
import org.junit.Test;

import java.lang.reflect.Proxy;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

/** A screenshot is megabytes, so a submission lets go of it once nothing can need it again. */
public class ScreenshotReleaseTest {

    private static final int MB = 1024 * 1024;

    /** Stands in for RuneLite's background thread; runs only when told to. */
    private final Queue<Runnable> background = new ArrayDeque<>();
    private int responseCode = 200;
    private String endpoint = "";
    private long lastRequestBytes;
    private SubmissionManager manager;

    @Before
    public void setUp() {
        DropTrackerConfig config = (DropTrackerConfig) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{DropTrackerConfig.class}, (proxy, method, args) -> {
                    if (method.getName().equals("useApi")) {
                        return true;
                    }
                    if (method.getName().equals("customApiEndpoint")) {
                        return endpoint;
                    }
                    return method.getReturnType() == boolean.class ? (Object) false : null;
                });
        // Answers every request on the calling thread, without a network.
        OkHttpClient http = new OkHttpClient.Builder()
                .dispatcher(new Dispatcher(new DirectExecutor()))
                .addInterceptor(chain -> {
                    lastRequestBytes = chain.request().body().contentLength();
                    return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                            .code(responseCode).message("test")
                            .body(ResponseBody.create(MediaType.parse("application/json"), "{}")).build();
                }).build();
        Gson gson = new Gson();
        manager = new SubmissionManager(config, new DropTrackerApi(config, gson, http, null, null), null, gson,
                http, null, new UrlManager(config, null, null, null), null, null, null);
        manager.executor = (ScheduledExecutorService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ScheduledExecutorService.class}, (proxy, method, args) -> {
                    background.add((Runnable) args[0]);
                    return null;
                });
    }

    private ValidSubmission send(int screenshotBytes) {
        ValidSubmission s = new ValidSubmission(new CustomWebhookBody(), "2", SubmissionType.DROP);
        s.setScreenshotData(new byte[screenshotBytes]);
        manager.addSubmissionToMemory(s);
        manager.retrySubmission(s);
        return s;
    }

    @Test
    public void sentSubmissionLetsGoOfItsScreenshot() {
        ValidSubmission s = send(MB);
        assertTrue(lastRequestBytes > MB);
        assertEquals(SubmissionStatus.SENT, s.getStatus());
        assertNull(s.getScreenshotData());
    }

    @Test
    public void processedSubmissionLetsGoOfItsScreenshot() {
        ValidSubmission s = new ValidSubmission();
        s.setScreenshotData(new byte[1]);
        s.markAsProcessed();
        assertNull(s.getScreenshotData());
    }

    @Test
    public void failedSubmissionIsRetriedWithItsScreenshot() {
        responseCode = 400;
        ValidSubmission s = send(MB);
        assertEquals(SubmissionStatus.FAILED, s.getStatus());
        assertNotNull(s.getScreenshotData());

        responseCode = 200;
        lastRequestBytes = 0;
        manager.retrySubmission(s);
        assertTrue(lastRequestBytes > MB);
        assertNull(s.getScreenshotData());
    }

    @Test
    public void automaticRetriesKeepTheScreenshot() {
        responseCode = 500;
        ValidSubmission s = send(MB);
        assertEquals(SubmissionStatus.RETRYING, s.getStatus());

        responseCode = 200;
        lastRequestBytes = 0;
        while (!background.isEmpty() && s.getStatus() == SubmissionStatus.RETRYING) {
            background.remove().run();
        }
        assertTrue(lastRequestBytes > MB);
        assertEquals(SubmissionStatus.SENT, s.getStatus());
        assertNull(s.getScreenshotData());
    }

    @Test
    public void onlyTheNewestFailuresKeepTheirsWithinTheLimit() {
        responseCode = 400;
        for (int i = 0; i < 12; i++) {
            send(3 * MB);
        }
        List<ValidSubmission> all = manager.getValidSubmissions();
        int kept = SubmissionManager.MAX_FAILED_SCREENSHOT_BYTES / (3 * MB);
        for (int i = 0; i < 12; i++) {
            assertEquals("submission " + i, i >= 12 - kept, all.get(i).getScreenshotData() != null);
        }
    }

    @Test
    public void anOversizedScreenshotIsStillKeptForTheNewestFailure() {
        responseCode = 400;
        ValidSubmission older = send(MB);
        ValidSubmission newest = send(SubmissionManager.MAX_FAILED_SCREENSHOT_BYTES + 1);
        assertNotNull(newest.getScreenshotData());
        assertNull(older.getScreenshotData());
    }

    // It used to stay on "Sending" for good, which no later step ever cleaned up.
    @Test
    public void anUnusableAddressIsAFailure() {
        endpoint = "http://not a host";
        assertEquals(SubmissionStatus.FAILED, send(1).getStatus());
    }

    private static final class DirectExecutor extends AbstractExecutorService {
        @Override public void execute(Runnable command) { command.run(); }
        @Override public void shutdown() { }
        @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
    }
}
