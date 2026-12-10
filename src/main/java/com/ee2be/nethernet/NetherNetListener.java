package com.ee2be.nethernet;

import com.ee2be.config.ProxyConfig;
import io.github.sendablemetatype.netty.channel.nethernet.NetherNetChannelFactory;
import io.github.sendablemetatype.netty.channel.nethernet.NetherNetChildChannel;
import io.github.sendablemetatype.netty.channel.nethernet.NetherNetServerChannel;
import io.github.sendablemetatype.netty.channel.nethernet.NetherNetServerStatus;
import io.github.sendablemetatype.netty.channel.nethernet.config.NetherChannelOption;
import io.github.sendablemetatype.netty.channel.nethernet.engine.NetherNetEngine;
import io.github.sendablemetatype.netty.channel.nethernet.engine.webrtc.WebRtcEngine;
import io.github.sendablemetatype.netty.channel.nethernet.signaling.NetherNetHttpSignaling;
import io.github.sendablemetatype.netty.channel.nethernet.signaling.NetherNetXboxRpcSignaling;
import io.github.sendablemetatype.netty.channel.nethernet.signaling.SignalingHealth;
import io.github.sendablemetatype.netty.channel.nethernet.signaling.SignalingState;
import io.github.sendablemetatype.netty.channel.nethernet.signaling.http.StatusAnswer;
import io.github.sendablemetatype.netty.channel.nethernet.ice.AdvertisedAddresses;
import io.github.sendablemetatype.netty.channel.nethernet.ice.StunObserver;
import io.github.sendablemetatype.netty.util.nethernet.ServerIdentity;
import io.github.sendablemetatype.webrtc.logging.Logging.Severity;
import io.netty.bootstrap.ServerBootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFuture;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.group.ChannelGroup;
import io.netty.channel.group.DefaultChannelGroup;
import io.netty.channel.nio.NioIoHandler;
import io.netty.util.concurrent.GlobalEventExecutor;
import org.cloudburstmc.protocol.bedrock.BedrockPeer;
import org.cloudburstmc.protocol.bedrock.BedrockServerSession;
import org.cloudburstmc.protocol.bedrock.PacketDirection;
import org.cloudburstmc.protocol.bedrock.data.PacketCompressionAlgorithm;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.CompressionCodec;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec_v3;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockChannelInitializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.function.BiFunction;
import java.util.function.Consumer;

/**
 * Hosts the NetherNet (WebRTC) server endpoint and registers with Microsoft's
 * Xbox RPC signaling service so Minecraft: Education Edition clients can join
 * via Connection ID.
 */
public final class NetherNetListener {
    private static final Logger log = LoggerFactory.getLogger(NetherNetListener.class);
    private static final String IDENTITY_DOMAIN = "self";
    private static final Duration READY_TIMEOUT = Duration.ofSeconds(30);
    private static final Duration TERMINATION_TIMEOUT = Duration.ofSeconds(10);

    private final ProxyConfig config;
    private final Consumer<BedrockServerSession> sessionConsumer;
    private final Consumer<SignalingState> stateListener;
    private final BiFunction<String, NetherNetXboxRpcSignaling.TokenSupplier, NetherNetXboxRpcSignaling> signalingFactory;
    private final ChannelGroup playerChannels = new DefaultChannelGroup(GlobalEventExecutor.INSTANCE);

    private ConnectionIdStore.Identity connectionIdentity;
    private PlayFabTokenManager tokenManager;
    private XboxSignalingTokens signalingTokens;

    private EventLoopGroup bossGroup;
    private EventLoopGroup workerGroup;
    private NetherNetServerChannel endpointChannel;
    private NetherNetXboxRpcSignaling xboxSignaling;
    private NetherNetHttpSignaling httpSignaling;
    private volatile boolean running;

    public NetherNetListener(ProxyConfig config, Consumer<BedrockServerSession> sessionConsumer) {
        this(config, sessionConsumer, null, NetherNetXboxRpcSignaling::new);
    }

    public NetherNetListener(
            ProxyConfig config,
            Consumer<BedrockServerSession> sessionConsumer,
            Consumer<SignalingState> stateListener,
            BiFunction<String, NetherNetXboxRpcSignaling.TokenSupplier, NetherNetXboxRpcSignaling> signalingFactory
    ) {
        this.config = config;
        this.sessionConsumer = sessionConsumer;
        this.stateListener = stateListener;
        this.signalingFactory = (signalingFactory != null) ? signalingFactory : NetherNetXboxRpcSignaling::new;
    }

    public synchronized void start() throws Exception {
        if (running) {
            return;
        }

        ProxyConfig.NetherNetConfig nn = config.nethernet();
        this.connectionIdentity = ConnectionIdStore.loadOrCreate(nn.connectionIdFile());
        this.tokenManager = new PlayFabTokenManager(
                connectionIdentity.playfabCustomId(),
                connectionIdentity.playfabDeviceId()
        );

        Path identityFile = nn.identityFile();
        Path identityParent = identityFile.toAbsolutePath().getParent();
        if (identityParent != null) {
            Files.createDirectories(identityParent);
        }
        ServerIdentity serverIdentity = ServerIdentity.loadOrCreate(identityFile, IDENTITY_DOMAIN);
        log.info("[NetherNet] Loaded server identity (SHA-256 {})", serverIdentity.fingerprint());

        InetSocketAddress iceBind = new InetSocketAddress(nn.bindAddress(), nn.icePort());
        InetAddress addr = iceBind.getAddress();
        if (addr != null && addr.isLoopbackAddress()) {
            log.warn("[NetherNet] bind-address '{}' is loopback! WebRTC cannot gather candidates on loopback. Use 0.0.0.0 instead.",
                    nn.bindAddress());
        }

        Severity nativeSeverity = parseSeverity(nn.nativeLogLevel());
        this.bossGroup = new MultiThreadIoEventLoopGroup(1, NioIoHandler.newFactory());
        this.workerGroup = new MultiThreadIoEventLoopGroup(
                Math.max(2, Runtime.getRuntime().availableProcessors()),
                NioIoHandler.newFactory()
        );

        ServerBootstrap bootstrap = new ServerBootstrap()
                .group(bossGroup, workerGroup)
                .channelFactory(NetherNetChannelFactory.server(() -> createEngine(nativeSeverity)))
                .option(NetherChannelOption.NETHER_SERVER_IDENTITY, serverIdentity)
                .option(NetherChannelOption.NETHER_SERVER_SHARED_ICE_PORT, true)
                .option(NetherChannelOption.NETHER_SERVER_MAX_SESSIONS, config.proxy().maxPlayers())
                .childHandler(new DownstreamChannelInitializer());

        if (!nn.advertisedAddresses().isEmpty()) {
            List<InetSocketAddress> advertised = AdvertisedAddresses.parse(nn.advertisedAddresses(), nn.icePort());
            bootstrap.option(NetherChannelOption.NETHER_SERVER_ADVERTISED_ADDRESSES, advertised);
            log.info("[NetherNet] Configured advertised addresses: {}", advertised);
        } else if (!nn.stunServers().isEmpty()) {
            List<InetSocketAddress> stunServers = nn.stunServers().stream()
                    .map(StunObserver::parseServer)
                    .toList();
            bootstrap.option(NetherChannelOption.NETHER_SERVER_STUN_SERVERS, stunServers);
            log.info("[NetherNet] Configured STUN discovery servers: {}", stunServers);
        }

        ChannelFuture bindFuture = bootstrap.bind(iceBind);
        this.endpointChannel = (NetherNetServerChannel) bindFuture.channel();
        bindFuture.sync();

        // Wait for libwebrtc natives + shared ICE port setup
        this.endpointChannel.ready().toCompletableFuture()
                .get(READY_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
        InetSocketAddress boundIce = (InetSocketAddress) endpointChannel.localAddress();
        log.info("[NetherNet] WebRTC ICE listening on UDP {}:{}", boundIce.getHostString(), boundIce.getPort());

        // Optional HTTP signaling (for direct IP/server-list joins)
        if (nn.httpSignaling().enabled()) {
            startHttpSignaling(nn.bindAddress(), nn.httpSignaling().port());
        }

        // Acquire PlayFab anonymous MCToken and connect to Microsoft's Xbox RPC signaling service
        log.info("[NetherNet] Authenticating with PlayFab for Microsoft signaling...");
        String mcToken = tokenManager.authenticate();
        this.signalingTokens = new XboxSignalingTokens(tokenManager);
        this.xboxSignaling = signalingFactory.apply(connectionIdentity.connectionId(), signalingTokens);
        this.xboxSignaling.addHealthListener(this::onSignalingHealth);
        this.endpointChannel.addSource(xboxSignaling);

        this.running = true;

        String fullConnectionId = getFullConnectionId();
        if (mcToken != null && fullConnectionId != null) {
            log.info("=================================================================");
            log.info("[NetherNet] Listening on Connection ID:");
            log.info("  {}", fullConnectionId);
            log.info("[NetherNet] In Minecraft: Education Edition:");
            log.info("  Play -> Join World -> click '...' next to Confirm -> paste ID");
            log.info("=================================================================");
        } else {
            log.warn("[NetherNet] Could not acquire PlayFab MCToken immediately; retrying signaling in background...");
        }
    }

    private void startHttpSignaling(String bindAddress, int port) {
        try {
            String nonce = NetherNetServerStatus.randomNonce();
            NetherNetServerStatus status = NetherNetServerStatus.builder()
                    .name("EE2BE Proxy")
                    .level("Bedrock Server")
                    .players(0)
                    .maxPlayers(config.proxy().maxPlayers())
                    .nonce(nonce)
                    .build();

            NetherNetHttpSignaling http = NetherNetHttpSignaling.builder(workerGroup)
                    .statusProvider(req -> StatusAnswer.serve(status))
                    .build();
            http.bind(new InetSocketAddress(bindAddress, port));
            endpointChannel.addSource(http);
            this.httpSignaling = http;
            log.info("[NetherNet] HTTP signaling listening on TCP {}:{}", bindAddress, port);
        } catch (Exception e) {
            log.warn("[NetherNet] Failed to start optional HTTP signaling on port {}: {}", port, e.getMessage());
        }
    }

    private void onSignalingHealth(SignalingHealth health) {
        SignalingState state = health.state();
        if (state == SignalingState.CONNECTED) {
            String fullId = getFullConnectionId();
            log.info("[NetherNet] Microsoft Xbox RPC signaling CONNECTED (Connection ID: {})",
                    fullId != null ? fullId : connectionIdentity.connectionId());
        } else if (state == SignalingState.RECONNECTING) {
            Throwable cause = health.lastFailure();
            log.warn("[NetherNet] Signaling RECONNECTING (failures={}): {}",
                    health.failedAttempts(), cause != null ? cause.getMessage() : "connection lost");
        } else if (state == SignalingState.CLOSED) {
            log.info("[NetherNet] Signaling CLOSED");
        }
        if (stateListener != null) {
            stateListener.accept(state);
        }
    }

    public boolean isRunning() {
        return running;
    }

    public String getFullConnectionId() {
        if (connectionIdentity == null || tokenManager == null) {
            return null;
        }
        String pmid = tokenManager.getPmsgId();
        if (pmid == null || pmid.isBlank()) {
            return null;
        }
        return connectionIdentity.connectionId() + pmid.replace("-", "").toLowerCase(Locale.ROOT);
    }

    public boolean isSignalingConnected() {
        NetherNetXboxRpcSignaling xbox = xboxSignaling;
        return xbox != null && xbox.health().state() == SignalingState.CONNECTED;
    }

    public int activePlayerCount() {
        return playerChannels.size();
    }

    public synchronized void shutdown() {
        running = false;
        try {
            playerChannels.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
        } catch (Exception ignored) {
        }
        if (endpointChannel != null) {
            try {
                endpointChannel.close().awaitUninterruptibly(2, TimeUnit.SECONDS);
                endpointChannel.termination().toCompletableFuture()
                        .get(TERMINATION_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
            }
            endpointChannel = null;
        }
        httpSignaling = null;
        xboxSignaling = null;
        if (signalingTokens != null) {
            signalingTokens.close();
            signalingTokens = null;
        }
        if (workerGroup != null) {
            workerGroup.shutdownGracefully(100, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            workerGroup = null;
        }
        if (bossGroup != null) {
            bossGroup.shutdownGracefully(100, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            bossGroup = null;
        }
    }

    private static NetherNetEngine createEngine(Severity severity) {
        return WebRtcEngine.builder()
                .nativeLogThreshold(severity)
                .build();
    }

    private static Severity parseSeverity(String level) {
        if (level == null) {
            return Severity.WARNING;
        }
        return switch (level.trim().toUpperCase(Locale.ROOT)) {
            case "VERBOSE" -> Severity.VERBOSE;
            case "INFO" -> Severity.INFO;
            case "ERROR" -> Severity.ERROR;
            case "NONE" -> Severity.NONE;
            default -> Severity.WARNING;
        };
    }

    private final class DownstreamChannelInitializer extends BedrockChannelInitializer<BedrockServerSession> {
        @Override
        protected void preInitChannel(Channel channel) {
            playerChannels.add(channel);
            if (channel instanceof NetherNetChildChannel child) {
                log.info("[NetherNet] Incoming Education Edition WebRTC join (connectionId={})",
                        child.attr(NetherNetChildChannel.CONNECTION_ID).get());
            }
            channel.attr(PacketDirection.ATTRIBUTE).set(PacketDirection.CLIENT_BOUND);
            channel.pipeline()
                    .addLast(NetherNetBatchWrapperCodec.NAME, NetherNetBatchWrapperCodec.INSTANCE)
                    .addLast(CompressionCodec.NAME, new CompressionCodec(
                            getCompression(PacketCompressionAlgorithm.ZLIB, 11, true), false));
        }

        @Override
        protected void initPacketCodec(Channel channel) {
            channel.pipeline().addLast(BedrockPacketCodec.NAME, new BedrockPacketCodec_v3());
        }

        @Override
        protected BedrockPeer createPeer(Channel channel) {
            return new NetherNetProxyPeer(channel, this::createSession);
        }

        @Override
        public BedrockServerSession createSession0(BedrockPeer peer, int subClientId) {
            return new BedrockServerSession(peer, subClientId);
        }

        @Override
        protected void initSession(BedrockServerSession session) {
            sessionConsumer.accept(session);
        }
    }
}
