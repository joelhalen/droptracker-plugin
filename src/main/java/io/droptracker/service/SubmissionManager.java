package io.droptracker.service;

import static io.droptracker.models.submissions.SubmissionType.*;
import com.google.gson.Gson;
import com.google.gson.annotations.SerializedName;
import com.google.gson.reflect.TypeToken;
import io.droptracker.DropTrackerConfig;
import io.droptracker.api.*;
import io.droptracker.models.*;
import io.droptracker.models.api.GroupConfig;
import io.droptracker.models.submissions.*;
import io.droptracker.util.*;
import lombok.*;
import lombok.extern.slf4j.Slf4j;
import net.runelite.api.*;
import net.runelite.client.util.Filepath;
import net.runelite.client.util.Text;
import okhttp3.*;
import org.apache.commons.lang3.tuple.Pair;
import org.jetbrains.annotations.*;

import javax.imageio.ImageIO;
import javax.inject.*;
import java.awt.image.BufferedImage;
import java.io.*;
import java.lang.ref.WeakReference;
import java.lang.reflect.Type;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

@Slf4j
@Singleton
@RequiredArgsConstructor(onConstructor_ = @Inject)
public class SubmissionManager {

    private final DropTrackerConfig config;
    private final DropTrackerApi api;
    private final ChatMessageUtil chatMessageUtil;
    private final Gson gson;
    private final OkHttpClient okHttpClient;
    private final Client client;
    private final UrlManager urlManager;
    private final ScreenshotPrivacyService screenshotPrivacy;
    private final NearbyPlayerTracker nearbyPlayerTracker;
    private final ReplayRecorder replayRecorder;

    /** Thread-safe list of submissions the player has received which qualified for notifications */
    @Getter
    private final List<ValidSubmission> validSubmissions = new CopyOnWriteArrayList<>();

    /** Screenshot captures held back a game tick; drained by {@link #onGameTick()}. */
    private final Queue<Runnable> deferredCaptures = new ConcurrentLinkedQueue<>();

    /** Guards the one-frame encode memo below; see {@link #encodeForUpload(BufferedImage)}. */
    private final Object encodeLock = new Object();
    /** Weak: only there to recognise the frame, which is megabytes of raw pixels. */
    private WeakReference<BufferedImage> lastEncodedImage = new WeakReference<>(null);
    private byte[] lastEncodedBytes;
    private long lastEncodedAt;

    private final KcMilestones kcMilestones = new KcMilestones();

    /** Callback for UI updates when submissions change */
    @Setter
    private SubmissionUpdateCallback updateCallback;
    @Setter
    private boolean updatesEnabled = true;
    @Inject
    ScheduledExecutorService executor;

    /** Total GP value of drops submitted this session */
    @Getter
    private long sessionTotalValue = 0L;

    /** Debounced save handle */
    private ScheduledFuture<?> pendingSave;
    private final AtomicBoolean saveScheduled = new AtomicBoolean(false);

    /** Directory for persisting submissions */
    private static final String PERSISTENCE_FILE_PREFIX = "submissions_";
    private static final int MAX_PERSISTED_SUBMISSIONS = 50;

    /** How much memory failed submissions may hold in screenshots for a manual retry. */
    static final int MAX_FAILED_SCREENSHOT_BYTES = 20 * 1024 * 1024;

    /** The plugin's own folder; null when there is none to save in. */
    @Setter
    private Filepath dataFolder;

    /** Whose submissions are listed, and whether the ones saved earlier have been
     *  read back: until then a save would overwrite them. */
    private volatile String listedAccount;
    private volatile boolean savedOnesRead;

    /** Pending webhooks that arrived before group configs were loaded */
    private final List<PendingEvent> pendingEvents = new CopyOnWriteArrayList<>();
    private volatile boolean groupConfigsLoaded = false;

    private static final long BASE_RETRY_DELAY_MS = 1000L;

    // ========== Public Entry Points for Event Handlers ==========

    /**
     * Entry point for non-drop events (PBs, CLogs, CAs, Pets, Quests, Levels, XP, etc.)
     */
    public void sendDataToDropTracker(CustomWebhookBody webhook, SubmissionType type) {
        if (hasUnidentifiedEmbed(webhook)) {
            debugLogEventFlow("skipped", type, "no player_name");
            return;
        }
        boolean requiredScreenshot = false;
        PrivacyMode privacyMode = config.privacyMode();
        debugLogEventFlow("received", type, "useApi=" + config.useApi() + ", privacy=" + privacyMode);

        // Check if the user has this event type enabled locally
        if (type != DROP && !tracks(config, type)) {
            debugLogEventFlow("skipped", type, "embeds off");
            return;
        }
        switch (type) {
            case DROP:
                // Drops use the value-based overload; this should not be called for drops
                debugLogEventFlow("skipped", type, "wrong entrypoint");
                break;
            case KILL_TIME:
                // Raid completion times are raid data: attach the
                // authoritative raid roster. Non-raid kill times are left
                // untouched.
                if (NearbyPlayerTracker.raidTypeForSource(extractSourceName(webhook)) != null) {
                    addParticipantsField(webhook);
                }
                boolean isPb = isFieldTrue(webhook, "is_pb");
                KcMilestones.Shot milestone = milestoneShot(webhook);
                requiredScreenshot = config.screenshots() && isPb || milestone == KcMilestones.Shot.CAPTURE;
                if (!isPb) {
                    // Non-PB kill times: just send, no ValidSubmission tracking
                    debugLogEventFlow("send", type, "non-pb; screenshot=" + requiredScreenshot);
                    if (requiredScreenshot) {
                        captureAndSend(webhook, null, privacyMode);
                    } else {
                        sendWebhookDirect(webhook, sameKillImage(milestone), null);
                    }
                    return;
                }
                break;
            case LEVEL_UP:
                // Honor the "Minimum Level to Screenshot" option: only capture
                // when at least one skill reached that level (default 1 = always).
                if (config.screenshots()
                        && maxNewLevelIn(webhook) >= config.minLevelToScreenshot()) {
                    requiredScreenshot = true;
                }
                break;
            case EXPERIENCE:
            case ADVENTURE_LOG:
                // No screenshot, no extra processing
                break;
            case EXPERIENCE_UPDATE:
                // Background XP snapshot for event tracking
            case CLAN_BROADCAST:
            case CLAN_CHAT:
                // Clan relay payloads ride whichever transport the player
                // uses (API or our Discord webhooks; the webhook bot reads
                // them server-side). ClanRelayService only queues lines from
                // an opted-in clan.
            case CONFIG_SNAPSHOT:
                // Debug record of the player's settings (ConfigSnapshotHandler).
                // None of these take a screenshot, group qualification or a
                // side-panel entry: the server owns everything downstream.
                debugLogEventFlow("send", type, "direct");
                sendWebhookDirect(webhook, null, null);
                return;
            case EXPERIENCE_MILESTONE:
                // Every 1M XP past 99 is a milestone to the client; a player
                // can keep the notification and drop the screenshot (the
                // flicker every million XP was the complaint).
                requiredScreenshot = config.screenshots() && config.xpMilestoneScreenshots();
                break;
            default:
                // Collection log, combat achievements, quests, pets, deaths,
                // diaries and slayer tasks.
                requiredScreenshot = config.screenshots();
                break;
        }

        if (type != LEVEL_UP || maxNewLevelIn(webhook) >= config.videoMinLevel()) {
            replayRecorder.moment(type, webhook);
        }

        // Create ValidSubmission if the event qualifies for any group
        ValidSubmission submission = createSubmissionIfQualified(webhook, type, requiredScreenshot, 0, 0);
        debugLogEventFlow("qualification", type, "screenshot=" + requiredScreenshot);

        if (requiredScreenshot) {
            captureAndSend(webhook, submission, privacyMode);
        } else {
            sendWebhookDirect(webhook, null, submission);
        }
    }

    /**
     * Highest {@code *_new_level} field value across the webhook's embeds.
     * Level-up embeds carry one such field per levelled skill; used to honor
     * the "Minimum Level to Screenshot" config option. Returns 0 when no
     * level fields are present.
     */
    /** The per-type embed switches in the plugin config. */
    private static final Map<SubmissionType, Predicate<DropTrackerConfig>> EMBED_TOGGLES = Map.of(
        KILL_TIME, DropTrackerConfig::pbEmbeds,
        COLLECTION_LOG, DropTrackerConfig::clogEmbeds,
        COMBAT_ACHIEVEMENT, DropTrackerConfig::caEmbeds,
        LEVEL_UP, DropTrackerConfig::levelEmbed,
        QUEST_COMPLETION, DropTrackerConfig::questsEmbed,
        PET, DropTrackerConfig::petEmbeds,
        DEATH, DropTrackerConfig::deathEmbeds,
        DIARY, DropTrackerConfig::diaryEmbeds,
        SLAYER_TASK, DropTrackerConfig::slayerEmbeds,
        EXPERIENCE_MILESTONE, DropTrackerConfig::xpMilestoneEmbeds);

    /** Whether the player has this kind of submission turned on under Tracking. */
    public static boolean tracks(DropTrackerConfig config, SubmissionType type) {
        Predicate<DropTrackerConfig> on = type == DROP ? DropTrackerConfig::lootEmbeds : EMBED_TOGGLES.get(type);
        return on == null || on.test(config);
    }

    private int maxNewLevelIn(CustomWebhookBody webhook) {
        int max = 0;
        if (webhook == null || webhook.getEmbeds() == null) {
            return max;
        }
        for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
            for (CustomWebhookBody.Field field : embed.getFields()) {
                if (field.getName() != null && field.getName().endsWith("_new_level")) {
                    try {
                        max = Math.max(max, Integer.parseInt(field.getValue().trim()));
                    } catch (NumberFormatException ignored) {
                        // non-numeric level field; skip
                    }
                }
            }
        }
        return max;
    }

    /**
     * Entry point for drop events (value-based qualification)
     */
    public void sendDataToDropTracker(CustomWebhookBody customWebhookBody, long totalValue, long singleValue, boolean valueModified) {
        if (hasUnidentifiedEmbed(customWebhookBody)) {
            debugLogEventFlow("skipped", DROP, "no player_name");
            return;
        }
        if (!config.lootEmbeds()) {
            debugLogEventFlow("skipped", DROP, "embeds off");
            return;
        }

        addParticipantsField(customWebhookBody);

        KcMilestones.Shot milestone = milestoneShot(customWebhookBody);
        boolean requiredScreenshot = (config.screenshots() && totalValue > config.screenshotValue()) || valueModified
                || milestone == KcMilestones.Shot.CAPTURE;
        debugLogEventFlow("received", DROP, "total=" + totalValue + ", single=" + singleValue
                + ", modified=" + valueModified + ", screenshot=" + requiredScreenshot
                + ", threshold=" + config.screenshotValue() + ", privacy=" + config.privacyMode());

        if (totalValue >= config.videoDropValue() || valueModified && config.videoUntradeables()) {
            replayRecorder.moment(DROP, customWebhookBody);
        }

        // Create ValidSubmission if the drop qualifies for any group
        ValidSubmission submission = createSubmissionIfQualified(customWebhookBody, DROP, requiredScreenshot, totalValue, singleValue);

        // Update session value statistics
        this.sessionTotalValue += totalValue;
        if (submission != null) {
            submission.setTotalValue(totalValue);
        }

        if (requiredScreenshot) {
            captureAndSend(customWebhookBody, submission, config.privacyMode());
        } else {
            sendWebhookDirect(customWebhookBody, sameKillImage(milestone), submission);
        }
    }

    /**
     * Whether this kill's post in one of the player's groups will want a
     * picture (see {@link KcMilestones}). Judged on the count the submission
     * itself carries, and never with screenshots turned off: unlike an event's
     * proof, this one is only for show. The server announces main-world kills only.
     */
    private KcMilestones.Shot milestoneShot(CustomWebhookBody webhook) {
        if (!config.screenshots() || !WorldTypes.MAIN.equals(getWorldTypeName())) {
            return KcMilestones.Shot.NONE;
        }
        String source = extractSourceName(webhook);
        int kc = 0;
        // A kill time's source is the game's own count line.
        Pair<String, Integer> line = source == null ? null : NpcUtilities.parseBossCount(source).orElse(null);
        if (line != null) {
            source = line.getLeft();
            kc = line.getRight();
        } else {
            for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
                for (CustomWebhookBody.Field field : embed.getFields()) {
                    if ("killcount".equals(field.getName())) {
                        kc = Integer.parseInt(field.getValue());
                    }
                }
            }
        }
        return kcMilestones.check(client.getAccountHash(), source, kc, api.getGroupConfigs(), System.currentTimeMillis());
    }

    /** The picture just taken of this same kill, for its other submission; else null. */
    private byte[] sameKillImage(KcMilestones.Shot shot) {
        synchronized (encodeLock) {
            return shot == KcMilestones.Shot.REUSE
                    && System.currentTimeMillis() - lastEncodedAt <= KcMilestones.SAME_KILL_MS ? lastEncodedBytes : null;
        }
    }

    /**
     * The submission's source name from its embed fields: {@code source} on
     * drop embeds, {@code boss_name} on kill-time embeds. Null when absent.
     */
    private String extractSourceName(CustomWebhookBody webhook) {
        if (webhook == null || webhook.getEmbeds() == null) {
            return null;
        }
        for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
            if (embed == null) {
                continue;
            }
            for (CustomWebhookBody.Field field : embed.getFields()) {
                if (field == null || field.getName() == null) {
                    continue;
                }
                if ("source".equalsIgnoreCase(field.getName()) || "boss_name".equalsIgnoreCase(field.getName())) {
                    return field.getValue();
                }
            }
        }
        return null;
    }

    /**
     * Last line of defence for the identity fix: a submission whose
     * {@code player_name} is present but blank cannot be attributed to anyone,
     * and the backend rejects it anyway. Handlers already skip these at the
     * source; this stops a future path from reintroducing a nameless — or
     * worse, invented — submission by accident. Embeds that carry no
     * {@code player_name} at all (the adventure log names its field
     * {@code player}) are left alone.
     */
    @VisibleForTesting
    static boolean hasUnidentifiedEmbed(CustomWebhookBody webhook) {
        if (webhook == null || webhook.getEmbeds() == null) {
            return false;
        }
        for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
            if (embed == null || embed.getFields() == null) {
                continue;
            }
            for (CustomWebhookBody.Field field : embed.getFields()) {
                if (field == null || !"player_name".equalsIgnoreCase(field.getName())) {
                    continue;
                }
                if (PlayerIdentity.isMissingName(field.getValue())) {
                    return true;
                }
            }
        }
        return false;
    }

    private void addParticipantsField(CustomWebhookBody webhook) {
        if (webhook == null || webhook.getEmbeds() == null) {
            return;
        }

        // Raid-sourced submissions get the authoritative raid roster; anything
        // else gets a plain proximity scan (see NearbyPlayerTracker).
        String sourceName = extractSourceName(webhook);
        boolean raidSourced = NearbyPlayerTracker.raidTypeForSource(sourceName) != null;
        NearbyPlayerTracker.NearbyPlayerTrace trace = nearbyPlayerTracker.getParticipantsTrace(sourceName, 20);
        List<String> members = trace.getNearbyPlayers();
        String membersValue = String.join(",", members);
        int added = 0;

        for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
            if (embed == null) {
                continue;
            }

            boolean hasMembersField = false;
            boolean hasPartySizeField = false;
            for (CustomWebhookBody.Field field : embed.getFields()) {
                if (field == null || field.getName() == null) {
                    continue;
                }
                if ("nearby_players".equalsIgnoreCase(field.getName())
                        || "members".equalsIgnoreCase(field.getName())) {
                    hasMembersField = true;
                }
                if ("raid_party_size".equalsIgnoreCase(field.getName())) {
                    hasPartySizeField = true;
                }
            }

            // Discord rejects embed fields with empty values, so omit the field
            // entirely when no players are nearby rather than sending a sentinel.
            if (!hasMembersField && !membersValue.isEmpty()) {
                embed.addField("nearby_players", membersValue, false);
                added++;
            }

            // Raid submissions carry the evidence behind the participant list,
            // not just the list: the party size the game itself reported and
            // which source produced the roster. The server cross-checks the
            // list against these, so a roster bug (or a stale client) can no
            // longer credit people who were never in the raid — a proven solo
            // (raid_party_size=1, roster_source=solo) is never split.
            if (raidSourced && !hasPartySizeField) {
                if (trace.getRaidPartySize() > 0) {
                    embed.addField("raid_party_size", String.valueOf(trace.getRaidPartySize()), false);
                }
                if (trace.getRosterSource() != null && !trace.getRosterSource().isEmpty()) {
                    embed.addField("roster_source", trace.getRosterSource(), false);
                }
                // Where the loot was claimed: inside the raid, or outside it
                // while still in a RuneLite party. Outside and alone is how a
                // leaver claims a team's chest as a solo (points rule, 2026-11).
                embed.addField("in_raid", String.valueOf(nearbyPlayerTracker.isInsideRaid()), false);
                embed.addField("in_party", String.valueOf(trace.isInParty()), false);
            }
        }

        debugLogEventFlow("nearby-trace", null, "nearby_players added to " + added + " embeds, raid=" + raidSourced);
    }

    // ========== Unified Qualification Logic ==========

    /**
     * Checks all group configurations to determine if this event qualifies for tracked notifications.
     * Creates a single ValidSubmission covering all qualifying groups, or returns null if none qualify.
     */
    private ValidSubmission createSubmissionIfQualified(
            CustomWebhookBody webhook, SubmissionType type,
            boolean hasScreenshot, long totalValue, long singleValue) {

        if (!config.useApi()) {
            debugLogEventFlow("qualification", type, "useApi=false");
            return null;
        }

        // Keep configs warm; the refresh is rate-limited and fully async (previously this
        // happened as a hidden side effect of getGroupConfigs()).
        api.refreshGroupConfigsAsync();
        List<GroupConfig> groupConfigs = api.getGroupConfigs();

        // If group configs haven't loaded yet, queue the event for later evaluation
        if (groupConfigs == null || groupConfigs.isEmpty()) {
            if (!groupConfigsLoaded) {
                pendingEvents.add(new PendingEvent(webhook, type, hasScreenshot, totalValue, singleValue));
            }
            debugLogEventFlow("qualification", type, "no group configs; queued=" + !groupConfigsLoaded);
            return null;
        }

        ValidSubmission submission = null;

        for (GroupConfig groupConfig : groupConfigs) {
            String failReason = getQualificationFailureReason(type, groupConfig, hasScreenshot, totalValue, singleValue);
            if (failReason != null) {
                debugLogEventFlow("qualification", type, "skip group=" + groupConfig.getGroupId() + ": " + failReason);
                continue;
            }

            if (submission == null) {
                submission = new ValidSubmission(webhook, groupConfig.getGroupId(), type);
                addSubmissionToMemory(submission);
            } else {
                submission.addGroupId(groupConfig.getGroupId());
            }
        }
        debugLogEventFlow("qualification", type, summarizeSubmission(submission));
        return submission;
    }

    /**
     * Returns null when the event qualifies, otherwise a concise reason it was excluded.
     */
    private String getQualificationFailureReason(SubmissionType type, GroupConfig groupConfig,
                                                 boolean hasScreenshot, long totalValue, long singleValue) {
        // If the group requires screenshots and we don't have one, skip
        if (groupConfig.isOnlyScreenshots() && !hasScreenshot) {
            return "group requires screenshot";
        }

        switch (type) {
            case DROP:
                if (!groupConfig.isSendDrops()) return "group sendDrops=false";
                if (totalValue < groupConfig.getMinimumDropValue()) {
                    return "totalValue(" + totalValue + ") < groupMin(" + groupConfig.getMinimumDropValue() + ")";
                }
                // Check stacked items: if group doesn't allow stacked and total > single, skip
                if (!groupConfig.isSendStackedItems() && totalValue > singleValue && singleValue > 0) {
                    return "stacked item and group sendStackedItems=false";
                }
                return null;

            case KILL_TIME:
                return groupConfig.isSendPbs() ? null : "group sendPbs=false";

            case COLLECTION_LOG:
                return groupConfig.isSendClogs() ? null : "group sendClogs=false";

            case COMBAT_ACHIEVEMENT:
                return groupConfig.isSendCAs() ? null : "group sendCAs=false";

            case LEVEL_UP:
                return groupConfig.isSendXP() ? null : "group sendXP=false";

            case QUEST_COMPLETION:
                return groupConfig.isSendQuests() ? null : "group sendQuests=false";

            case PET:
                return groupConfig.isSendPets() ? null : "group sendPets=false";

            case DEATH:
                return groupConfig.isSendDeaths() ? null : "group sendDeaths=false";

            case DIARY:
                return groupConfig.isSendDiaries() ? null : "group sendDiaries=false";

            case SLAYER_TASK:
                // Sent regardless; groups have no slayer notifications yet, so
                // the only group a completion means anything to is one whose
                // live event may count it.
                return groupConfig.isActiveEvent() ? null : "no active event in group";

            case EXPERIENCE:
            case EXPERIENCE_MILESTONE:
                // XP events typically don't create group notifications,
                // but respect the group config if present
                return groupConfig.isSendXP() ? null : "group sendXP=false";

            case EXPERIENCE_UPDATE:
                // Snapshot syncs are sent directly and never tracked per-group
                return "experience snapshots are not tracked per-group";

            case ADVENTURE_LOG:
                // Adventure log currently has no group-level toggle
                return "adventure log unsupported for group notifications";

            default:
                return "unsupported submission type";
        }
    }

    // ========== Send Logic ==========

    /**
     * Sends a webhook directly (with optional screenshot and ValidSubmission tracking).
     * This is the single send method -- the ValidSubmission is passed through, not looked up.
     *
     * @param webhook The webhook body to send
     * @param screenshot Optional JPEG screenshot bytes
     * @param submission Optional ValidSubmission for status tracking
     */
    private void sendWebhookDirect(CustomWebhookBody webhook, byte[] screenshot, ValidSubmission submission) {
        String worldTypeName = getWorldTypeName();

        debugLogFlow("send", submission, "world=" + worldTypeName + ", image=" + (screenshot != null)
                + ", " + summarizeSubmission(submission));

        if (submission != null) {
            submission.markAsSending();
            if (screenshot != null) {
                submission.setScreenshotData(screenshot);
            }
            submissionsChanged();
        }

        // Inject world_type into every embed so the server can distinguish main-game vs. temporary world submissions
        for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
            embed.addField("world_type", worldTypeName, true);
        }

        sendWebhookWithRetry(webhook, screenshot, 0, submission);
    }

    /**
     * Tells the server a player has just logged out, on whichever transport
     * the player uses (the API, or our Discord webhooks, which the server
     * reads), so their hiscores entry is read while it is fresh.
     *
     * <p>Built from an identity the caller remembered, because by the time
     * the game reports a logout the client can no longer name the player. One
     * attempt and no retry: it is only worth sending now, and the server has
     * a slower way of noticing on its own.
     *
     * @return a future that completes when the request has finished, either
     *         way, so a closing client can wait for it.
     */
    public CompletableFuture<Void> sendLogout(String playerName, long accountHash, String pluginVersion) {
        CompletableFuture<Void> done = new CompletableFuture<>();
        HttpUrl url;
        try {
            url = config.useApi() ? HttpUrl.parse(api.getApiUrl() + "/webhook") : UrlManager.getRandomEndpoint();
        } catch (Exception e) {
            done.complete(null);
            return done;
        }
        if (url == null || !urlManager.isValidDiscordWebhookUrl(url)) {
            done.complete(null);
            return done;
        }
        CustomWebhookBody webhook = new CustomWebhookBody();
        webhook.setContent("DropTracker Event");
        CustomWebhookBody.Embed embed = new CustomWebhookBody.Embed();
        embed.setTitle("Logout");
        embed.addField("type", "logout", true);
        embed.addField("player_name", playerName, true);
        embed.addField("acc_hash", String.valueOf(accountHash), true);
        embed.addField("p_v", pluginVersion, true);
        embed.addField("guid", System.currentTimeMillis() / 1000L + "-" + accountHash + "-"
                + ThreadLocalRandom.current().nextLong(Long.MAX_VALUE), true);
        embed.addField("world_type", WorldTypes.MAIN, true);
        webhook.getEmbeds().add(embed);

        Request request = new Request.Builder().url(url)
                .post(new MultipartBody.Builder().setType(MultipartBody.FORM)
                        .addFormDataPart("payload_json", gson.toJson(webhook)).build())
                .build();
        okHttpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(@NotNull Call call, @NotNull IOException e) {
                done.complete(null);
            }

            @Override
            public void onResponse(@NotNull Call call, @NotNull Response response) {
                response.close();
                done.complete(null);
            }
        });
        return done;
    }

    private void sendWebhookWithRetry(CustomWebhookBody webhook, byte[] screenshot, int attempt, ValidSubmission submission) {

        MultipartBody.Builder requestBodyBuilder = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("payload_json", gson.toJson(webhook));

        if (screenshot != null) {
            String mimeType = detectImageMimeType(screenshot);
            String filename = mimeType.equals("image/png") ? "image.png" : "image.jpeg";
            requestBodyBuilder.addFormDataPart("file", filename,
                    RequestBody.create(MediaType.parse(mimeType), screenshot));
        }

        MultipartBody requestBody = requestBodyBuilder.build();

        HttpUrl url;
        if (!config.useApi()) {
            try {
                url = UrlManager.getRandomEndpoint();
                debugLogFlow("dispatch", submission, "webhook, attempt=" + attempt);
            } catch (Exception e) {
                debugLogFlow("failed", submission, "no webhook endpoint: " + e.getMessage());
                markFailed(submission, "No webhook endpoint");
                return;
            }
        } else {
            url = HttpUrl.parse(api.getApiUrl() + "/webhook");
            debugLogFlow("dispatch", submission, "api, attempt=" + attempt + ", url=" + url);
        }
        // Both branches build on a hardcoded base, so this is defence in depth rather
        // than a real gate. Log only the host: a webhook URL's path is a credential.
        if (url == null || !urlManager.isValidDiscordWebhookUrl(url)) {
            String host = url == null ? "(unparseable)" : url.host();
            debugLogFlow("failed", submission, "invalid host: " + host);
            markFailed(submission, "Invalid address");
            return;
        }

        Request request = new Request.Builder()
                .url(url)
                .post(requestBody)
                .build();

        okHttpClient.newCall(request).enqueue(new Callback() {
            @Override
            public void onFailure(@NotNull Call call, @NotNull IOException e) {
                debugLogFlow("retry", submission, "attempt=" + attempt + ": " + e.getMessage());
                scheduleRetryOrFail(webhook, screenshot, submission, attempt, e);
            }

            @Override
            public void onResponse(@NotNull Call call, @NotNull Response response) throws IOException {
                try (ResponseBody body = response.body()) {
                    if (config.useApi()) {
                        api.lastCommunicationTime = (int) (System.currentTimeMillis() / 1000);
                        if (body != null) {
                            try {
                                String bodyString = body.string();
                                if (!bodyString.isEmpty()) {
                                    ApiResponse apiResponse = gson.fromJson(bodyString, ApiResponse.class);
                                    if (apiResponse != null) {
                                        String noticeMessage = apiResponse.getNotice();
                                        if (noticeMessage != null && !noticeMessage.isEmpty() && config.receiveInGameMessages()) {
                                            chatMessageUtil.sendChatMessage(noticeMessage);
                                        }
                                        String updateMessage = apiResponse.getRankUpdate();
                                        if (updateMessage != null && !updateMessage.isEmpty() && config.receiveInGameMessages()) {
                                            chatMessageUtil.sendChatMessage(updateMessage);
                                        }
                                    }
                                }
                            } catch (Exception e) {
                                log.debug("Failed to parse API response: {}", e.getMessage());
                            }
                        }
                    }

                    if (!response.isSuccessful()) {
                        int code = response.code();
                        debugLogFlow("response", submission, "HTTP " + code + " " + response.message() + ", attempt=" + attempt);

                        if (code == 400 || code == 401 || code == 403) {
                            markFailed(submission, "HTTP " + code);
                            return;
                        }

                        if (code == 404) {
                            executor.submit(() -> {
                                try {
                                    urlManager.fetchNewList();
                                } catch (Exception ex) {
                                    log.debug("Failed to fetch new webhook list: {}", ex.getMessage());
                                }
                            });
                        }

                        scheduleRetryOrFail(webhook, screenshot, submission, attempt, new IOException("HTTP " + code + ": " + response.message()));
                        return;
                    }

                    // Success
                    if (submission != null) {
                        submission.markAsSuccess();
                        submissionsChanged();
                    }
                    debugLogFlow("response", submission, "ok, attempt=" + attempt + ", " + summarizeSubmission(submission));

                    // Check if the API has already processed this submission
                    if (config.useApi() && submission != null && submission.getUuid() != null && !submission.getUuid().isEmpty()) {
                        executor.submit(() -> {
                            try {
                                boolean processed = api.checkSubmissionProcessed(submission.getUuid());
                                if (processed) {
                                    submission.markAsProcessed();
                                    submissionsChanged();
                                    debugLogFlow("processed", submission, submission.getUuid());
                                }
                            } catch (IOException e) {
                                debugLogFlow("processed", submission, "check failed: " + e.getMessage());
                            }
                        });
                    }
                }
            }
        });
    }

    private void scheduleRetryOrFail(CustomWebhookBody webhook, byte[] screenshot, ValidSubmission submission, int attempt, Throwable e) {
        int maxAttempts = 10;
        if (attempt < maxAttempts) {
            long delay = BASE_RETRY_DELAY_MS * (1L << Math.min(attempt, 16));
            if (submission != null) {
                submission.markAsRetrying();
                submissionsChanged();
            }
            executor.schedule(() -> sendWebhookWithRetry(webhook, screenshot, attempt + 1, submission), delay, TimeUnit.MILLISECONDS);
            debugLogFlow("retry", submission, "in " + delay + "ms, attempt " + (attempt + 1) + "/" + maxAttempts
                + (e != null ? ": " + e.getMessage() : ""));
        } else {
            markFailed(submission, e != null && e.getMessage() != null ? e.getMessage() : "Retry limit reached");
            log.warn("Exhausted retry attempts when sending webhook");
            debugLogFlow("failed", submission, "gave up: " + (e != null ? e.getMessage() : null));
        }
    }

    private void markFailed(ValidSubmission submission, String reason) {
        if (submission == null) {
            return;
        }
        submission.markAsFailed(reason);
        trimFailedScreenshots();
        submissionsChanged();
    }

    /**
     * Failed submissions keep their screenshot so a manual retry can still send
     * proof. Past the limit the oldest ones lose theirs; they can still be
     * retried, without the image. The newest always keeps its own.
     */
    private synchronized void trimFailedScreenshots() {
        List<ValidSubmission> newestFirst = new ArrayList<>(validSubmissions);
        Collections.reverse(newestFirst);
        long held = 0;
        for (ValidSubmission s : newestFirst) {
            byte[] screenshot = s.getScreenshotData();
            if (screenshot == null || s.getStatus() != SubmissionStatus.FAILED) {
                continue;
            }
            if (held > 0 && held + screenshot.length > MAX_FAILED_SCREENSHOT_BYTES) {
                s.setScreenshotData(null);
            } else {
                held += screenshot.length;
            }
        }
    }

    // ========== Capture (Screenshot) ==========

    /**
     * Runs any screenshot captures held back a game tick. Called from the
     * plugin's {@code onGameTick} ahead of its tracking check: a capture is
     * only ever queued for a submission that already qualified, so draining
     * unconditionally keeps a mid-flight tracking toggle from stranding it
     * here and firing a stale frame whenever tracking resumes.
     */
    public void onGameTick() {
        Runnable capture;
        while ((capture = deferredCaptures.poll()) != null) {
            try {
                capture.run();
            } catch (Exception e) {
                log.debug("Deferred screenshot capture failed", e);
            }
        }
    }

    private void captureAndSend(CustomWebhookBody webhook, ValidSubmission submission, PrivacyMode privacyMode) {
        // Sources that announce loot a tick late would otherwise be
        // photographed before their own drop message (issue #48).
        String source = extractSourceName(webhook);
        if (NpcUtilities.needsDeferredScreenshot(source)) {
            debugLogFlow("capture", submission, "deferred a tick: " + source);
            deferredCaptures.add(() -> captureNow(webhook, submission, privacyMode));
            return;
        }
        captureNow(webhook, submission, privacyMode);
    }

    /**
     * Captures a single screenshot and sends the webhook with it.
     *
     * @param webhook The webhook body to send after capture
     * @param submission Optional ValidSubmission for tracking
     * @param privacyMode What to hide from the frame before it is captured
     */
    private void captureNow(CustomWebhookBody webhook, ValidSubmission submission, PrivacyMode privacyMode) {

        screenshotPrivacy.capture(privacyMode, bufferedImage -> {
            // PNG/JPEG encoding can take hundreds of ms for large frames; keep it
            // off the frame-listener thread so the client doesn't stall.
            executor.submit(() -> {
                if (bufferedImage == null) {
                    // No frame could be captured with the player's privacy mode
                    // applied. Send the submission without proof rather than lose
                    // it — an unhidden frame is never the fallback.
                    debugLogFlow("capture", submission, "no frame; sending without");
                    sendWebhookDirect(webhook, null, submission);
                    return;
                }

                byte[] imageBytes = null;
                try {
                    imageBytes = encodeForUpload(bufferedImage);
                } catch (IOException e) {
                    log.error("Error converting image to byte array", e);
                }
                debugLogFlow("capture", submission, "bytes=" + (imageBytes != null ? imageBytes.length : 0));
                sendWebhookDirect(webhook, imageBytes, submission);
            });
        });
    }

    /**
     * Encodes a captured frame for upload, remembering the last one.
     *
     * <p>ScreenshotPrivacyService hands the same frame to every submission that a
     * single moment produced — a drop and the collection log slot it filled share
     * one capture — so without this the identical image is compressed once per
     * submission. Encoding is the expensive half of a screenshot, so the second
     * caller waits on the lock and leaves with the bytes the first one produced.
     */
    private byte[] encodeForUpload(BufferedImage bufferedImage) throws IOException {
        synchronized (encodeLock) {
            if (bufferedImage == lastEncodedImage.get() && lastEncodedBytes != null) {
                return lastEncodedBytes;
            }

            // Compression off = always lossless, whatever the size.
            int thresholdBytes = config.compressImages()
                ? config.imageCompressionThresholdKb() * 1024
                : Integer.MAX_VALUE;
            byte[] pngBytes = encodeImage(bufferedImage, "png");
            byte[] imageBytes = thresholdBytes > 0 && pngBytes.length <= thresholdBytes
                // PNG is within the threshold — send lossless
                ? pngBytes
                // PNG exceeds threshold (or threshold is 0) — compress to JPEG
                : encodeImage(bufferedImage, "jpeg");

            lastEncodedImage = new WeakReference<>(bufferedImage);
            lastEncodedBytes = imageBytes;
            lastEncodedAt = System.currentTimeMillis();
            return imageBytes;
        }
    }

    private static byte[] encodeImage(BufferedImage bufferedImage, String format) throws IOException {
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        ImageIO.write(bufferedImage, format, byteArrayOutputStream);
        return byteArrayOutputStream.toByteArray();
    }

    /**
     * Detects image MIME type from magic bytes.
     * PNG files begin with 0x89 P N G; all others are treated as JPEG.
     */
    private static String detectImageMimeType(byte[] bytes) {
        if (bytes != null && bytes.length >= 4
                && bytes[0] == (byte) 0x89 && bytes[1] == 0x50
                && bytes[2] == 0x4E && bytes[3] == 0x47) {
            return "image/png";
        }
        return "image/jpeg";
    }

    // ========== Submission Management ==========

    public void addSubmissionToMemory(ValidSubmission validSubmission) {
        // Prune oldest processed submissions to stay within limits
        while (validSubmissions.size() >= MAX_PERSISTED_SUBMISSIONS) {
            // Prefer removing oldest processed submission first
            ValidSubmission toRemove = null;
            for (ValidSubmission s : validSubmissions) {
                if (s.getStatus() == SubmissionStatus.PROCESSED) {
                    toRemove = s;
                    break;
                }
            }
            if (toRemove != null) {
                validSubmissions.remove(toRemove);
            } else {
                // Remove the oldest submission regardless
                validSubmissions.remove(0);
            }
        }
        validSubmissions.add(validSubmission);
        submissionsChanged();
    }

    /**
     * Retry a failed submission using the stored webhook data
     */
    public void retrySubmission(ValidSubmission validSubmission) {
        if (validSubmission == null || validSubmission.getOriginalWebhook() == null) {
            log.warn("Cannot retry submission: missing webhook data");
            return;
        }
        validSubmission.markAsRetrying();
        submissionsChanged();
        // Use stored screenshot data if available
        byte[] screenshot = validSubmission.getScreenshotData();
        sendWebhookWithRetry(validSubmission.getOriginalWebhook(), screenshot, 0, validSubmission);
    }

    /**
     * Remove a submission from the list (e.g., when user dismisses it)
     */
    public void removeSubmission(ValidSubmission validSubmission) {
        validSubmissions.remove(validSubmission);
        submissionsChanged();
    }

    // ========== Statistics (derived from list) ==========

    /**
     * Count of all submissions that qualified for group notifications this session
     */
    public int getTotalSubmissions() {
        return validSubmissions.size();
    }

    /**
     * Count of submissions that were successfully sent or processed
     */
    public int getNotificationsSent() {
        int count = 0;
        for (ValidSubmission s : validSubmissions) {
            if (s.getStatus() == SubmissionStatus.SENT || s.getStatus() == SubmissionStatus.PROCESSED) {
                count++;
            }
        }
        return count;
    }

    /**
     * Count of submissions that failed
     */
    public int getFailedSubmissions() {
        int count = 0;
        for (ValidSubmission s : validSubmissions) {
            if (s.getStatus() == SubmissionStatus.FAILED) {
                count++;
            }
        }
        return count;
    }

    /**
     * Total GP value of drops submitted (session-only, not derived from list because
     * non-qualifying drops also contribute to GP value)
     */
    public long getTotalValue() {
        return sessionTotalValue;
    }

    // ========== Pending Status Polling ==========

    /**
     * Poll the API to update statuses of pending submissions. All pending uuids are
     * checked with a single batch POST /check per tick; if the batch form is
     * unavailable (older custom API endpoints), it falls back to per-uuid checks for
     * that tick. A "pending" result is a normal long-lived state - submissions stay
     * pending until the API processes them or the retry logic marks them failed.
     */
    public void checkPendingStatuses() {
        if (!config.useApi()) {
            return;
        }
        executor.submit(() -> {
            try {
                List<ValidSubmission> pending = new ArrayList<>();
                List<String> uuids = new ArrayList<>();
                for (ValidSubmission submission : validSubmissions) {
                    SubmissionStatus status = submission.getStatus();
                    if (status == null || status.isTerminal()) {
                        continue;
                    }
                    String uuid = submission.getUuid();
                    if (uuid == null || uuid.isEmpty()) {
                        continue;
                    }
                    pending.add(submission);
                    uuids.add(uuid);
                }
                if (pending.isEmpty()) {
                    return;
                }

                boolean changed = false;
                java.util.Map<String, Boolean> results = api.checkSubmissionsProcessed(uuids);
                for (ValidSubmission submission : pending) {
                    if (Boolean.TRUE.equals(results.get(submission.getUuid()))) {
                        submission.markAsProcessed();
                        changed = true;
                    }
                }

                if (changed) {
                    submissionsChanged();
                }
            } catch (Exception e) {
                log.debug("Error while checking pending statuses: {}", e.getMessage());
            }
        });
    }

    /**
     * Check if there are any submissions in active (non-terminal) states
     */
    public boolean hasActiveSubmissions() {
        for (ValidSubmission submission : validSubmissions) {
            SubmissionStatus status = submission.getStatus();
            if (status != null && status.isActive()) {
                return true;
            }
        }
        return false;
    }

    // ========== Group Config Loading Notification ==========

    /**
     * Called when group configs have been loaded. Re-evaluates any events that were
     * queued while configs were unavailable.
     */
    public void onGroupConfigsLoaded() {
        this.groupConfigsLoaded = true;
        if (pendingEvents.isEmpty()) {
            return;
        }

        debugLogEventFlow("qualification", null, "configs loaded; replaying " + pendingEvents.size());
        List<PendingEvent> toProcess = new ArrayList<>(pendingEvents);
        pendingEvents.clear();

        for (PendingEvent event : toProcess) {
            // Re-run qualification now that configs are available
            createSubmissionIfQualified(event.webhook, event.type, event.hasScreenshot, event.totalValue, event.singleValue);
        }

        if (!validSubmissions.isEmpty()) {
            submissionsChanged();
        }
    }

    // ========== Persistence ==========

    /**
     * Save current submissions to disk. This is debounced to avoid excessive I/O.
     */
    private void schedulePersistence() {
        if (executor == null) {
            return;
        }
        if (saveScheduled.compareAndSet(false, true)) {
            pendingSave = executor.schedule(() -> {
                saveScheduled.set(false);
                persistSubmissions();
            }, 2, TimeUnit.SECONDS);
        }
    }

    private void persistSubmissions() {
        // In this order: a switch marks the new list as unread before it names the account.
        String account = listedAccount;
        if (savedOnesRead && account != null) {
            writeSubmissions(account, new ArrayList<>(validSubmissions));
        }
    }

    private void writeSubmissions(String accountHash, List<ValidSubmission> submissions) {
        try {
            Filepath file = getSubmissionFile(accountHash);
            file.getParent().createDirectories();

            List<ValidSubmission> toSave = new ArrayList<>();
            for (ValidSubmission s : submissions) {
                if (toSave.size() < MAX_PERSISTED_SUBMISSIONS && !belongsToAnother(s, accountHash)) {
                    toSave.add(s);
                }
            }

            String json = gson.newBuilder().setPrettyPrinting().create().toJson(toSave);
            file.write(json);
            debugLogEventFlow("persistence", null, "saved " + toSave.size() + " for " + accountHash);
        } catch (Exception e) {
            log.debug("Failed to persist submissions: {}", e.getMessage());
        }
    }

    /**
     * Makes the list that of the given account: saves and puts away the previous
     * account's submissions, then reads this one's back from disk. Does nothing
     * for the account already listed, so a relog or hop keeps the list as it is.
     */
    public void loadSubmissions(String accountHash) {
        if (accountHash == null || accountHash.isEmpty() || "-1".equals(accountHash) || accountHash.equals(listedAccount)) {
            return;
        }

        if (listedAccount != null) {
            // Waiting for group configs, which are now this account's.
            pendingEvents.clear();
        }
        String previous = savedOnesRead ? listedAccount : null;
        List<ValidSubmission> theirs = new ArrayList<>(validSubmissions);
        synchronized (validSubmissions) {
            savedOnesRead = false;
            listedAccount = accountHash;
            // What this account got in the moment before this call stays.
            validSubmissions.removeIf(s -> !accountHash.equals(s.getAccountHash()));
        }
        notifyUpdateCallback();

        executor.submit(() -> {
            if (previous != null) {
                writeSubmissions(previous, theirs);
            }
            readSubmissions(accountHash);
        });
    }

    private void readSubmissions(String accountHash) {
        List<ValidSubmission> loaded = null;
        try {
            Filepath file = getSubmissionFile(accountHash);
            if (file.exists()) {
                Type listType = new TypeToken<List<ValidSubmission>>() {}.getType();
                try (Reader reader = file.openBufferedReader()) {
                    loaded = gson.fromJson(reader, listType);
                }
            }
        } catch (Exception e) {
            log.debug("Failed to load persisted submissions: {}", e.getMessage());
        }

        synchronized (validSubmissions) {
            if (!accountHash.equals(listedAccount)) {
                return; // Switched again in the meantime.
            }
            List<ValidSubmission> kept = new ArrayList<>();
            for (ValidSubmission s : loaded != null ? loaded : Collections.<ValidSubmission>emptyList()) {
                // Older versions could save another account's submissions in this file.
                if (s == null || belongsToAnother(s, accountHash) || findByUuid(s.getUuid()) != null) {
                    continue;
                }
                // Fix null status from old persistence format
                if (s.getStatus() == null) {
                    s.markAsFailed("Unknown state after restart");
                }
                kept.add(s);
            }
            validSubmissions.addAll(0, kept);
            savedOnesRead = true;
        }
        debugLogEventFlow("persistence", null, "listing " + validSubmissions.size() + " for " + accountHash);
        submissionsChanged();
    }

    /** False when it is not known whose it is: older files can hold a player name in place of the hash. */
    private static boolean belongsToAnother(ValidSubmission s, String accountHash) {
        String owner = s.getAccountHash();
        return owner != null && owner.matches("-?\\d+") && !owner.equals(accountHash);
    }

    private Filepath getSubmissionFile(String accountHash) throws IOException {
        if (dataFolder == null) {
            throw new IOException("no data folder");
        }
        return dataFolder.joinSegment(PERSISTENCE_FILE_PREFIX + accountHash + ".json");
    }

    private ValidSubmission findByUuid(String uuid) {
        if (uuid == null) return null;
        for (ValidSubmission s : validSubmissions) {
            if (uuid.equals(s.getUuid())) {
                return s;
            }
        }
        return null;
    }

    // ========== Utilities ==========

    /**
     * The current world's type for submission tagging (see {@link WorldTypes}).
     * Submissions from all world types are sent to the server; this field lets the
     * server separate main-game data from temporary-world data.
     */
    private String getWorldTypeName() {
        return WorldTypes.submissionName(client.getWorldType());
    }

    public String sanitize(String str) {
        if (str == null || str.isEmpty())
            return "";
        return Text.removeTags(ChatMessageUtil.expandTagVariables(str).replace("<br>", "\n")).replace('\u00A0', ' ').trim();
    }

    /**
     * Check if a specific embed field has value "true"
     */
    private boolean isFieldTrue(CustomWebhookBody webhook, String fieldName) {
        if (webhook == null || webhook.getEmbeds() == null) return false;
        for (CustomWebhookBody.Embed embed : webhook.getEmbeds()) {
            for (CustomWebhookBody.Field field : embed.getFields()) {
                if (field.getName().equalsIgnoreCase(fieldName)
                        && field.getValue().equalsIgnoreCase("true")) {
                    return true;
                }
            }
        }
        return false;
    }

    private void submissionsChanged() {
        notifyUpdateCallback();
        schedulePersistence();
    }

    private void notifyUpdateCallback() {
        if (updatesEnabled && updateCallback != null) {
            updateCallback.onSubmissionsUpdated();
        }
    }

    private void debugLogFlow(String stage, ValidSubmission submission, String message) {
        debugLogEventFlow(stage, submission != null ? submission.getType() : null, message);
    }

    private void debugLogEventFlow(String stage, SubmissionType type, String message) {
        DebugLogger.log("[SubmissionManager][" + stage + "][" + (type != null ? type : "UNKNOWN") + "] " + message);
    }

    private String summarizeSubmission(ValidSubmission submission) {
        if (submission == null) {
            return "none";
        }
        return submission.getUuid() + " " + submission.getStatus() + " groups=" + Arrays.toString(submission.getGroupIds());
    }

    // ========== Inner Classes ==========

    public interface SubmissionUpdateCallback {
        void onSubmissionsUpdated();
    }

    @Getter
    private static class ApiResponse {
        private String notice;

        @SerializedName("rank_update")
        private String rankUpdate;

        private String status;

        private Boolean processed;

    }

    /**
     * Represents an event that arrived before group configs were loaded.
     * Stored temporarily until configs arrive, then re-evaluated.
     */
    @AllArgsConstructor(access = AccessLevel.PACKAGE)
    private static class PendingEvent {
        final CustomWebhookBody webhook;
        final SubmissionType type;
        final boolean hasScreenshot;
        final long totalValue;
        final long singleValue;

    }
}
