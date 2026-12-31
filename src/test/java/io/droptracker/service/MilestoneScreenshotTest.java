package io.droptracker.service;

import com.google.gson.Gson;
import io.droptracker.DropTrackerConfig;
import io.droptracker.api.DropTrackerApi;
import io.droptracker.api.UrlManager;
import io.droptracker.models.CustomWebhookBody;
import io.droptracker.models.api.GroupConfig;
import io.droptracker.models.PrivacyMode;
import io.droptracker.models.submissions.SubmissionType;
import net.runelite.api.Client;
import net.runelite.api.WorldType;
import okhttp3.*;
import org.junit.Before;
import org.junit.Test;

import java.awt.image.BufferedImage;
import java.lang.reflect.Proxy;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.Consumer;

import static org.junit.Assert.assertEquals;

/** A milestone kill's submissions carry a screenshot, taken once (ticket #622). */
public class MilestoneScreenshotTest {

    private boolean screenshots = true;
    private Set<WorldType> world = EnumSet.of(WorldType.MEMBERS);
    private int captures;
    private int sentWithImage;
    private int sent;
    private SubmissionManager manager;

    @Before
    public void setUp() {
        DropTrackerConfig config = proxy(DropTrackerConfig.class, name -> {
            switch (name) {
                case "useApi": case "pbEmbeds": case "lootEmbeds": return true;
                case "screenshots": return screenshots;
                case "screenshotValue": case "videoDropValue": return 1_000_000;
                case "privacyMode": return PrivacyMode.NONE;
                case "customApiEndpoint": return "";
                default: return null;
            }
        });
        Client client = proxy(Client.class, name -> name.equals("getWorldType") ? world
            : name.equals("getAccountHash") ? (Object) 7L : null);
        OkHttpClient http = new OkHttpClient.Builder()
            .dispatcher(new Dispatcher(new Direct()))
            .addInterceptor(chain -> {
                if (chain.request().method().equals("POST")) {
                    sent++;
                    sentWithImage += ((MultipartBody) chain.request().body()).size() - 1;
                }
                return new Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(200).message("test")
                    .body(ResponseBody.create(MediaType.parse("application/json"), "{}")).build();
            }).build();
        Gson gson = new Gson();
        DropTrackerApi api = new DropTrackerApi(config, gson, http, null, client) {
            @Override
            public void refreshGroupConfigsAsync() {
            }
        };
        api.groupConfigs = Collections.singletonList(gson.fromJson(
            "{\"group_id\":\"5\",\"minimum_drop_value\":2500000,\"kc_milestone_interval\":100}", GroupConfig.class));
        ScreenshotPrivacyService camera = new ScreenshotPrivacyService(null, null, null, null) {
            @Override
            public void capture(PrivacyMode mode, Consumer<BufferedImage> consumer) {
                captures++;
                consumer.accept(new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB));
            }
        };
        manager = new SubmissionManager(config, api, null, gson, http, client,
            new UrlManager(config, null, null, null), camera, new NearbyPlayerTracker(null, null, null) {
                @Override
                public NearbyPlayerTrace getParticipantsTrace(String source, int radius) {
                    return NearbyPlayerTrace.empty(radius, "test");
                }
            }, null);
        manager.executor = proxyExecutor();
    }

    private static <T> T proxy(Class<T> type, java.util.function.Function<String, Object> answers) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (p, m, a) -> {
            Object answer = answers.apply(m.getName());
            Class<?> r = m.getReturnType();
            return answer != null ? answer : r == boolean.class ? false : r == int.class ? 0 : r == long.class ? 0L : null;
        }));
    }

    private static ScheduledExecutorService proxyExecutor() {
        return (ScheduledExecutorService) Proxy.newProxyInstance(MilestoneScreenshotTest.class.getClassLoader(),
            new Class<?>[]{ScheduledExecutorService.class}, (p, m, a) -> {
                if (m.getName().equals("submit")) {
                    ((Runnable) a[0]).run();
                }
                return null;
            });
    }

    private void killTime(int kc) {
        CustomWebhookBody body = new CustomWebhookBody();
        CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
        embed.addField("player_name", "P", true);
        embed.addField("source", "Your Zulrah kill count is: " + kc + ".", true);
        embed.addField("is_pb", "false", true);
        body.getEmbeds().add(embed);
        manager.sendDataToDropTracker(body, SubmissionType.KILL_TIME);
    }

    @Test
    public void aMilestoneKillTimeIsPhotographedWithoutBeingAPersonalBest() {
        killTime(99);
        assertEquals(0, captures);
        killTime(100);
        assertEquals(1, captures);
        assertEquals(2, sent);
        assertEquals(1, sentWithImage);
    }

    private void drop(String source, int kc) {
        CustomWebhookBody body = new CustomWebhookBody();
        CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
        embed.addField("player_name", "P", true);
        embed.addField("source", source, true);
        embed.addField("killcount", String.valueOf(kc), true);
        body.getEmbeds().add(embed);
        manager.sendDataToDropTracker(body, 500, 500, false);
    }

    @Test
    public void aCheapDropFromAMilestoneKillIsPhotographed() {
        drop("Dagannoth Rex", 3999);
        assertEquals(0, captures);
        drop("Dagannoth Rex", 4000);
        assertEquals(1, captures);
        assertEquals(1, sentWithImage);
        drop("Goblin", 0);
        assertEquals(1, captures);
    }

    @Test
    public void screenshotsOffStaysOff() {
        screenshots = false;
        killTime(100);
        assertEquals(0, captures);
        assertEquals(1, sent);
    }

    @Test
    public void onlyTheMainGameHasMilestones() {
        world = EnumSet.of(WorldType.SEASONAL);
        killTime(100);
        assertEquals(0, captures);
    }

    private static final class Direct extends AbstractExecutorService {
        @Override public void execute(Runnable r) { r.run(); }
        @Override public void shutdown() { }
        @Override public List<Runnable> shutdownNow() { return Collections.emptyList(); }
        @Override public boolean isShutdown() { return false; }
        @Override public boolean isTerminated() { return false; }
        @Override public boolean awaitTermination(long t, TimeUnit u) { return true; }
    }
}
