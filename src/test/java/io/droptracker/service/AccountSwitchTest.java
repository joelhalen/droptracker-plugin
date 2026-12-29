package io.droptracker.service;

import com.google.gson.Gson;
import io.droptracker.models.CustomWebhookBody;
import io.droptracker.models.submissions.SubmissionType;
import io.droptracker.models.submissions.ValidSubmission;
import net.runelite.client.util.Filepath;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.stream.Collectors;

import static org.junit.Assert.assertEquals;

/** Each account keeps its own recent submissions, in the list and on disk. */
public class AccountSwitchTest {

    private static final String MAIN = "111";
    private static final String ALT = "-222";

    @Rule
    public final TemporaryFolder folder = new TemporaryFolder();

    private final Gson gson = new Gson();
    /** Stands in for RuneLite's single background thread; runs only when told to. */
    private final Queue<Runnable> background = new ArrayDeque<>();
    private SubmissionManager manager;

    @Before
    public void setUp() throws Exception {
        folder.newFolder("droptracker");
        manager = newManager();
    }

    private SubmissionManager newManager() {
        SubmissionManager m = new SubmissionManager(null, null, null, gson, null, null, null, null, null, null);
        m.setDataFolder(Filepath.Unchecked.getRooted(folder.getRoot().toPath().resolve("droptracker")));
        m.executor = (ScheduledExecutorService) Proxy.newProxyInstance(getClass().getClassLoader(),
                new Class<?>[]{ScheduledExecutorService.class}, (proxy, method, args) -> {
                    background.add((Runnable) args[0]);
                    return null;
                });
        return m;
    }

    private Path file(String account) {
        return folder.getRoot().toPath().resolve("droptracker").resolve("submissions_" + account + ".json");
    }

    private void runBackground() {
        while (!background.isEmpty()) {
            background.remove().run();
        }
    }

    private static ValidSubmission submission(String uuid, String account) {
        CustomWebhookBody webhook = new CustomWebhookBody();
        CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
        embed.addField("player_name", "Someone", true);
        embed.addField("acc_hash", account, true);
        embed.addField("guid", uuid, true);
        webhook.getEmbeds().add(embed);
        return new ValidSubmission(webhook, "2", SubmissionType.DROP);
    }

    private static List<String> uuids(List<ValidSubmission> submissions) {
        return submissions.stream().map(ValidSubmission::getUuid).collect(Collectors.toList());
    }

    private List<String> listed() {
        return uuids(manager.getValidSubmissions());
    }

    private List<String> saved(String account) throws Exception {
        String json = new String(Files.readAllBytes(file(account)), StandardCharsets.UTF_8);
        return uuids(Arrays.asList(gson.fromJson(json, ValidSubmission[].class)));
    }

    private void save(String account, ValidSubmission... submissions) throws Exception {
        Files.write(file(account), gson.toJson(submissions).getBytes(StandardCharsets.UTF_8));
    }

    private void login(String account) {
        manager.loadSubmissions(account);
        runBackground();
    }

    @Test
    public void switchingKeepsTheTwoAccountsApart() throws Exception {
        login(MAIN);
        manager.addSubmissionToMemory(submission("a", MAIN));
        // The save is still waiting when the player switches.
        manager.loadSubmissions(ALT);
        assertEquals(Collections.emptyList(), listed());
        runBackground();
        manager.addSubmissionToMemory(submission("b", ALT));
        runBackground();

        assertEquals(Collections.singletonList("b"), listed());
        assertEquals(Collections.singletonList("a"), saved(MAIN));
        assertEquals(Collections.singletonList("b"), saved(ALT));

        login(MAIN);
        assertEquals(Collections.singletonList("a"), listed());
    }

    @Test
    public void relogLeavesTheListAlone() throws Exception {
        ValidSubmission withoutId = submission("x", MAIN);
        withoutId.setUuid(null);
        save(MAIN, withoutId, submission("a", MAIN));
        login(MAIN);
        manager.removeSubmission(manager.getValidSubmissions().get(1));
        login(MAIN);
        assertEquals(Collections.singletonList((String) null), listed());
    }

    @Test
    public void dropsWhatAnotherAccountLeftInTheFile() throws Exception {
        ValidSubmission named = submission("named", MAIN);
        named.setAccountHash("Someone"); // Whose it is can't be told, so it stays.
        save(MAIN, submission("a", MAIN), submission("b", ALT), named);
        login(MAIN);
        assertEquals(Arrays.asList("a", "named"), listed());
        assertEquals(Arrays.asList("a", "named"), saved(MAIN));
    }

    @Test
    public void nothingIsSavedBeforeTheFileIsRead() throws Exception {
        save(MAIN, submission("old", MAIN));
        // Received in the ticks before the account is known, with its save due first.
        manager.addSubmissionToMemory(submission("new", MAIN));
        manager.loadSubmissions(MAIN);
        background.remove().run();
        assertEquals(Collections.singletonList("old"), saved(MAIN));
        runBackground();
        assertEquals(Arrays.asList("old", "new"), listed());
        assertEquals(Arrays.asList("old", "new"), saved(MAIN));
    }

    @Test
    public void switchingBackBeforeTheFirstLoadRanLosesNothing() throws Exception {
        save(MAIN, submission("a", MAIN));
        save(ALT, submission("b", ALT));
        manager.loadSubmissions(MAIN);
        manager.loadSubmissions(ALT);
        manager.loadSubmissions(MAIN);
        runBackground();
        assertEquals(Collections.singletonList("a"), listed());
        assertEquals(Collections.singletonList("a"), saved(MAIN));
        assertEquals(Collections.singletonList("b"), saved(ALT));
    }

    @Test
    public void anUnreadableFileDoesNotStopLaterSaves() throws Exception {
        Files.write(file(MAIN), "{nope".getBytes(StandardCharsets.UTF_8));
        login(MAIN);
        manager.addSubmissionToMemory(submission("a", MAIN));
        runBackground();
        assertEquals(Collections.singletonList("a"), saved(MAIN));
    }

    @Test
    public void withoutADataFolderTheListStillWorks() {
        manager.setDataFolder(null);
        login(MAIN);
        manager.addSubmissionToMemory(submission("a", MAIN));
        runBackground();
        assertEquals(Collections.singletonList("a"), listed());
    }
}
