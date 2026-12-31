package io.droptracker.api;

import com.google.gson.*;
import com.google.gson.annotations.SerializedName;

import io.droptracker.*;
import io.droptracker.models.api.*;
import io.droptracker.models.StateSnapshot;
import io.droptracker.util.DebugLogger;
import lombok.extern.slf4j.Slf4j;
import okhttp3.*;
import net.runelite.api.Client;
import org.jetbrains.annotations.NotNull;

import javax.annotation.Nullable;

import javax.inject.*;
import javax.swing.SwingUtilities;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.function.*;

@Slf4j
@Singleton
public class DropTrackerApi {
    private static final int GROUP_CONFIG_REFRESH_INTERVAL_SECONDS = 120;
    private static final int GROUP_CONFIG_RETRY_INTERVAL_SECONDS = 60;
    /** How long an aggregate /panel_data snapshot stays fresh for top-list reads. */
    private static final int PANEL_DATA_TTL_SECONDS = 60;
    /** After an aggregate fetch fails, skip further attempts for this long. */
    private static final int PANEL_DATA_FAILURE_BACKOFF_SECONDS = 300;
    /** Maximum number of uuids sent in one batch POST /check request. */
    private static final int CHECK_BATCH_LIMIT = 100;
    /**
     * Read timeout for long-poll GET /notifications calls. Must exceed the
     * largest {@code wait} the service requests (the server holds the request
     * open that long on an empty inbox) plus headroom for the response itself.
     */
    private static final int LONG_POLL_READ_TIMEOUT_SECONDS = 40;

    /**
     * How this build draws event team badges, sent on /event_state. 2 means
     * the chatbox is decorated as it is drawn and message nodes are left
     * alone. Builds that send nothing rename nodes and must not be given a
     * roster.
     */
    static final int TEAM_BADGE_RENDERER = 2;

    private final DropTrackerConfig config;
    private final Gson gson;
    private final OkHttpClient httpClient;

    /**
     * Client used for lightweight panel-data GETs (searches, top lists, configs, news).
     * Derived from the injected RuneLite client but with tight connect/read timeouts so a
     * slow or unresponsive API never hangs panel loads for minutes. Submission uploads
     * keep using the injected {@link #httpClient}, since those payloads can be large.
     */
    private OkHttpClient panelHttpClient;

    /**
     * Client for long-poll /notifications calls only: same pool as the
     * injected client but with a read timeout that outlasts the server-held
     * wait window, where {@link #panelHttpClient}'s tight 10s timeout would
     * abort every hold.
     */
    private OkHttpClient longPollHttpClient;
    private final DropTrackerPlugin plugin;

    private final Client client;

    public List<GroupConfig> groupConfigs = new ArrayList<>();

    private int lastGroupConfigUpdateUnix = 0;
    private int lastGroupConfigLoadAttemptUnix = 0;
    private boolean isLoadingGroupConfigs = false;
    private long lastGroupConfigAccountHash = -1L;
    private String lastGroupConfigPlayerName = null;

    public int lastCommunicationTime = (int) (System.currentTimeMillis() / 1000);

    /**
     * Latest snapshot from the aggregate GET /panel_data endpoint. Guarded by
     * {@link #panelDataLock}; may be null when the endpoint has never succeeded
     * (e.g. custom API endpoints that predate the route).
     */
    private final Object panelDataLock = new Object();
    /** Held during a request, so never take it on the EDT. */
    private final Object panelFetchLock = new Object();
    private PanelData cachedPanelData;
    private long cachedPanelDataAtMs = 0;
    /** Last time an aggregate fetch failed; used to briefly stop retrying old endpoints. */
    private long lastPanelDataFailureAtMs = 0;

    /** Optional callback invoked after group configs are successfully loaded */
    private Runnable onGroupConfigsLoadedCallback;
    
   

    @Inject
    public DropTrackerApi(DropTrackerConfig config, Gson gson, OkHttpClient httpClient, DropTrackerPlugin plugin, Client client) {
            this.config = config;
            this.gson = gson;
            this.httpClient = httpClient;
            this.plugin = plugin;
            this.client = client;
            this.panelHttpClient = httpClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(10, TimeUnit.SECONDS)
                .build();
            this.longPollHttpClient = httpClient.newBuilder()
                .connectTimeout(5, TimeUnit.SECONDS)
                .readTimeout(LONG_POLL_READ_TIMEOUT_SECONDS, TimeUnit.SECONDS)
                .build();
    }

    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    /** Records a completed round-trip with the API. */
    private void touch() {
        lastCommunicationTime = (int) (System.currentTimeMillis() / 1000);
    }

    /** {@code getApiUrl() + path} as a URL, or null when that doesn't parse. */
    @Nullable
    private HttpUrl apiUrl(String path) {
        return HttpUrl.parse(getApiUrl() + path);
    }

    private static Request getRequest(HttpUrl url) {
        return new Request.Builder().url(url).build();
    }

    private Request postJson(HttpUrl url, Object body) {
        return new Request.Builder().url(url).post(RequestBody.create(JSON, gson.toJson(body))).build();
    }

    /** An API URL carrying the player_name/acc_hash identity params, or null. */
    @Nullable
    private HttpUrl.Builder playerUrl(String path, String playerName, long accountHash) {
        HttpUrl base = apiUrl(path);
        return base == null ? null : base.newBuilder()
            .addQueryParameter("player_name", playerName)
            .addQueryParameter("acc_hash", String.valueOf(accountHash));
    }

    private boolean canIdentify(String playerName, long accountHash) {
        return config.useApi() && playerName != null && !playerName.isEmpty() && accountHash != -1L;
    }

    /**
     * Set a callback to be invoked when group configs are successfully loaded.
     */
    public void setOnGroupConfigsLoadedCallback(Runnable callback) {
        this.onGroupConfigsLoadedCallback = callback;
    }

    /** ::dttest — asks the server to post a sample drop to the player's clans. */
    public String requestTestNotification(String playerName, long accountHash) {
        if (!canIdentify(playerName, accountHash)) {
            return "Turn on the API connection and log in first.";
        }
        HttpUrl.Builder url = playerUrl("/test_notification", playerName, accountHash);
        if (url == null) {
            return "No API endpoint is configured.";
        }
        try {
            JsonObject json = getJson(url.build(), JsonObject.class);
            return json != null && json.has("message") ? json.get("message").getAsString() : "The test request failed.";
        } catch (IOException e) {
            return "Couldn't reach the DropTracker API: " + e.getMessage();
        }
    }

    /* ===================== Aggregate panel data (GET /panel_data) ===================== */

    /**
     * Response shape of the aggregate GET /panel_data endpoint, which bundles
     * everything the side panel needs to boot in a single round-trip.
     */
    public static class PanelData {
        public List<GroupConfig> configs;
        @SerializedName("player_found")
        public Boolean playerFound;
        @SerializedName("top_groups")
        public PanelCard.Top topGroups;
        @SerializedName("top_players")
        public PanelCard.Top topPlayers;
        public String welcome;
        public String news;
        public VersionInfo version;
    }

    /**
     * Fetches the aggregate panel data snapshot, caching it on success. Both query
     * params are optional; without them the response simply omits player configs.
     * Returns null on any failure (network error, non-200 from an older custom API
     * endpoint that doesn't have the route yet, malformed body) so callers can fall
     * back to the individual endpoints. Performs blocking I/O - never call on the EDT.
     */
    private PanelData fetchPanelData(String playerName, Long accountHash) {
        if (!config.useApi()) {
            return null;
        }
        // Back off briefly after a failure so custom endpoints that predate the
        // route aren't hit with a doomed extra request on every panel load.
        synchronized (panelDataLock) {
            if (lastPanelDataFailureAtMs > 0
                && (System.currentTimeMillis() - lastPanelDataFailureAtMs) < PANEL_DATA_FAILURE_BACKOFF_SECONDS * 1000L) {
                return null;
            }
        }
        HttpUrl base = apiUrl("/panel_data");
        if (base == null) {
            return null;
        }
        HttpUrl.Builder urlBuilder = base.newBuilder();
        if (playerName != null && !playerName.isEmpty()) {
            urlBuilder.addQueryParameter("player_name", playerName);
        }
        if (accountHash != null && accountHash != -1L) {
            urlBuilder.addQueryParameter("acc_hash", String.valueOf(accountHash));
        }

        try (Response response = panelHttpClient.newCall(getRequest(urlBuilder.build())).execute()) {
            touch();
            if (!response.isSuccessful() || response.body() == null) {
                return recordPanelDataFailure("HTTP " + response.code());
            }
            PanelData data = gson.fromJson(response.body().string(), PanelData.class);
            if (data == null) {
                return recordPanelDataFailure("empty body");
            }
            synchronized (panelDataLock) {
                cachedPanelData = data;
                cachedPanelDataAtMs = System.currentTimeMillis();
                lastPanelDataFailureAtMs = 0;
            }
            return data;
        } catch (IOException | JsonSyntaxException e) {
            return recordPanelDataFailure(e.getMessage());
        }
    }

    private PanelData recordPanelDataFailure(String reason) {
        synchronized (panelDataLock) {
            lastPanelDataFailureAtMs = System.currentTimeMillis();
        }
        log.debug("/panel_data fetch failed; falling back to individual endpoints: {}", reason);
        return null;
    }

    /** Cache-only read of the latest aggregate snapshot; safe to call from the EDT. */
    PanelData getCachedPanelData() {
        synchronized (panelDataLock) {
            return cachedPanelData;
        }
    }

    /**
     * Returns a fresh aggregate snapshot, fetching one if the cache is stale. The
     * fetch happens under a lock of its own so concurrent panel loaders share one
     * request, while cache reads on the EDT never wait for it.
     * Returns null when the aggregate endpoint is unavailable. Blocking - off-EDT only.
     */
    private PanelData getPanelDataFreshOrFetch() {
        synchronized (panelFetchLock) {
            synchronized (panelDataLock) {
                if (cachedPanelData != null
                    && (System.currentTimeMillis() - cachedPanelDataAtMs) < PANEL_DATA_TTL_SECONDS * 1000L) {
                    return cachedPanelData;
                }
            }
            return fetchPanelData(null, null);
        }
    }
    


    /* Group Configs */
    @SuppressWarnings({ "null" })
    public synchronized void loadGroupConfigs(String playerName) throws IOException {
        if (!config.useApi()) {
            return;
        }
        
        long accountHash = client.getAccountHash();
        if (accountHash == -1 || playerName == null || playerName.isEmpty()) {
            return;
        }

        int nowUnix = (int) (System.currentTimeMillis() / 1000);
        boolean accountOrPlayerChanged = accountHash != lastGroupConfigAccountHash
            || !playerName.equals(lastGroupConfigPlayerName);

        // If we changed account/player, allow an immediate refresh to avoid stale data.
        if (accountOrPlayerChanged) {
            groupConfigs = new ArrayList<>();
            lastGroupConfigUpdateUnix = 0;
        } else {
            int minInterval = lastGroupConfigUpdateUnix > 0
                ? GROUP_CONFIG_REFRESH_INTERVAL_SECONDS
                : GROUP_CONFIG_RETRY_INTERVAL_SECONDS;
            if ((nowUnix - lastGroupConfigLoadAttemptUnix) < minInterval) {
                return;
            }
        }

        // Prevent concurrent loading
        if (isLoadingGroupConfigs) {
            return;
        }

        lastGroupConfigLoadAttemptUnix = nowUnix;
        lastGroupConfigAccountHash = accountHash;
        lastGroupConfigPlayerName = playerName;
        isLoadingGroupConfigs = true;
        
        CompletableFuture.runAsync(() -> {
            String responseData = null;
            try {
                // Prefer the aggregate /panel_data endpoint: one round-trip refreshes the
                // configs plus the top lists, welcome/news text and version info.
                PanelData panelData = fetchPanelData(playerName, accountHash);
                if (panelData != null) {
                    if (panelData.configs != null && !Boolean.FALSE.equals(panelData.playerFound)) {
                        groupConfigs = new ArrayList<>(panelData.configs);
                        groupConfigsLoaded();
                    } else {
                        // Unknown player: same as the old /load_config 404 - leave
                        // lastGroupConfigUpdateUnix unset so the retry schedule applies.
                        log.debug("/panel_data returned no configs for {}; will retry", playerName);
                    }
                    return;
                }

                // Fallback: the legacy per-purpose /load_config endpoint.
                HttpUrl.Builder url = playerUrl("/load_config", playerName, accountHash);
                if (url == null) {
                    return;
                }

                try (Response response = panelHttpClient.newCall(getRequest(url.build())).execute()) {
                    touch();

                    if (!response.isSuccessful()) {
                        throw new IOException("API request failed with status: " + response.code());
                    }
                    
                    if (response.body() == null) {
                        throw new IOException("Empty response body");
                    }
                    
                    responseData = response.body().string();
                    
                    GroupConfig[] configArray = gson.fromJson(responseData, GroupConfig[].class);
                    List<GroupConfig> parsedConfigs = new ArrayList<>(Arrays.asList(configArray));
                    
                    if (parsedConfigs != null) {
                        groupConfigs = parsedConfigs;
                    }
                    groupConfigsLoaded();
                } catch (Exception e) {
                    log.debug("Couldn't load group config in side panel: " + e);
                }
            } finally {
                isLoadingGroupConfigs = false;
            }
        }).exceptionally(ex -> {
            log.debug(ex.getMessage());
            isLoadingGroupConfigs = false;
            return null;
        });
    }

    /** Stamps a successful config load and notifies the listener, if any. */
    private void groupConfigsLoaded() {
        lastGroupConfigUpdateUnix = (int) (System.currentTimeMillis() / 1000);
        if (onGroupConfigsLoadedCallback != null) {
            try {
                onGroupConfigsLoadedCallback.run();
            } catch (Exception callbackEx) {
                log.debug("Error in group config loaded callback: " + callbackEx.getMessage());
            }
        }
    }

    /**
     * Returns the most recently loaded group configs from memory. This never performs
     * any network I/O, so it is safe to call from the Swing EDT. Callers that want
     * fresher data should invoke {@link #refreshGroupConfigsAsync()} first.
     */
    public List<GroupConfig> getGroupConfigs() {
        if (!config.useApi()) {
            return null;
        }
        return groupConfigs;
    }

    /**
     * Schedules a rate-limited asynchronous refresh of the group configs. The actual
     * network request runs off the calling thread, so this is safe to call from the EDT.
     */
    public void refreshGroupConfigsAsync() {
        if (!config.useApi()) {
            return;
        }
        try {
            loadGroupConfigs(plugin.getLocalPlayerName());
        } catch (IOException e) {
            log.debug("Couldn't refresh group configs " + e);
        }
    }

    /* Submissions */
    public String generateGuidForSubmission() {
        long timestamp = System.currentTimeMillis() / 1000L;
        long accountHash = client != null ? client.getAccountHash() : -1L;
        long randomPart = ThreadLocalRandom.current().nextLong(Long.MAX_VALUE);
        return timestamp + "-" + accountHash + "-" + randomPart;
    }
    


    /**
     * Blocking GET + JSON parse via {@link #panelHttpClient}. Records the
     * communication time on a completed round-trip and throws IOException on an
     * unsuccessful status, empty body, or malformed JSON. Callers that want a
     * silent fallback catch IOException and return null. Performs blocking I/O -
     * never call on the EDT.
     */
    private <T> T getJson(HttpUrl url, Class<T> type) throws IOException {
        try (Response response = panelHttpClient.newCall(getRequest(url)).execute()) {
            touch();
            if (!response.isSuccessful()) {
                throw new IOException("API request to " + url + " failed with status: " + response.code());
            }
            ResponseBody body = response.body();
            if (body == null) {
                throw new IOException("Empty response body from " + url);
            }
            try {
                return gson.fromJson(body.string(), type);
            } catch (JsonSyntaxException e) {
                throw new IOException("Malformed response from " + url, e);
            }
        }
    }

    /**
     * Fetches the server-controlled manifest. Blocking; call off the client thread.
     *
     * <p>Bypasses the HTTP cache with {@link CacheControl#FORCE_NETWORK}. This is
     * not optional: {@code panelHttpClient} is derived from RuneLite's injected
     * OkHttpClient, which has a persistent <em>disk</em> cache shared by the whole
     * client, and the manifest is served with a {@code max-age}. Without this a
     * client would keep re-reading a cached manifest across restarts for as long
     * as the entry lived — so a server-side fix would appear not to work, which
     * defeats the entire reason the manifest is server-side.
     *
     * @return the manifest, or null if unavailable — callers fall back to their
     *         built-in defaults rather than failing. A manifest that parsed but
     *         had an unreadable section is still returned, minus that section.
     */
    public Manifest getManifest() {
        if (!config.useApi()) {
            return null;
        }
        HttpUrl url = apiUrl("/manifest");
        if (url == null) {
            return null;
        }
        Request request = new Request.Builder()
                .url(url)
                .cacheControl(CacheControl.FORCE_NETWORK)
                .build();
        try (Response response = panelHttpClient.newCall(request).execute()) {
            touch();
            if (!response.isSuccessful()) {
                log.debug("Manifest request failed with status {}", response.code());
                return null;
            }
            ResponseBody body = response.body();
            if (body == null) {
                return null;
            }
            // Manifest.fromJson, not gson.fromJson(.., Manifest.class): the
            // reflective adapter would abandon the whole document over one
            // section whose shape changed, taking every other section with it.
            return Manifest.fromJson(gson, body.string());
        } catch (IOException | JsonSyntaxException e) {
            log.debug("Couldn't fetch the manifest: {}", e.toString());
            return null;
        }
    }

    /**
     * Posts a full account state snapshot to {@code /state/sync}. Blocking; call
     * off the client thread.
     *
     * <p>Sent as plain JSON rather than through the webhook envelope the rest of
     * the plugin uses: a snapshot is maps of thousands of ids, which does not
     * fit the embed-fields shape and would be lossy to squeeze into it.
     *
     * <p>The endpoint is idempotent, so a caller that cannot tell whether a
     * request landed is free to send it again.
     *
     * @return true when the server accepted the snapshot.
     */
    public boolean postStateSnapshot(StateSnapshot snapshot) {
        if (!config.useApi() || snapshot == null) {
            return false;
        }
        HttpUrl url = apiUrl("/state/sync");
        if (url == null) {
            return false;
        }
        try (Response response = panelHttpClient.newCall(postJson(url, snapshot)).execute()) {
            touch();
            if (!response.isSuccessful()) {
                log.debug("State sync rejected with status {}", response.code());
                return false;
            }
            return true;
        } catch (IOException e) {
            log.debug("State sync failed: {}", e.toString());
            return false;
        }
    }

    /**
     * Uploads the player's character model as binary glTF. Blocking; call off
     * the client thread.
     *
     * <p>Keyed by an outfit fingerprint so the server can skip work it has
     * already done: the same character in the same gear renders identically, so
     * one upload per distinct outfit is enough.
     *
     * @return true when the server accepted (or already had) the model.
     */
    public boolean uploadPlayerModel(String fingerprint, byte[] model, @Nullable byte[] petModel) {
        return uploadPlayerModel(fingerprint, model, petModel, false);
    }

    /**
     * @param pin when true, the server records this outfit as the one the
     *            player chose for their profile, so later automatic uploads
     *            of other outfits do not replace it.
     */
    public boolean uploadPlayerModel(String fingerprint, byte[] model, @Nullable byte[] petModel, boolean pin) {
        if (!config.useApi() || model == null || model.length == 0) {
            return false;
        }
        HttpUrl url = apiUrl("/player/model");
        if (url == null) {
            return false;
        }

        // The model as the client holds it; the server builds the glTF (ModelDump).
        MediaType mesh = MediaType.parse("application/octet-stream");
        MultipartBody.Builder body = new MultipartBody.Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("acc_hash", String.valueOf(client.getAccountHash()))
                .addFormDataPart("fingerprint", fingerprint)
                .addFormDataPart("mesh", "model.dtm", RequestBody.create(mesh, model));
        if (pin) {
            body.addFormDataPart("pin", "1");
        }
        if (petModel != null && petModel.length > 0) {
            body.addFormDataPart("pet_mesh", "pet.dtm", RequestBody.create(mesh, petModel));
        }

        Request request = new Request.Builder().url(url).post(body.build()).build();
        try (Response response = httpClient.newCall(request).execute()) {
            touch();
            if (!response.isSuccessful()) {
                log.debug("Model upload rejected with status {}", response.code());
                return false;
            }
            return true;
        } catch (IOException e) {
            log.debug("Model upload failed: {}", e.toString());
            return false;
        }
    }

    /**
     * Sends a recorder clip (gzipped JSON) to the player's account. Blocking.
     *
     * @param custom the player asked for this clip, so it counts toward their saved ones
     * @return null when it was saved, else why not, for the player to read
     */
    @Nullable
    public String uploadClip(String playerName, long accountHash, byte[] clip, boolean custom) throws IOException {
        HttpUrl.Builder url = canIdentify(playerName, accountHash) ? playerUrl("/player/clip", playerName, accountHash) : null;
        if (url == null) {
            return "Video clips need the DropTracker API.";
        }
        Request request = new Request.Builder().url(url.addQueryParameter("custom", custom ? "1" : "0").build())
            .post(RequestBody.create(MediaType.parse("application/gzip"), clip)).build();
        try (Response response = httpClient.newCall(request).execute()) {
            touch();
            return response.isSuccessful() ? null
                : refusal(response.code(), response.body() == null ? "" : response.body().string());
        }
    }

    /**
     * The website page with this account's clips, open without signing in for whoever
     * follows the link in the next minutes. Blocking.
     *
     * @throws IllegalStateException when there is no link, saying why for the player to read
     */
    public HttpUrl clipsPage(String playerName, long accountHash) throws IOException {
        HttpUrl url = canIdentify(playerName, accountHash) ? apiUrl("/player/clips/link") : null;
        if (url == null) {
            throw new IllegalStateException(config.useApi() ? "Log in to the game first." : "Turn on Use API first.");
        }
        // In the body: the hash must not end up in an address.
        Request request = postJson(url, Map.of("player_name", playerName, "acc_hash", String.valueOf(accountHash)));
        try (Response response = httpClient.newCall(request).execute()) {
            touch();
            String body = response.body() == null ? "" : response.body().string();
            if (!response.isSuccessful()) {
                throw new IllegalStateException(refusal(response.code(), body));
            }
            return clipsPage(body);
        }
    }

    /** The page for the server's answer. Only the code comes from there, never the address. */
    HttpUrl clipsPage(String body) {
        try {
            return DropTrackerUrls.web("clips", "link", gson.fromJson(body, JsonObject.class).get("code").getAsString());
        } catch (RuntimeException e) {
            throw new IllegalStateException("The server gave no link. Try again later.");
        }
    }

    /** The server's own words for a refused clip, or something general when it gave none. */
    String refusal(int code, String body) {
        try {
            JsonObject answer = gson.fromJson(body, JsonObject.class);
            if (answer != null && answer.has("error")) {
                return answer.get("error").getAsString();
            }
        } catch (RuntimeException e) {
            log.debug("No reason given for refusing a clip: {}", e.toString());
        }
        return code == 429 ? "Too many requests at once. Try again in a minute." : "The server refused it (" + code + ").";
    }

    /**
     * Asks whether the server already holds the model for an outfit. Blocking;
     * call off the client thread.
     *
     * <p>The cheap half of {@link #uploadPlayerModel}: a couple of hundred
     * bytes against a model measured in tens of kilobytes, and it spares the
     * client the export as well as the upload. Answering it is also how the
     * server learns which outfit the player is currently wearing, so a switch
     * back into gear it already holds still reaches the profile.
     *
     * @return what the server holds, or null when it could not be asked — an
     *         unreachable or older server must leave the caller sending the
     *         model, which is what it did before this endpoint existed.
     */
    @Nullable
    public ModelStatus checkPlayerModel(String fingerprint) {
        if (!config.useApi() || fingerprint == null || fingerprint.isEmpty()) {
            return null;
        }
        HttpUrl url = apiUrl("/player/model/check");
        if (url == null) {
            return null;
        }

        Map<String, String> body = new HashMap<>();
        body.put("acc_hash", String.valueOf(client.getAccountHash()));
        body.put("fingerprint", fingerprint);

        try (Response response = httpClient.newCall(postJson(url, body)).execute()) {
            touch();
            // 202 is the server saying it does not know this account — a real
            // answer, and the one case where sending the model is pointless.
            if (!response.isSuccessful() && response.code() != 202) {
                return null;
            }
            ResponseBody responseBody = response.body();
            return responseBody == null
                    ? null : gson.fromJson(responseBody.string(), ModelStatus.class);
        } catch (Exception e) {
            log.debug("Model check failed: {}", e.toString());
            return null;
        }
    }

    /**
     * Whether the profile is held on a look the player sent. Blocking.
     *
     * @param release let go of it, so the profile follows what they wear again
     * @return how it now stands, or null when the server could not be asked
     */
    @Nullable
    public Boolean profilePin(boolean release) {
        long account = client.getAccountHash();
        HttpUrl url = config.useApi() && account != -1 ? apiUrl("/player/model/pin") : null;
        if (url == null) {
            return null;
        }
        Request.Builder request = new Request.Builder().cacheControl(CacheControl.FORCE_NETWORK)
            .url(url.newBuilder().addQueryParameter("acc_hash", String.valueOf(account)).build());
        try (Response response = httpClient.newCall((release ? request.delete() : request).build()).execute()) {
            touch();
            return response.isSuccessful() && response.body() != null
                ? gson.fromJson(response.body().string(), JsonObject.class).get("pinned").getAsBoolean() : null;
        } catch (IOException | RuntimeException e) {
            log.debug("Profile look request failed: {}", e.toString());
            return null;
        }
    }

    public PanelCard.Top getTopGroups() {
        return topList(p -> p.topGroups, "/top_groups");
    }

    public PanelCard.Top getTopPlayers() {
        return topList(p -> p.topPlayers, "/top_players");
    }

    /**
     * A top list from the aggregate snapshot (one /panel_data request serves
     * both), else from its own endpoint. {@code fromPanel} returns null when
     * the snapshot lacks the list.
     */
    private PanelCard.Top topList(Function<PanelData, PanelCard.Top> fromPanel, String path) {
        if (!config.useApi()) {
            return null;
        }
        PanelData panelData = getPanelDataFreshOrFetch();
        PanelCard.Top cached = panelData != null ? fromPanel.apply(panelData) : null;
        if (cached != null && cached.rows() != null) {
            return cached;
        }
        try {
            return getJson(apiUrl(path), PanelCard.Top.class);
        } catch (IOException e) {
            log.debug("Couldn't get " + path + ": " + e);
            return null;
        }
    }

    /**
     * The server-composed detail card for a group ({@code /group_search}) or a
     * player ({@code /player_search}); null when nothing matched.
     */
    @Nullable
    public PanelCard searchCard(String path, String name) throws IOException {
        if (!config.useApi()) {
            return null;
        }
        HttpUrl baseUrl = apiUrl(path);
        if (baseUrl == null) {
            throw new IllegalArgumentException("Invalid URL");
        }
        PanelCard.Search found = getJson(baseUrl.newBuilder().addQueryParameter("name", name).build(),
            PanelCard.Search.class);
        return found != null ? found.card : null;
    }

    public String getApiUrl() {
        String custom = config.customApiEndpoint();
        if (custom == null || custom.trim().isEmpty()) {
            return config.useApi() ? DropTrackerUrls.DEFAULT_API : "";
        }
        String normalized = custom.trim();
        if (!normalized.startsWith("http")) {
            normalized = "http://" + normalized;
        }
        // The website hosts never serve the plugin API; a custom endpoint pointing
        // at them (a stale value in the hidden customApiEndpoint config) makes every
        // API call chase a redirect into the site's 404 page. Fall back to the real
        // API host instead of failing confusingly.
        HttpUrl parsed = HttpUrl.parse(normalized);
        if (parsed != null) {
            String host = parsed.host().toLowerCase();
            if (host.equals("droptracker.io") || host.equals("www.droptracker.io")) {
                log.warn("customApiEndpoint points at the website ({}); using https://api.droptracker.io instead", custom);
                return config.useApi() ? DropTrackerUrls.DEFAULT_API : "";
            }
            // Our own host is no custom endpoint: Use API decides, as without one.
            if (host.endsWith(".droptracker.io") && !config.useApi()) {
                return "";
            }
        }
        return normalized;
    }

    /** Version metadata returned by GET /plugin_version. */
    public static class VersionInfo {
        @SerializedName("latest_version")
        public String latestVersion;
        @SerializedName("minimum_version")
        public String minimumVersion;
        public String message;
    }

    /**
     * Fetches the latest/minimum plugin version from the API. Gated on
     * {@link DropTrackerConfig#useApi()} like every other call to our hosts: the
     * endpoint needs no auth, but a user who has not enabled the API integration
     * must not have their client contact us at all, so the check is skipped rather
     * than falling back to the default host. Returns null on any failure — the
     * version check is best-effort and must never break startup.
     */
    public VersionInfo fetchVersionInfo() {
        // Prefer version info already delivered by the aggregate /panel_data snapshot.
        PanelData panelData = getCachedPanelData();
        if (panelData != null && panelData.version != null && panelData.version.latestVersion != null) {
            return panelData.version;
        }
        // Empty means "API off and no user-supplied endpoint" — make no request.
        String apiUrl = getApiUrl();
        if (apiUrl == null || apiUrl.isEmpty()) {
            return null;
        }
        HttpUrl url = HttpUrl.parse(apiUrl + "/plugin_version");
        if (url == null) {
            return null;
        }
        try {
            return getJson(url, VersionInfo.class);
        } catch (IOException e) {
            log.debug("Version check failed: {}", e.getMessage());
            return null;
        }
    }


    /** Whether the API reports this one submission as processed. */
    public boolean checkSubmissionProcessed(String uuid) throws IOException {
        return uuid != null && Boolean.TRUE.equals(
            checkSubmissionsProcessed(Collections.singletonList(uuid)).get(uuid));
    }

    /** One entry in the batch POST /check response. */
    private static class CheckResultEntry {
        String uuid;
        Boolean processed;
        String status;
    }

    /** Response shape of the batch POST /check form. */
    private static class BatchCheckResponse {
        List<CheckResultEntry> results;
    }

    /**
     * Checks up to
     * {@value #CHECK_BATCH_LIMIT} submission uuids in a single POST /check request
     * ({"uuids": [...]}). Returns a map of uuid to processed-state for the uuids the
     * API reported on. "pending" is a normal long-lived state, not an error.
     *
     * @throws IOException when the request fails or the body is unparseable.
     */
    public Map<String, Boolean> checkSubmissionsProcessed(List<String> uuids) throws IOException {
        if (!config.useApi() || uuids == null || uuids.isEmpty()) {
            return Collections.emptyMap();
        }

        List<String> capped = uuids.size() > CHECK_BATCH_LIMIT
            ? new ArrayList<>(uuids.subList(0, CHECK_BATCH_LIMIT))
            : uuids;

        HttpUrl url = apiUrl("/check");
        if (url == null) {
            throw new IllegalArgumentException("Invalid URL");
        }

        try (Response response = panelHttpClient.newCall(postJson(url, Collections.singletonMap("uuids", capped))).execute()) {
            touch();

            if (!response.isSuccessful()) {
                throw new IOException("Batch /check failed with status: " + response.code());
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) {
                throw new IOException("Empty batch /check response body");
            }

            BatchCheckResponse parsed;
            try {
                parsed = gson.fromJson(responseBody.string(), BatchCheckResponse.class);
            } catch (JsonSyntaxException e) {
                throw new IOException("Malformed batch /check response", e);
            }
            if (parsed == null || parsed.results == null) {
                throw new IOException("Batch /check response missing results");
            }

            Map<String, Boolean> results = new HashMap<>();
            for (CheckResultEntry entry : parsed.results) {
                if (entry == null || entry.uuid == null) {
                    continue;
                }
                boolean processed = Boolean.TRUE.equals(entry.processed)
                    || "processed".equalsIgnoreCase(entry.status);
                results.put(entry.uuid, processed);
            }
            return results;
        }
    }

    private static final String WELCOME_FALLBACK = "Welcome to the DropTracker!";
    private static final String NEWS_FALLBACK =
        "News is temporarily unavailable. Use the refresh button to try again.";

    /**
     * Returns true when a response body looks like an HTML document (e.g. a
     * Cloudflare error/challenge page or a framework 404 page) rather than the
     * plain-text content these endpoints serve. Such bodies must never be
     * rendered in the side panel.
     */
    private static boolean looksLikeHtml(String body) {
        if (body == null) {
            return true;
        }
        String trimmed = body.trim();
        return trimmed.isEmpty() || trimmed.startsWith("<");
    }

    /**
     * Asynchronously fetches the latest welcome string to avoid blocking the EDT.
     * @param callback Function to call with the result when ready
     */
    public void getLatestWelcomeString(Consumer<String> callback) {
        fetchPanelText(p -> p.welcome, "/latest_welcome", "welcome.txt", WELCOME_FALLBACK, callback);
    }

    /**
     * Asynchronously fetches the latest update string to avoid blocking the EDT.
     * @param callback Function to call with the result when ready
     */
    public void getLatestUpdateString(Consumer<String> callback) {
        fetchPanelText(p -> p.news, "/latest_news", "news.txt", NEWS_FALLBACK, callback);
    }

    /**
     * Welcome/news text: from the aggregate snapshot when it has some
     * (cache-only, EDT-safe; the periodic /panel_data refresh keeps it
     * current), else from the API endpoint, or the GitHub Pages file when the
     * API is off. The callback always runs on the EDT, with {@code fallback}
     * on any failure.
     */
    private void fetchPanelText(Function<PanelData, String> fromPanel, String apiPath, String contentFile,
                                String fallback, Consumer<String> callback) {
        HttpUrl endpoint;
        if (config.useApi()) {
            PanelData panelData = getCachedPanelData();
            String cached = panelData != null ? fromPanel.apply(panelData) : null;
            if (cached != null && !cached.isEmpty()) {
                SwingUtilities.invokeLater(() -> callback.accept(cached));
                return;
            }
            endpoint = apiUrl(apiPath);
        } else {
            endpoint = DropTrackerUrls.content(contentFile);
        }
        if (endpoint == null) {
            SwingUtilities.invokeLater(() -> callback.accept(fallback));
            return;
        }

        panelHttpClient.newCall(getRequest(endpoint)).enqueue(new Callback() {
            @Override
            public void onFailure(@NotNull Call call, @NotNull IOException e) {
                SwingUtilities.invokeLater(() -> callback.accept(fallback));
            }

            @Override
            public void onResponse(@NotNull Call call, @NotNull Response response) throws IOException {
                try (Response autoCloseResponse = response; ResponseBody responseBody = response.body()) {
                    // Never render the response body on failure: error pages from
                    // Cloudflare or the web server are full HTML documents, and this
                    // used to paste them into the News panel verbatim.
                    String result = fallback;
                    if (response.isSuccessful() && responseBody != null) {
                        String body = responseBody.string();
                        if (!looksLikeHtml(body)) {
                            result = body;
                        }
                    }
                    final String finalResult = result;
                    SwingUtilities.invokeLater(() -> callback.accept(finalResult));
                }
            }
        });
    }

    /**
     * Query the API (or github pages) for a list of 'valuable' untradeables; or in other words,
     * a list of items that have modified 'true' values based on what they are components towards
     * For example, a bludgeon axon should be worth 1/3 the price of a bludgeon.
     * Since this list should be updated infrequently, we can simply load only if not present.
     */
    public ArrayList<Integer> getValuedUntradeables() {
        return fetchItemIdList(DropTrackerUrls.content("valued_items.txt"), "untradeables");
    }

    /**
     * The curated notable-untradeables list (champion scrolls, boss heads, raid
     * kits, ...): 0gp drops the client screenshots when the player's
     * "Screenshot untradeables" config is enabled. Unlike the valued list these
     * carry no server-side value override — the screenshot is the point.
     */
    public ArrayList<Integer> getNotableUntradeables() {
        return fetchItemIdList(DropTrackerUrls.content("untradeable_items.txt"), "notable-untradeables");
    }

    /**
     * Npc ids whose loot RuneLite only reports via {@code ServerNpcLoot} (Jagex
     * awards it server-side, so nothing spawns on the death tile for the
     * client-side scrape to find). Published by the backend rather than baked
     * into the plugin so a newly released boss starts tracking without a Plugin
     * Hub round-trip — see {@code NpcUtilities.setRemoteServerLootNpcIds}.
     * <p>
     * Deliberately NOT gated on {@link DropTrackerConfig#useApi()}: it is a
     * static file on GitHub Pages, so webhook-only clients get it too.
     * Returns null on any failure, which leaves the compiled-in list in force.
     */
    public ArrayList<Integer> getServerLootNpcIds() {
        return fetchItemIdList(DropTrackerUrls.content("server_loot_npc_ids.txt"), "server-loot-npcs");
    }

    /**
     * Clans opted into clan chat relaying, as {@code hash -> "b"|"t"|"bt"}
     * (server: utils/clan_relay_gate.published_clan_list). Webhook-only
     * clients use it in place of their group configs, which need the API.
     * <p>
     * Deliberately NOT gated on {@link DropTrackerConfig#useApi()}: it is a
     * static file on GitHub Pages, like the server-loot npc list. Returns null
     * on any failure so the caller keeps whatever it had.
     */
    public Map<String, String> fetchClanChatClans() {
        try (Response response = panelHttpClient.newCall(getRequest(DropTrackerUrls.content("clan_chat_clans.txt"))).execute()) {
            if (!response.isSuccessful() || response.body() == null) {
                return null;
            }
            Map<String, String> clans = new HashMap<>();
            for (String line : response.body().string().split("\\n")) {
                int colon = line.indexOf(':');
                if (colon > 0) {
                    clans.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
                }
            }
            return clans;
        } catch (Exception e) {
            DebugLogger.log("[DropTrackerApi][clan-chat-clans] failed to load; reason=" + e.getMessage());
            return null;
        }
    }

    private ArrayList<Integer> fetchItemIdList(HttpUrl url, String tag) {
        /* Only use github pages URL, as our API is sometimes not responding fast enough currently... */
        try (Response response = panelHttpClient.newCall(getRequest(url)).execute()) {
            touch();
            if (!response.isSuccessful()) {
                throw new IOException("API request failed with status: " + response.code());
            }
            ResponseBody responseBody = response.body();
            if (responseBody == null) {
                throw new IOException("Empty response body");
            }
            ArrayList<Integer> itemIdList = new ArrayList<>();
            for (String itemIdString : responseBody.string().split(",")) {
                try {
                    String idStripped = itemIdString.replace("\"", "").replace("[", "").replace("]", "");
                    itemIdList.add(Integer.parseInt(idStripped.trim()));
                } catch (NumberFormatException e) {
                    // Handle cases where a part of the string isn't a valid integer
                    DebugLogger.log("[DropTrackerApi][" + tag + "] skipped invalid itemId token=" + itemIdString);
                }
            }
            DebugLogger.log("[DropTrackerApi][" + tag + "] loaded itemId count=" + itemIdList.size());
            return itemIdList;
        } catch (IOException e) {
            DebugLogger.log("[DropTrackerApi][" + tag + "] failed to load from GitHub; reason=" + e.getMessage());
            return null;
        }
    }

    /* ============== Event notifications + HUD state ============== */

    /** Response of GET /notifications. */
    public static class NotificationsResponse {
        public List<io.droptracker.models.api.EventNotification> notifications;
        @SerializedName("active_event")
        public Boolean activeEvent;
        /**
         * Present (true) only when the server understood a {@code wait}
         * request; its absence marks a legacy server that ignored the param,
         * so the caller must fall back to fixed-interval polling.
         */
        @SerializedName("long_poll")
        public Boolean longPoll;
    }

    /**
     * Builds the GET /notifications call that drains the player's
     * event-notification inbox. {@code waitSeconds > 0} long-polls: the
     * server holds an empty-inbox request open up to that many seconds (it
     * clamps to its own cap) and flags the response with long_poll=true.
     * Returns null when the API is disabled or the identity/URL is unusable.
     * Long-poll calls must go through {@link Call#enqueue} — never block a
     * shared executor thread waiting out the hold.
     *
     * ``clanName`` (optional) is the chat-bridge presence heartbeat: polling
     * with it tells the server this plugin is online in that clan, which is
     * what Discord→game fan-out delivers against.
     */
    @Nullable
    public Call newNotificationsCall(String playerName, long accountHash, int waitSeconds, String clanName,
                                     @Nullable String guestClanName, @Nullable String catchUpHidden) {
        if (!canIdentify(playerName, accountHash)) {
            return null;
        }
        HttpUrl.Builder url = playerUrl("/notifications", playerName, accountHash);
        if (url == null) {
            return null;
        }
        if (waitSeconds > 0) {
            url.addQueryParameter("wait", String.valueOf(waitSeconds));
        }
        if (clanName != null && !clanName.isEmpty()) {
            url.addQueryParameter("clan", clanName);
        }
        if (guestClanName != null && !guestClanName.isEmpty()) {
            // Presence for the guest broadcast echo (suggestion #234).
            url.addQueryParameter("guest_clan", guestClanName);
        }
        if (catchUpHidden != null) {
            // The session's first batch: a stale backlog comes back as one
            // digest per event, minus what the player hid or muted.
            url.addQueryParameter("catchup", "1");
            url.addQueryParameter("hidden", catchUpHidden);
            url.addQueryParameter("progress", config.eventTaskProgressNotifications() ? "1" : "0");
        }
        OkHttpClient callClient = waitSeconds > 0 ? longPollHttpClient : panelHttpClient;
        return callClient.newCall(getRequest(url.build()));
    }

    /**
     * Parses a successful /notifications response body. Returns null on an
     * empty or malformed body. Closing the response stays with the caller.
     */
    @Nullable
    public NotificationsResponse parseNotificationsResponse(Response response) {
        touch();
        try {
            ResponseBody body = response.body();
            if (!response.isSuccessful() || body == null) {
                return null;
            }
            return gson.fromJson(body.string(), NotificationsResponse.class);
        } catch (IOException | JsonSyntaxException e) {
            log.debug("/notifications parse failed: {}", e.getMessage());
            return null;
        }
    }

    /**
     * Fetches the HUD / Events-tab state for every active event the player
     * is in. Returns null on any failure. Blocking — off-EDT only.
     *
     * Sends {@code badges}: this build badges chat lines as they are drawn and
     * never renames a MessageNode. Builds before it (6.0.3-6.0.8) renamed
     * nodes, which hid friends' PMs, so the server can withhold
     * roster_version, and with it every badge, from any client that does not
     * send this.
     */
    @Nullable
    public EventState fetchEventState(String playerName, long accountHash) {
        return fetchForPlayer("/event_state", playerName, accountHash, true, EventState.class);
    }

    /**
     * Team membership for the clan-chat badges. Roster-gated server-side: only
     * events this account is on a team of come back, so there is nothing to
     * filter here.
     *
     * Called only when /event_state's roster_version changes, never on a timer
     * — this carries a whole event's membership, unlike the state poll.
     */
    public EventRoster fetchEventRoster(String playerName, long accountHash) {
        return fetchForPlayer("/event_roster", playerName, accountHash, false, EventRoster.class);
    }

    @Nullable
    private <T> T fetchForPlayer(String path, String playerName, long accountHash, boolean badges, Class<T> type) {
        if (!canIdentify(playerName, accountHash)) {
            return null;
        }
        HttpUrl.Builder url = playerUrl(path, playerName, accountHash);
        if (url == null) {
            return null;
        }
        if (badges) {
            url.addQueryParameter("badges", String.valueOf(TEAM_BADGE_RENDERER));
        }
        try (Response response = panelHttpClient.newCall(getRequest(url.build())).execute()) {
            touch();
            if (!response.isSuccessful() || response.body() == null) {
                return null;
            }
            return gson.fromJson(response.body().string(), type);
        } catch (IOException | JsonSyntaxException e) {
            log.debug(path + " fetch failed: {}", e.getMessage());
            return null;
        }
    }

    /** The events this account may open in the event window (its own, then its groups'). */
    @Nullable
    public EventView.Listing fetchEventList(String playerName, long accountHash) {
        return fetchForPlayer("/plugin/events", playerName, accountHash, false, EventView.Listing.class);
    }

    /** One page of the event window, composed by the server. */
    @Nullable
    public EventView fetchEventView(int eventId, String page, String playerName, long accountHash) {
        return fetchForPlayer("/plugin/events/" + eventId + "/view?page=" + page, playerName, accountHash, false, EventView.class);
    }

    /**
     * URL of the server-rendered board image for an event (optionally one
     * team's view). The identity params ride along because the endpoint is
     * roster-gated (private events stay hidden without them).
     */
    public HttpUrl eventBoardImageUrl(int eventId, Integer teamId, String playerName, long accountHash) {
        HttpUrl.Builder builder = playerUrl("/events/" + eventId + "/board.png", playerName, accountHash);
        if (builder == null) {
            return null;
        }
        if (teamId != null) {
            builder.addQueryParameter("team_id", String.valueOf(teamId));
        }
        return builder.build();
    }

    /** True when any loaded group config reports a live event tracking this player. */
    public boolean hasActiveEvent() {
        List<GroupConfig> configs = groupConfigs;
        if (configs == null) {
            return false;
        }
        for (GroupConfig groupConfig : configs) {
            if (groupConfig != null && groupConfig.isActiveEvent()) {
                return true;
            }
        }
        return false;
    }
}
