package com.rtm516.mcxboxbroadcast.core;

import com.github.mizosoft.methanol.Methanol;
import com.google.gson.JsonParseException;
import com.rtm516.mcxboxbroadcast.core.exceptions.AgeVerificationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionCreationException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionRateLimitException;
import com.rtm516.mcxboxbroadcast.core.exceptions.SessionUpdateException;
import com.rtm516.mcxboxbroadcast.core.models.session.Connection;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateHandleRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.CreateHandleResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.JoinSessionRequest;
import com.rtm516.mcxboxbroadcast.core.models.session.SessionRef;
import com.rtm516.mcxboxbroadcast.core.models.privacy.PrivacySettingsResponse;
import com.rtm516.mcxboxbroadcast.core.models.session.SocialSummaryResponse;
import com.rtm516.mcxboxbroadcast.core.notifications.NotificationManager;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import com.rtm516.mcxboxbroadcast.core.nethernet.HttpRelaySignaling;
import io.netty.handler.codec.http.websocketx.WebSocketClientHandshakeException;
import io.netty.handler.timeout.ReadTimeoutException;
import net.lenni0451.commons.httpclient.exceptions.HttpRequestException;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.bedrock.model.MinecraftSession;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.channels.ClosedChannelException;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Simple manager to authenticate and create sessions on Xbox
 */
public abstract class SessionManagerCore {
    private static final Duration RTA_RENEWAL_INTERVAL = Duration.ofMinutes(90);
    private static final Duration RTA_RENEWAL_RETRY = Duration.ofMinutes(1);
    private static final Duration STABLE_CONNECTION = Duration.ofMinutes(1);
    private static final long MAX_RECOVERY_DELAY_MILLIS = 60_000;

    private final AuthManager authManager;
    private final FriendManager friendManager;
    protected final HttpClient httpClient;
    protected final Logger logger;
    protected final Logger coreLogger;
    private final StorageManager storageManager;
    private final NotificationManager notificationManager;
    private final GalleryManager galleryManager;

    private RtaWebsocketClient rtaWebsocket;
    protected ExpandedSessionInfo sessionInfo;
    protected String lastSessionResponse;

    protected volatile boolean initialized;

    /**
     * Whether IPv6 candidates are relayed to the target server, or stripped so players connect over IPv4
     */
    protected boolean allowIpv6 = false;

    private HttpRelaySignaling signaling;
    // Lifecycle work and primary session writes share this object's monitor. Transport callbacks
    // enqueue work without taking it. Shutdown can cancel the worker before waiting for the monitor.
    private volatile ScheduledFuture<?> lifecycleTask;
    private volatile boolean stopped;
    private long lifecycleGeneration;
    private long renewalDeadline;
    private long sessionApiDeadline;
    private boolean sessionApiLimited;
    private boolean recovering;
    private boolean fullRecoveryRequired;
    private boolean lastRecoveryTargeted;
    private boolean refreshShowcase;
    private boolean reportDisconnect;
    private int recoveryAttempts;
    private long healthySince;
    private Throwable disconnectCause;

    /**
     * Create an instance of SessionManager
     *
     * @param storageManager The storage manager to use for storing data
     * @param notificationManager The notification manager to use for sending messages
     * @param logger The logger to use for outputting messages
     */
    public SessionManagerCore(StorageManager storageManager, NotificationManager notificationManager, Logger logger) {
        this.httpClient = Methanol.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .requestTimeout(Duration.ofMillis(Integer.getInteger("http.request.timeout", 5000)))
            .build();

        this.logger = logger;
        this.coreLogger = logger.prefixed("");
        this.storageManager = storageManager;
        this.notificationManager = notificationManager;

        this.authManager = new AuthManager(notificationManager, storageManager, logger);

        this.friendManager = new FriendManager(httpClient, logger, this);
        this.galleryManager = new GalleryManager(httpClient, logger, this);
    }

    /**
     * Get the Xbox LIVE friend manager for this session manager
     *
     * @return The friend manager
     */
    public FriendManager friendManager() {
        return friendManager;
    }

    /**
     * Get the notification manager for this session manager
     *
     * @return The notification manager
     */
    public NotificationManager notificationManager() {
        return notificationManager;
    }

    /**
     * Get the gallery manager for this session manager
     *
     * @return The gallery manager
     */
    public GalleryManager galleryManager() {
        return galleryManager;
    }

    /**
     * Get the scheduled thread pool for this session manager
     *
     * @return The scheduled thread pool
     */
    public abstract ScheduledExecutorService scheduledThread();

    /**
     * Get the session ID for this session manager
     *
     * @return The session ID
     */
    public abstract String getSessionId();

    /**
     * Get the logger for this session manager
     * @return The logger
     */
    public Logger logger() {
        return logger;
    }

    /**
     * Get the Bedrock Auth Manager for the current user.
     * Starts the auto auth process if not logged in.
     *
     * @return The authenticated BedrockAuthManager
     */
    protected BedrockAuthManager getAuthManager() {
        return authManager.getManager();
    }

    /**
     * Initialize the session manager with the given session information
     *
     * @throws SessionCreationException If the session failed to create either because it already exists or some other reason
     * @throws SessionUpdateException   If the session data couldn't be set due to some issue
     */
    public void init() throws SessionCreationException, SessionUpdateException {
        if (this.initialized) {
            throw new SessionCreationException("Already initialized!");
        }

        logger.info("Starting SessionManager...");

        // Make sure we are logged in and get info
        try {
            BedrockAuthManager manager = getAuthManager();
        } catch (AgeVerificationException e) {
            logger.error("Authentication failed due to the account requiring age verification. Please login to xbox.com and complete the age verification process, then try again.");
            logger.error("You can skip it/opt out and continue using the tool, but some features may not work correctly.");
            shutdown();
            return;
        }

        logger.info("Successfully authenticated as " + getGamertag() + " (" + getXuid() + ") with " + socialSummary().targetFriendCount() + "/" + Constants.MAX_FRIENDS + " friends");

        checkPrivacySettings();

        if (handleFriendship()) {
            logger.info("Waiting for friendship to be processed...");
            try {
                Thread.sleep(5000); // TODO Do a real callback not just wait
            } catch (InterruptedException e) {
                logger.error("Failed to wait for friendship to be processed", e);
            }
        }

        logger.info("Creating Xbox LIVE session...");

        synchronized (this) {
            if (stopped) {
                return;
            }
            if (initialized) {
                throw new SessionCreationException("Already initialized!");
            }

            try {
                createSession(true);
                updatePresence();
            } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
                closeRtaWebsocket();
                shutdownNetherNet();
                throw e;
            }

            logger.info("Creation of Xbox LIVE session was successful!");
            startLifecycle();
            authManager.setOnDeviceTokenRefreshCallback(() -> executeSessionTask(this::refreshSession));
        }
    }

    synchronized void startLifecycle() {
        if (stopped) {
            return;
        }
        initialized = true;
        if (sessionInfo != null) {
            resetRenewalDeadline();
            healthySince = nanoTime();
            if (connectionsHealthy()) {
                scheduleLifecycle(RTA_RENEWAL_INTERVAL);
            } else {
                requestRecovery(false, null);
            }
        }
    }

    /**
     * Handle the friendship of the current user to the main session if needed
     *
     * @return True if the friendship is being handled, false otherwise
     */
    protected abstract boolean handleFriendship();

    /**
     * Setup a new session and its prerequisites
     *
     * @throws SessionCreationException If the initial creation of the session fails
     * @throws SessionUpdateException If the updating of the session information fails
     */
    void createSession(boolean initializeShowcase) throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();
        try {
            createSessionInternal(initializeShowcase);
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            closeRtaWebsocket();
            shutdownNetherNet();
            throw e;
        }
    }

    private void createSessionInternal(boolean initializeShowcase) throws SessionCreationException, SessionUpdateException {
        // We only need a websocket for the primary session manager
        if (this.sessionInfo != null) {
            // Update the current session XUID
            this.sessionInfo.setXuid(getXuid());

            closeRtaWebsocket();
            shutdownNetherNet();
            rtaWebsocket = connectRtaWebsocket();
            this.sessionInfo.setConnectionId(rtaWebsocket.getConnectionId());

            connectNetherNet(false);
        }

        // Set the showcase image to the current screenshot
        ensureRunning();
        if (initializeShowcase) {
            File imageFile = storageManager.screenshot();
            if (imageFile.exists()) {
                logger.info("Setting showcase image");
                if (galleryManager.setShowcase(imageFile)) {
                    logger.info("Successfully set showcase image");
                }
            }
        }

        publishSession();
        if (sessionInfo != null && !connectionsHealthy()) {
            throw new SessionCreationException("A session WebSocket closed during publication");
        }

        ensureRunning();
        onSessionCreated();
    }

    /**
     * Called after session publication or after a replacement RTA connection ID has been written
     */
    protected void onSessionCreated() {
    }

    /**
     * Push the session to the session directory and create an activity handle for it
     * This is safe to call again without recreating the websocket or NetherNet connections
     *
     * @throws SessionCreationException If the creation of the session handle fails
     * @throws SessionUpdateException If the updating of the session information fails
     */
    protected void publishSession() throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();

        // Push the session information to the session directory
        writeSession();

        // Create the session handle request
        CreateHandleRequest createHandleContent = new CreateHandleRequest(
            1,
            "activity",
            new SessionRef(
                Constants.SERVICE_CONFIG_ID,
                Constants.TEMPLATE_NAME,
                getSessionId()
            )
        );

        // Make the request to create the session handle
        ensureSessionApiReady();
        HttpRequest createHandleRequest;
        try {
            createHandleRequest = HttpRequest.newBuilder()
                .uri(Constants.CREATE_HANDLE)
                .header("Content-Type", "application/json")
                .header("Authorization", sessionAuthorization())
                .header("x-xbl-contract-version", "107")
                .POST(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(createHandleContent)))
                .build();
        } catch (JsonParseException e) {
            throw new SessionCreationException("Unable to create session handle, error parsing json: " + e.getMessage());
        }

        // Read the handle response
        HttpResponse<String> createHandleResponse;
        try {
            createHandleResponse = httpClient.send(createHandleRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionCreationException("Interrupted while creating the Xbox activity handle", e);
        } catch (IOException e) {
            throw new SessionCreationException("Unable to create the Xbox activity handle", e);
        }

        checkSessionApiRateLimit(createHandleResponse, "Xbox activity handle creation");
        lastSessionResponse = createHandleResponse.body();

        // Check to make sure the handle was created
        if (createHandleResponse.statusCode() != 200 && createHandleResponse.statusCode() != 201) {
            logger.debug("Failed to create session handle '"  + lastSessionResponse + "' (" + createHandleResponse.statusCode() + ")");
            throw new SessionCreationException("Unable to create session handle, got status " + createHandleResponse.statusCode() + " trying to create: " + createHandleResponse.body());
        }
        if (this.sessionInfo != null) {
            try {
                CreateHandleResponse parsedResponse = Constants.GSON.fromJson(createHandleResponse.body(), CreateHandleResponse.class);
                if (parsedResponse == null || parsedResponse.id() == null) {
                    throw new SessionCreationException("Xbox activity response did not contain a handle ID");
                }
                sessionInfo.setHandleId(parsedResponse.id());
            } catch (JsonParseException e) {
                throw new SessionCreationException("Unable to parse Xbox activity handle response", e);
            }
        }
    }

    /**
     * Update the session information using the stored information
     *
     * @throws SessionUpdateException If the update fails
     */
    protected abstract void writeSession() throws SessionUpdateException;

    /**
     * Update the nonces in the session based on the current players
     *
     * @throws SessionUpdateException If the update fails
     */
    public void updateNonces() throws SessionUpdateException {
        // Nothing by default
    }

    /**
     * The internal method for making the web request to update the session
     *
     * @param url The url to send the PUT request containing the session data
     * @param data The data to update the session with
     * @return The response body from the request
     * @throws SessionUpdateException If the update fails
     */
    protected String updateSessionInternal(String url, Object data) throws SessionUpdateException {
        ensureSessionApiReady();
        HttpRequest createSessionRequest;
        try {
            createSessionRequest = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .header("Content-Type", "application/json")
                .header("Authorization", sessionAuthorization())
                .header("x-xbl-contract-version", "107")
                .PUT(HttpRequest.BodyPublishers.ofString(Constants.GSON.toJson(data)))
                .build();
        } catch (JsonParseException e) {
            throw new SessionUpdateException("Unable to update session information, error parsing json: " + e.getMessage());
        }

        HttpResponse<String> createSessionResponse;
        try {
            createSessionResponse = httpClient.send(createSessionRequest, HttpResponse.BodyHandlers.ofString());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionUpdateException("Interrupted while writing the Xbox session", e);
        } catch (IOException e) {
            throw new SessionUpdateException("Unable to write the Xbox session", e);
        }

        checkSessionApiRateLimit(createSessionResponse, "Xbox session write");
        if (createSessionResponse.statusCode() != 200 && createSessionResponse.statusCode() != 201) {
            logger.info("Got update session response: " + createSessionResponse.body());
            throw new SessionUpdateException("Unable to update session information, got status " + createSessionResponse.statusCode() + " trying to update: " + createSessionResponse.body());
        }

        return createSessionResponse.body();
    }

    /** Fallback watchdog, called at the existing session update interval. */
    protected synchronized boolean checkConnection() {
        if (!initialized || stopped || recovering) {
            return false;
        }
        if (!connectionsHealthy()) {
            requestRecovery(false, null);
            return false;
        }
        return sessionApiCooldown().isZero();
    }

    void onRtaClosed(RtaWebsocketClient websocket, int code, String reason) {
        executeSessionTask(() -> {
            synchronized (this) {
                if (initialized && !stopped && websocket == rtaWebsocket) {
                    logger.debug("Recovering after RTA close " + code + " " + reason);
                    requestRecovery(false, null);
                }
            }
        });
    }

    void onNetherNetClosed(HttpRelaySignaling connection, Throwable cause) {
        executeSessionTask(() -> {
            synchronized (this) {
                if (initialized && !stopped && connection == signaling) {
                    requestRecovery(false, cause);
                }
            }
        });
    }

    void onRtaSessionChanged(RtaWebsocketClient websocket) {
        executeSessionTask(() -> {
            synchronized (this) {
                if (!initialized || stopped || recovering || websocket != rtaWebsocket || !sessionApiCooldown().isZero()) {
                    return;
                }

                try {
                    // Read current membership even if RTA was renewed after the notification arrived.
                    updateNonces();
                } catch (SessionRateLimitException e) {
                    logger.debug("Session membership update deferred for " + retrySeconds(sessionApiCooldown()) + " seconds");
                } catch (SessionUpdateException e) {
                    logger.error("Failed to update session nonces", e);
                }
            }
        });
    }

    private void executeSessionTask(Runnable task) {
        if (stopped) {
            return;
        }
        try {
            scheduledThread().execute(task);
        } catch (RejectedExecutionException ignored) {
            // The session's executor has been shut down.
        }
    }

    private synchronized void refreshSession() {
        if (!initialized || stopped) {
            return;
        }
        if (sessionInfo != null) {
            refreshShowcase = true;
            requestRecovery(true, null);
            return;
        }

        try {
            createSession(true);
            logger.debug("Session recreated after device token refresh");
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            logger.error("Failed to recreate session after device token refresh", e);
        }
    }

    private boolean rtaHealthy() {
        return rtaWebsocket != null && rtaWebsocket.isOpen();
    }

    private boolean connectionsHealthy() {
        return rtaHealthy() && signaling != null && signaling.isActive();
    }

    private void requestRecovery(boolean full, Throwable cause) {
        fullRecoveryRequired |= full;
        if (disconnectCause == null) {
            disconnectCause = cause;
        }
        if (recovering) {
            return;
        }
        if (nanoTime() - healthySince >= STABLE_CONNECTION.toNanos()) {
            recoveryAttempts = 0;
            lastRecoveryTargeted = false;
        } else if (lastRecoveryTargeted) {
            // A replacement that fails again before it settles needs a fresh publication.
            fullRecoveryRequired = true;
        }
        recovering = true;
        reportDisconnect = true;
        scheduleLifecycle(recoveryAttempts == 0 ? Duration.ZERO : recoveryDelay());
    }

    private Duration recoveryDelay() {
        long base = Math.min(1_000L << Math.min(recoveryAttempts, 6), MAX_RECOVERY_DELAY_MILLIS);
        long minimum = base == MAX_RECOVERY_DELAY_MILLIS ? base * 3 / 4 : base;
        long maximum = Math.min(base + base / 4, MAX_RECOVERY_DELAY_MILLIS);
        return Duration.ofMillis(ThreadLocalRandom.current().nextLong(minimum, maximum + 1));
    }

    long nanoTime() {
        return System.nanoTime();
    }

    private void resetRenewalDeadline() {
        renewalDeadline = nanoTime() + RTA_RENEWAL_INTERVAL.toNanos();
    }

    private void scheduleLifecycle(Duration delay) {
        if (stopped) {
            return;
        }
        if (lifecycleTask != null) {
            lifecycleTask.cancel(false);
        }
        try {
            long generation = ++lifecycleGeneration;
            lifecycleTask = scheduledThread().schedule(() -> runLifecycle(generation), delayNanos(delay), TimeUnit.NANOSECONDS);
        } catch (RejectedExecutionException ignored) {
            lifecycleTask = null;
            recovering = false;
        }
    }

    private synchronized void runLifecycle(long generation) {
        if (generation != lifecycleGeneration || stopped || !initialized) {
            return;
        }

        if (!recovering && !connectionsHealthy()) {
            requestRecovery(false, null);
            return;
        }
        if (recovering) {
            recoverSession();
        } else {
            try {
                renewRtaWebsocket();
                resetRenewalDeadline();
            } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
                if (!stopped) {
                    Duration delay = longerDelay(RTA_RENEWAL_RETRY, sessionApiCooldown());
                    renewalDeadline = nanoTime() + delayNanos(delay);
                    logLifecycleFailure("RTA renewal failed, retrying in " + retrySeconds(delay) + " seconds", e);
                }
            }
        }

        if (!stopped && !recovering) {
            if (!connectionsHealthy()) {
                requestRecovery(false, null);
            } else {
                scheduleLifecycle(Duration.ofNanos(Math.max(0, renewalDeadline - nanoTime())));
            }
        }
    }

    private void recoverSession() {
        long started = nanoTime();
        recoveryAttempts = Math.min(recoveryAttempts + 1, Integer.MAX_VALUE - 1);
        try {
            if (!fullRecoveryRequired && rtaHealthy()) {
                if (reportDisconnect) {
                    logger.warn("NetherNet signaling disconnected (RTA healthy), reconnecting");
                    reportDisconnect = false;
                }
                logDisconnectCause();
                try {
                    connectNetherNet(true);
                    if (!connectionsHealthy()) {
                        throw new SessionCreationException("A session WebSocket closed during signaling recovery");
                    }
                    connectionRestored(true);
                    logger.info("NetherNet signaling reconnected in " + elapsedSeconds(started) + " seconds");
                    return;
                } catch (SessionRateLimitException e) {
                    throw e;
                } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
                    if (stopped || Thread.currentThread().isInterrupted()) {
                        throw e;
                    }
                    logLifecycleFailure("NetherNet signaling recovery unsuccessful, recreating broadcast session", e);
                }
            } else if (reportDisconnect) {
                if (!rtaHealthy()) {
                    logger.warn("RTA WebSocket disconnected, recreating broadcast session");
                } else if (lastRecoveryTargeted && !refreshShowcase) {
                    logger.warn("Replacement NetherNet signaling disconnected, recreating broadcast session");
                }
                reportDisconnect = false;
            }

            logDisconnectCause();
            fullRecoveryRequired = true;
            createSession(refreshShowcase);
            resetRenewalDeadline();
            connectionRestored(false);
            logger.info("Broadcast session restored in " + elapsedSeconds(started) + " seconds");
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            if (stopped) {
                recovering = false;
                return;
            }
            Duration delay = longerDelay(recoveryDelay(), sessionApiCooldown());
            if (e instanceof SessionRateLimitException limited) {
                delay = longerDelay(delay, limited.retryAfter());
            }
            logLifecycleFailure("Session recovery failed, retrying in " + retrySeconds(delay) + " seconds (attempt " + (recoveryAttempts + 1) + ")", e);
            scheduleLifecycle(delay);
        }
    }

    private void connectionRestored(boolean targeted) {
        healthySince = nanoTime();
        lastRecoveryTargeted = targeted;
        recovering = false;
        fullRecoveryRequired = false;
        refreshShowcase = false;
        disconnectCause = null;
    }

    private static Duration longerDelay(Duration first, Duration second) {
        return first.compareTo(second) >= 0 ? first : second;
    }

    private static long retrySeconds(Duration delay) {
        return delay.toSeconds() + (delay.getNano() > 0 ? 1 : 0);
    }

    private static long delayNanos(Duration delay) {
        // Keep deadlines within the range where subtraction remains safe even if nanoTime wraps.
        Duration maximum = Duration.ofNanos(Long.MAX_VALUE / 2);
        return delay.compareTo(maximum) > 0 ? maximum.toNanos() : delay.toNanos();
    }

    private void logDisconnectCause() {
        Throwable cause = disconnectCause;
        disconnectCause = null;
        if (cause == null || cause instanceof ClosedChannelException) {
            return;
        }
        if (cause instanceof IOException || cause instanceof ReadTimeoutException) {
            logger.debug(logger.getStackTrace(cause));
        } else {
            logger.error("NetherNet signaling transport failed", cause);
        }
    }

    private String elapsedSeconds(long started) {
        return String.format(Locale.ROOT, "%.1f", (nanoTime() - started) / 1_000_000_000.0);
    }

    private void logLifecycleFailure(String message, Exception failure) {
        if (failure instanceof RuntimeException) {
            logger.error(message, failure);
        } else {
            logger.warn(message + " (" + failure.getMessage() + ")");
            logger.debug(logger.getStackTrace(failure));
        }
    }

    void renewRtaWebsocket() throws SessionCreationException, SessionUpdateException {
        RtaWebsocketClient previous = rtaWebsocket;
        RtaWebsocketClient replacement = connectRtaWebsocket();
        try {
            if (!replacement.isOpen()) {
                throw new SessionCreationException("Replacement RTA WebSocket closed before publication");
            }
            updateSessionInternal(Constants.CREATE_SESSION.formatted(getSessionId()), new JoinSessionRequest(sessionInfo, replacement.getConnectionId()));
        } catch (SessionCreationException | SessionUpdateException | RuntimeException e) {
            replacement.retire();
            throw e;
        }

        sessionInfo.setConnectionId(replacement.getConnectionId());
        rtaWebsocket = replacement;
        logger.debug("Renewed the RTA WebSocket");
        try {
            ensureRunning();
            onSessionCreated();
        } finally {
            previous.retire();
        }
    }

    /**
     * Use the data in the cache to get the Xbox authentication header
     *
     * @return The formatted XBL3.0 authentication header
     */
    public String getTokenHeader() {
        try {
            return getAuthManager().getXboxLiveXstsToken().getUpToDate().getAuthorizationHeader();
        } catch (Exception e) {
            logger.error("Failed to get auth header", e);
            return "";
        }
    }

    final String sessionAuthorization() throws SessionUpdateException {
        String authorization;
        try {
            BedrockAuthManager cached = authManager.getCachedManager();
            BedrockAuthManager manager = cached != null ? cached : getAuthManager();
            authorization = manager.getXboxLiveXstsToken().getUpToDate().getAuthorizationHeader();
        } catch (Exception e) {
            checkAuthFailure(e, "Xbox session authentication");
            throw new SessionUpdateException("Unable to get Xbox session authorization", e);
        }
        ensureRunning();
        return authorization;
    }

    private void checkAuthFailure(Exception error, String operation) throws SessionRateLimitException {
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            } else if (cause instanceof HttpRequestException request) {
                var response = request.getResponse();
                String retryAfter = response.getFirstHeader("Retry-After").orElse(null);
                if (isRateLimited(response.getStatusCode(), retryAfter)) {
                    SessionRateLimitException limited = new SessionRateLimitException(operation, retryAfter);
                    recordSessionApiLimit(limited);
                    throw limited;
                }
            }
        }
    }

    final void checkSessionApiRateLimit(HttpResponse<?> response, String operation) throws SessionRateLimitException {
        String retryAfter = response.headers().firstValue("Retry-After").orElse(null);
        if (isRateLimited(response.statusCode(), retryAfter)) {
            SessionRateLimitException limited = new SessionRateLimitException(operation, retryAfter);
            recordSessionApiLimit(limited);
            throw limited;
        }
    }

    private static boolean isRateLimited(int status, String retryAfter) {
        return status == 429 || (status == 503 && retryAfter != null && !retryAfter.isBlank());
    }

    private synchronized Duration sessionApiCooldown() {
        if (!sessionApiLimited) {
            return Duration.ZERO;
        }
        long remaining = sessionApiDeadline - nanoTime();
        if (remaining <= 0) {
            sessionApiLimited = false;
            return Duration.ZERO;
        }
        return Duration.ofNanos(remaining);
    }

    private synchronized void recordSessionApiLimit(SessionRateLimitException limit) {
        Duration delay = longerDelay(Duration.ofSeconds(2), limit.retryAfter());
        if (delay.compareTo(sessionApiCooldown()) > 0) {
            sessionApiDeadline = nanoTime() + delayNanos(delay);
            sessionApiLimited = true;
        }
    }

    final void ensureSessionApiReady() throws SessionUpdateException {
        ensureRunning();
        Duration cooldown = sessionApiCooldown();
        if (!cooldown.isZero()) {
            throw new SessionRateLimitException("Xbox session API", cooldown);
        }
    }

    private void ensureRunning() throws SessionUpdateException {
        if (stopped || Thread.currentThread().isInterrupted()) {
            throw new SessionUpdateException("Session lifecycle was cancelled");
        }
    }

    /**
     * Open and subscribe a new RTA WebSocket before using its connection ID in a session write.
     */
    RtaWebsocketClient connectRtaWebsocket() throws SessionCreationException, SessionUpdateException {
        ensureSessionApiReady();
        RtaWebsocketClient websocket = new RtaWebsocketClient(this, sessionAuthorization());
        try {
            websocket.connect();
            websocket.getConnectionIdFuture().get(Constants.WEBSOCKET_CONNECTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            websocket.retire();
            throw new SessionCreationException("Interrupted while connecting the RTA WebSocket", e);
        } catch (TimeoutException e) {
            websocket.retire();
            throw new SessionCreationException("Timed out waiting for an RTA connection ID", e);
        } catch (ExecutionException e) {
            websocket.retire();
            if (e.getCause() instanceof SessionRateLimitException limited) {
                recordSessionApiLimit(limited);
                throw limited;
            }
            throw new SessionCreationException("Unable to connect the RTA WebSocket", e.getCause());
        } catch (RuntimeException e) {
            websocket.retire();
            throw e;
        }
        if (!websocket.isOpen()) {
            websocket.retire();
            throw new SessionCreationException("RTA WebSocket closed after receiving its connection ID");
        }
        return websocket;
    }

    private void closeRtaWebsocket() {
        RtaWebsocketClient websocket = rtaWebsocket;
        rtaWebsocket = null;
        if (websocket != null) {
            websocket.retire();
        }
    }

    void connectNetherNet(boolean repair) throws SessionCreationException, SessionUpdateException {
        ensureRunning();
        shutdownNetherNet();

        MinecraftSession minecraftSession;
        try {
            minecraftSession = signalingCredentials();
        } catch (SessionRateLimitException e) {
            throw e;
        } catch (Exception e) {
            checkAuthFailure(e, "Minecraft signaling authentication");
            throw new SessionCreationException("Unable to get Minecraft signaling authorization", e);
        }
        long netherNetId = sessionInfo.getNetherNetId().longValue();
        String pmsgId = minecraftSession.getParsedToken().getPayload().reqString("pmid");
        if (pmsgId.isBlank()) {
            throw new SessionCreationException("Minecraft signaling token did not contain a player messaging ID");
        }

        HttpRelaySignaling replacement = newRelay(netherNetId, minecraftSession.getAuthorizationHeader());
        try {
            // The dependency completes connect only after its authenticated TURN RPC succeeds.
            replacement.connect(null).get(Constants.WEBSOCKET_CONNECTION_TIMEOUT.toSeconds(), TimeUnit.SECONDS);
            ensureRunning();
            if (repair && !rtaHealthy()) {
                throw new SessionCreationException("RTA WebSocket closed during signaling recovery");
            }
            if (repair && !Objects.equals(sessionInfo.getPmsgId(), pmsgId)) {
                Connection connection = new Connection(sessionInfo.getNetherNetId(), pmsgId);
                updateSessionInternal(Constants.CREATE_SESSION.formatted(getSessionId()),
                    Map.of("properties", Map.of("custom", Map.of("SupportedConnections", List.of(connection)))));
            }
            if (!replacement.isActive()) {
                throw new SessionCreationException("NetherNet signaling closed during setup");
            }
            sessionInfo.setPmsgId(pmsgId);
            signaling = replacement;
            if (!repair) {
                logger.info("NetherNet signaling started on ID: " + netherNetId);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new SessionCreationException("Interrupted while starting NetherNet signaling", e);
        } catch (TimeoutException e) {
            throw new SessionCreationException("Timed out waiting for NetherNet signaling readiness", e);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            if (cause instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            if (cause instanceof WebSocketClientHandshakeException handshake && handshake.response() != null) {
                var response = handshake.response();
                String retryAfter = response.headers().get("Retry-After");
                if (isRateLimited(response.status().code(), retryAfter)) {
                    throw new SessionRateLimitException("NetherNet WebSocket upgrade", retryAfter);
                }
            }
            throw new SessionCreationException("Unable to start NetherNet signaling", cause);
        } finally {
            if (signaling != replacement) {
                replacement.close();
            }
        }
    }

    MinecraftSession signalingCredentials() throws IOException, SessionRateLimitException {
        Duration cooldown = sessionApiCooldown();
        BedrockAuthManager cached = authManager.getCachedManager();
        if (!cooldown.isZero()) {
            MinecraftSession token = cached == null ? null : cached.getMinecraftSession().getCached();
            if (token == null || token.isExpired()) {
                throw new SessionRateLimitException("Minecraft signaling authentication", cooldown);
            }
            return token;
        }
        BedrockAuthManager manager = cached != null ? cached : getAuthManager();
        return manager.getMinecraftSession().getUpToDate();
    }

    HttpRelaySignaling newRelay(long netherNetId, String authorization) {
        return new HttpRelaySignaling(netherNetId, authorization,
            InetSocketAddress.createUnresolved(sessionInfo.getIp(), sessionInfo.getPort()), storageManager.playerHistory(),
            allowIpv6, logger, this::onNetherNetClosed);
    }

    /**
     * Stop the current session and close the websocket
     */
    public void shutdown() {
        stopped = true;
        ScheduledFuture<?> task = lifecycleTask;
        if (task != null) {
            task.cancel(true);
        }
        synchronized (this) {
            initialized = false;
            if (lifecycleTask != null) {
                lifecycleTask.cancel(false);
                lifecycleTask = null;
            }
            recovering = false;
            disconnectCause = null;
            try {
                closeRtaWebsocket();
            } finally {
                shutdownNetherNet();
            }
        }
    }

    private void shutdownNetherNet() {
        if (signaling != null) {
            HttpRelaySignaling previous = signaling;
            signaling = null;
            previous.close();
        }
    }

    /**
     * Update the presence of the current user on Xbox LIVE
     */
    protected void updatePresence() {
        HttpRequest updatePresenceRequest = HttpRequest.newBuilder()
            .uri(URI.create(Constants.USER_PRESENCE.formatted(getXuid())))
            .header("Content-Type", "application/json")
            .header("Authorization", getTokenHeader())
            .header("x-xbl-contract-version", "3")
            .POST(HttpRequest.BodyPublishers.ofString("{\"state\": \"active\"}"))
            .build();

        int heartbeatAfter = 300;
        try {
            HttpResponse<Void> updatePresenceResponse = httpClient.send(updatePresenceRequest, HttpResponse.BodyHandlers.discarding());

            if (updatePresenceResponse.statusCode() != 200) {
                logger.error("Failed to update presence, got status " + updatePresenceResponse.statusCode());
            } else {
                // Read X-Heartbeat-After header to get the next time we should update presence
                try {
                    heartbeatAfter = Integer.parseInt(updatePresenceResponse.headers().firstValue("X-Heartbeat-After").orElse("300"));
                } catch (NumberFormatException e) {
                    logger.debug("Failed to parse heartbeat after header, using default of 300");
                }
            }
        } catch (IOException | InterruptedException e) {
            logger.error("Failed to update presence", e);
        }

        // Schedule the next presence update
        logger.debug("Presence update successful, scheduling presence update in " + heartbeatAfter + " seconds");
        scheduledThread().schedule(this::updatePresence, heartbeatAfter, TimeUnit.SECONDS);
    }

    /**
     * Get the social summary for the current user
     * @return The current social summary
     */
    public SocialSummaryResponse socialSummary() {
        HttpRequest socialSummaryRequest = HttpRequest.newBuilder()
            .uri(Constants.SOCIAL_SUMMARY)
            .header("Authorization", getTokenHeader())
            .header("x-xbl-contract-version", "3")
            .GET()
            .build();

        try {
            return Constants.GSON.fromJson(httpClient.send(socialSummaryRequest, HttpResponse.BodyHandlers.ofString()).body(), SocialSummaryResponse.class);
        } catch (JsonParseException | IOException | InterruptedException e) {
            logger.error("Unable to get current friend count", e);
        }

        return new SocialSummaryResponse(-1, -1, -1, false, false, false, false, "", -1, false, -1, -1, -1, "");
    }

    /**
     * Warn if the account's online status is hidden, as that hides the session from friends
     */
    private void checkPrivacySettings() {
        HttpRequest privacySettingsRequest = HttpRequest.newBuilder()
            .uri(Constants.PRIVACY_SETTINGS)
            .header("Authorization", getTokenHeader())
            .header("x-xbl-contract-version", "2")
            .GET()
            .build();

        try {
            HttpResponse<String> response = httpClient.send(privacySettingsRequest, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                logger.debug("Unable to check privacy settings, got status " + response.statusCode() + ": " + response.body());
                return;
            }

            PrivacySettingsResponse settings = Constants.GSON.fromJson(response.body(), PrivacySettingsResponse.class);
            if (settings == null || settings.settings() == null) {
                logger.debug("Unable to check privacy settings, unexpected response: " + response.body());
                return;
            }

            for (PrivacySettingsResponse.Setting setting : settings.settings()) {
                if ("SharePresence".equals(setting.setting()) && "Blocked".equals(setting.value())) {
                    logger.warn("The privacy setting 'Others can see if you're online' is set to 'Only Me' for " + getGamertag() + ", friends will not see the session in their friends list");
                    logger.warn("Change it to 'Everyone' or 'Friends' at https://www.xbox.com/user/settings/privacy-and-safety");
                }
            }
        } catch (JsonParseException | IOException | InterruptedException e) {
            logger.debug("Unable to check privacy settings: " + e.getMessage());
        }
    }

    /**
     * Get the XUID of the current user
     *
     * @return The XUID of the current user
     */
    public String getXuid() {
        return authManager.getXuid();
    }

    /**
     * Get the Gamertag of the current user
     *
     * @return The Gamertag of the current user
     */
    public String getGamertag() {
        return authManager.getGamertag();
    }

    /**
     * Get the current MC token for the session
     *
     * @return The current MC token
     */
    public String getMCTokenHeader() {
        try {
            return getAuthManager().getMinecraftSession().getUpToDate().getAuthorizationHeader();
        } catch (Exception e) {
            logger.error("Failed to get MC token header", e);
            return null;
        }
    }

    /**
     * Get the storage manager for this session manager
     *
     * @return The storage manager
     */
    public StorageManager storageManager() {
        return storageManager;
    }
}
