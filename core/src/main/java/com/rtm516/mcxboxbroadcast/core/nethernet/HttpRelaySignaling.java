package com.rtm516.mcxboxbroadcast.core.nethernet;

import com.rtm516.mcxboxbroadcast.core.Constants;
import com.rtm516.mcxboxbroadcast.core.Logger;
import com.rtm516.mcxboxbroadcast.core.storage.StorageManager;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.DecoderException;
import io.netty.handler.codec.http.websocketx.WebSocketHandshakeException;
import io.netty.handler.timeout.IdleStateEvent;
import io.netty.handler.timeout.IdleStateHandler;
import io.netty.handler.timeout.ReadTimeoutException;
import io.netty.util.NetUtil;
import io.netty.util.concurrent.ScheduledFuture;
import org.cloudburstmc.netty.channel.nethernet.NetherNetConstants;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPClientSignaling;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetXboxRpcSignaling;
import org.cloudburstmc.netty.util.nethernet.IdentityUtils;
import org.jose4j.jwt.JwtClaims;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.ClosedChannelException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Relays offers from Xbox signaling to the target server's HTTP signaling and sends back its answer
 *
 * @see <a href="https://mojang.github.io/bedrock-protocol-docs/guides/nether-net-onboarding-guide/">NetherNet Onboarding Guide</a>
 */
public class HttpRelaySignaling extends NetherNetXboxRpcSignaling {
    // Cloudburst sends a signaling heartbeat every 50 seconds. Allow two missed replies.
    private static final int READ_IDLE_SECONDS = 120;
    /**
     * How long to wait after the last candidate before relaying the offer
     */
    private static final long GATHER_QUIET_MS = 500;

    /**
     * The longest to wait for candidates before relaying the offer
     */
    private static final long GATHER_MAX_MS = 3000;

    /**
     * Connect error codes, mapped from the client's disconnect handling
     * The client shows these as InitialConnection-XX
     *
     * @see <a href="https://mojang.github.io/bedrock-protocol-docs/latest/types/disconnect-fail-reason/">DisconnectFailReason</a>
     */
    private static final int ERROR_SERVER_NOT_FOUND = 1; // InitialConnection-81 (NetherNetSessionNotFound)
    private static final int ERROR_CONNECT_REQUEST = 6; // InitialConnection-84 (NetherNetConnectRequest)

    private final InetSocketAddress target;
    private final StorageManager.PlayerHistoryStorage playerHistory;
    private final boolean allowIpv6;
    private final Logger logger;
    private final BiConsumer<HttpRelaySignaling, Throwable> disconnectListener;
    private final AtomicBoolean closed = new AtomicBoolean();

    private final Map<String, PendingOffer> pendingOffers = new ConcurrentHashMap<>();
    private final Set<NetherNetHTTPClientSignaling> activeRelays = ConcurrentHashMap.newKeySet();

    /**
     * @param localNetworkId The local Network ID to use
     * @param xboxToken The Minecraft Bedrock Session authorization header ('MCToken ***')
     * @param target The server to relay offers to
     * @param playerHistory The player history to record joins in
     * @param allowIpv6 Whether to relay IPv6 candidates to the target server
     * @param logger The logger to use
     * @param disconnectListener Notified once when the transport fails unexpectedly
     */
    public HttpRelaySignaling(long localNetworkId, String xboxToken, InetSocketAddress target, StorageManager.PlayerHistoryStorage playerHistory, boolean allowIpv6, Logger logger, BiConsumer<HttpRelaySignaling, Throwable> disconnectListener) {
        super(localNetworkId, xboxToken);
        this.target = target;
        this.playerHistory = playerHistory;
        this.allowIpv6 = allowIpv6;
        this.logger = logger;
        this.disconnectListener = disconnectListener;
    }

    @Override
    public void handlerAdded(ChannelHandlerContext ctx) {
        ctx.pipeline().addBefore(ctx.name(), null, new IdleStateHandler(READ_IDLE_SECONDS, 0, 0));
    }

    @Override
    public void userEventTriggered(ChannelHandlerContext ctx, Object event) throws Exception {
        if (event instanceof IdleStateEvent) {
            transportFailed(ctx, ReadTimeoutException.INSTANCE);
        } else {
            super.userEventTriggered(ctx, event);
        }
    }

    @Override
    public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
        if (cause instanceof IOException || cause instanceof DecoderException || cause instanceof WebSocketHandshakeException || !ctx.channel().isActive()) {
            transportFailed(ctx, cause);
        } else if (!closed.get()) {
            logger.error("NetherNet signaling error", cause);
        }
    }

    private void transportFailed(ChannelHandlerContext ctx, Throwable cause) {
        CompletableFuture<?> connecting = connectFuture;
        if (connecting != null) {
            connecting.completeExceptionally(cause);
        }
        try {
            if (closeTransport()) {
                disconnectListener.accept(this, cause);
            }
        } finally {
            ctx.close();
        }
    }

    @Override
    public void channelInactive(ChannelHandlerContext ctx) throws Exception {
        try {
            if (closeTransport()) {
                disconnectListener.accept(this, new ClosedChannelException());
            }
        } finally {
            // Also clears the dependency's keepalive, connect future and pending JSON-RPC requests.
            super.channelInactive(ctx);
        }
    }

    @Override
    public boolean isActive() {
        return !closed.get() && super.isActive();
    }

    @Override
    protected void dispatchSignalToPipeline(String sender, String rawMsg) {
        if (closed.get()) {
            return;
        }
        NetherNetConstants.Signal signal = NetherNetConstants.parseSignal(rawMsg);
        if (signal == null) {
            return;
        }

        switch (signal.type()) {
            case NetherNetConstants.RTC_NEGOTIATION_CONNECT_REQUEST -> {
                logger.debug("Received offer from " + sender + ":\n" + signal.payload());

                PendingOffer offer = new PendingOffer(sender, signal.connectionId(), signal.payload());
                PendingOffer previous = pendingOffers.put(signal.connectionId(), offer);
                if (previous != null) {
                    previous.cancel();
                }
                if (closed.get()) {
                    pendingOffers.remove(signal.connectionId(), offer);
                    offer.cancel();
                }
            }
            case NetherNetConstants.RTC_NEGOTIATION_CANDIDATE_ADD -> {
                PendingOffer offer = pendingOffers.get(signal.connectionId());
                if (offer == null) {
                    logger.debug("Dropping candidate for " + signal.connectionId() + " as its offer has already been relayed");
                    return;
                }

                offer.addCandidate(signal.payload());
            }
            case NetherNetConstants.RTC_NEGOTIATION_CONNECT_ERROR -> {
                PendingOffer offer = pendingOffers.remove(signal.connectionId());
                if (offer != null) {
                    offer.cancel();
                }
                logger.debug("Client " + sender + " reported connect error: " + signal.payload());
            }
            default -> logger.debug("Unhandled signal from " + sender + ": " + signal.type());
        }
    }

    /**
     * Relay a pending offer to the server
     *
     * @param offer The pending offer
     */
    private void flush(PendingOffer offer) {
        // Skip if the other timer already sent it or the offer was replaced
        if (!pendingOffers.remove(offer.connectionId, offer)) {
            return;
        }
        offer.cancel();
        if (closed.get()) {
            return;
        }

        logger.debug("Relaying offer from " + offer.sender + " with " + offer.candidates.size() + " trickled candidates to " + targetString());

        // Use the connection ID as the network ID
        NetherNetHTTPClientSignaling http = new NetherNetHTTPClientSignaling(Constants.HTTP_SIGNALING, offer.connectionId);
        activeRelays.add(http);
        if (closed.get()) {
            closeRelay(http);
            return;
        }

        // The answer is already a connect response
        http.setSignalHandler(offer.connectionId, signal -> {
            if (!closeRelay(http) || closed.get()) {
                return;
            }

            logger.debug("Relaying answer from " + targetString() + " to " + offer.sender);
            try {
                sendSignal(offer.sender, signal);
            } catch (IllegalStateException e) {
                if (!closed.get()) {
                    logger.error("Failed to send answer to " + offer.sender, e);
                }
                return;
            }

            recordJoin(offer);
        });
        http.setFailureHandler(reason -> {
            if (closeRelay(http) && !closed.get()) {
                relayFailed(offer, ERROR_CONNECT_REQUEST, reason);
            }
        });

        http.connect(target).whenComplete((iceServers, error) -> {
            if (error != null) {
                if (closeRelay(http) && !closed.get()) {
                    Throwable cause = error.getCause() == null ? error : error.getCause();
                    relayFailed(offer, ERROR_SERVER_NOT_FOUND, cause.getMessage());
                }
                return;
            }

            if (!closed.get()) {
                String sdp = offer.completeSdp();
                http.sendDescription(offer.sender, allowIpv6 ? sdp : withoutIpv6Candidates(sdp));
            }
        });
    }

    private boolean closeRelay(NetherNetHTTPClientSignaling relay) {
        if (!activeRelays.remove(relay)) {
            return false;
        }
        relay.close();
        return true;
    }

    /**
     * Remove IPv6 ICE candidates from an SDP so the client only connects to the target server over IPv4
     *
     * @param sdp The SDP to filter
     * @return The SDP without any IPv6 candidate lines
     */
    private static String withoutIpv6Candidates(String sdp) {
        StringBuilder out = new StringBuilder();
        for (String line : sdp.split("\r\n")) {
            String[] fields = line.trim().split(" ");
            if (line.startsWith("a=candidate:") && fields.length > 4 && NetUtil.isValidIpV6Address(fields[4])) {
                continue;
            }
            out.append(line).append("\r\n");
        }
        return out.toString();
    }

    private void relayFailed(PendingOffer offer, int errorCode, String reason) {
        logger.error("Failed to relay offer from " + offer.sender + " to " + targetString() + ": " + reason);
        try {
            sendSignal(offer.sender, NetherNetConstants.RTC_NEGOTIATION_CONNECT_ERROR + " " + offer.connectionId + " " + errorCode);
        } catch (IllegalStateException e) {
            logger.debug("Failed to send connect error to " + offer.sender + ": " + e.getMessage());
        }
    }

    /**
     * Update the player's last seen time using the identity in their offer
     *
     * @param offer The offer that was relayed
     */
    private void recordJoin(PendingOffer offer) {
        try {
            // Validates the token and that it belongs to this offer
            JwtClaims claims = IdentityUtils.validateSdp(offer.sdp);
            String xuid = claims.getStringClaimValue("xid");
            String gamertag = claims.getStringClaimValue("xname");

            logger.info("Relayed bedrock client " + gamertag + " (" + xuid + ") to target server.");
            playerHistory.lastSeen(xuid, Instant.now());
        } catch (Exception e) {
            logger.debug("Unable to record last seen for " + offer.sender + ": " + e.getMessage());
        }
    }

    @Override
    public void close() {
        closeTransport();
    }

    private boolean closeTransport() {
        if (!closed.compareAndSet(false, true)) {
            return false;
        }
        try {
            // A method reference resolves its target even when there are no joins to clean up.
            for (PendingOffer offer : pendingOffers.values()) {
                offer.cancel();
            }
            pendingOffers.clear();
            for (NetherNetHTTPClientSignaling relay : activeRelays) {
                closeRelay(relay);
            }
        } finally {
            super.close();
        }
        return true;
    }

    private String targetString() {
        return target.getHostString() + ":" + target.getPort();
    }

    private class PendingOffer {
        private final String sender;
        private final String connectionId;
        private final String sdp;
        private final List<String> candidates = new ArrayList<>();

        private final ScheduledFuture<?> maxTimer;
        private ScheduledFuture<?> quietTimer;

        private PendingOffer(String sender, String connectionId, String sdp) {
            this.sender = sender;
            this.connectionId = connectionId;
            this.sdp = sdp;

            this.maxTimer = eventLoopGroup.schedule(() -> flush(this), GATHER_MAX_MS, TimeUnit.MILLISECONDS);
            restartQuietTimer();
        }

        private void addCandidate(String candidate) {
            candidates.add(candidate);
            restartQuietTimer();
        }

        private void restartQuietTimer() {
            if (quietTimer != null) {
                quietTimer.cancel(false);
            }
            quietTimer = eventLoopGroup.schedule(() -> flush(this), GATHER_QUIET_MS, TimeUnit.MILLISECONDS);
        }

        private void cancel() {
            maxTimer.cancel(false);
            ScheduledFuture<?> timer = quietTimer;
            if (timer != null) {
                timer.cancel(false);
            }
        }

        /**
         * Add the trickled candidates to the offer, as HTTP signaling needs them all up front
         *
         * @return The offer with all of its candidates
         */
        private String completeSdp() {
            StringBuilder out = new StringBuilder(sdp.stripTrailing()).append("\r\n");
            for (String candidate : candidates) {
                candidate = candidate.trim();
                if (!candidate.isEmpty()) {
                    out.append(candidate.startsWith("a=") ? candidate : "a=" + candidate).append("\r\n");
                }
            }
            return out.toString();
        }
    }
}
