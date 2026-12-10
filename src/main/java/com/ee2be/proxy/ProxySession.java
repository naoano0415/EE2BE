package com.ee2be.proxy;

import com.ee2be.auth.XboxAuthManager;
import com.ee2be.config.ProxyConfig;
import com.ee2be.protocol.CodecRegistry;
import com.ee2be.protocol.PacketTranslator;
import com.ee2be.protocol.ProxyDefinitionRegistries;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.github.sendablemetatype.netty.channel.raknet.RakChannelFactory;
import io.github.sendablemetatype.netty.channel.raknet.config.RakChannelOption;
import io.github.sendablemetatype.netty.util.nethernet.TransportIdentityBinding;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.Channel;
import io.netty.channel.ChannelFutureListener;
import io.netty.channel.ChannelHandlerContext;
import io.netty.channel.ChannelInboundHandlerAdapter;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import io.netty.util.ReferenceCountUtil;
import org.cloudburstmc.protocol.bedrock.BedrockClientSession;
import org.cloudburstmc.protocol.bedrock.BedrockPong;
import org.cloudburstmc.protocol.bedrock.BedrockServerSession;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodec;
import org.cloudburstmc.protocol.bedrock.codec.compat.BedrockCompat;
import org.cloudburstmc.protocol.bedrock.data.PacketCompressionAlgorithm;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthPayload;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.CompressionStrategy;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.NoopCompression;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.SimpleCompressionStrategy;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.SnappyCompression;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.ZlibCompression;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockClientInitializer;
import org.cloudburstmc.protocol.bedrock.packet.*;
import org.cloudburstmc.protocol.bedrock.util.ChainValidationResult;
import org.cloudburstmc.protocol.bedrock.util.EducationTokenValidationResult;
import org.cloudburstmc.protocol.bedrock.util.EncryptionUtils;
import org.cloudburstmc.protocol.common.PacketSignal;
import org.cloudburstmc.protocol.common.util.Zlib;
import org.jose4j.jws.JsonWebSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.SecretKey;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.PublicKey;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Bridges a single Minecraft: Education Edition client (downstream over NetherNet)
 * to an upstream Minecraft: Bedrock Edition server (over RakNet).
 */
public final class ProxySession {
    private static final Logger log = LoggerFactory.getLogger(ProxySession.class);
    private static final UUID EMPTY_XID_IDENTITY =
            UUID.nameUUIDFromBytes("pocket-auth-1-xuid:".getBytes(StandardCharsets.UTF_8));

    private final ProxyConfig config;
    private final XboxAuthManager defaultXboxAuth;
    private final EventLoopGroup upstreamGroup;
    private final TransferRedirectCache transferRedirects;
    private final BedrockServerSession downstream;
    private final Consumer<ProxySession> onClosed;
    private final PacketTranslator translator;
    private final ProxyDefinitionRegistries definitions = new ProxyDefinitionRegistries();
    private final AtomicBoolean closed = new AtomicBoolean(false);

    private volatile BedrockClientSession upstream;
    private volatile BedrockCodec downstreamCodec;
    private volatile BedrockCodec upstreamCodec;
    private volatile XboxAuthManager.UpstreamCredentials upstreamCredentials;

    private volatile XboxAuthManager sessionXboxAuth;
    private volatile String sessionUpstreamHost;
    private volatile int sessionUpstreamPort;
    private volatile boolean sessionOnlineMode;

    private volatile String eduUsername = "Player";
    private volatile UUID eduUuid;
    private volatile JsonObject eduClientData;
    private volatile boolean isEducationClient;
    private volatile boolean sentDownstreamLoginSuccess;
    private volatile boolean sentDownstreamResourcePacks;
    private volatile boolean sentDownstreamStartGame;
    private volatile boolean upstreamLoggedIn;
    private volatile boolean transferred;
    private volatile boolean transferring;

    // Gateway transfer probe: if a server sends an empty ResourcePacksInfoPacket,
    // hold it briefly to see if it immediately sends TransferPacket (e.g. Hive gateway -> hub).
    // That way the real hub's ResourcePacksInfoPacket and StartGamePacket go straight to the client!
    private final Object probeLock = new Object();
    private volatile boolean probingEmptyPacks;
    private volatile boolean flushingDeferredPacks;
    private ResourcePacksInfoPacket heldPacksInfo;
    private ResourcePackStackPacket heldPacksStack;
    private final List<BedrockPacket> deferredPackets = new ArrayList<>();
    private ScheduledFuture<?> probeFlushTask;

    public ProxySession(
            ProxyConfig config,
            XboxAuthManager defaultXboxAuth,
            EventLoopGroup upstreamGroup,
            TransferRedirectCache transferRedirects,
            BedrockServerSession downstream,
            Consumer<ProxySession> onClosed
    ) {
        this.config = config;
        this.defaultXboxAuth = defaultXboxAuth;
        this.upstreamGroup = upstreamGroup;
        this.transferRedirects = transferRedirects;
        this.downstream = downstream;
        this.onClosed = onClosed;
        this.translator = new PacketTranslator(config.proxy().logPackets());
        this.sessionXboxAuth = defaultXboxAuth;
        this.sessionUpstreamHost = config.upstream().host();
        this.sessionUpstreamPort = config.upstream().port();
        this.sessionOnlineMode = config.upstream().onlineMode();
    }

    public void init() {
        downstream.setCodec(BedrockCompat.CODEC);
        downstream.setPacketHandler(new DownstreamHandler());
        installErrorLogger(downstream.getPeer().getChannel(), "Downstream");
    }

    private void installErrorLogger(Channel channel, String side) {
        if (channel == null || channel.pipeline().get("ee2be-error-logger") != null) {
            return;
        }
        channel.pipeline().addLast("ee2be-error-logger", new ChannelInboundHandlerAdapter() {
            @Override
            public void exceptionCaught(ChannelHandlerContext ctx, Throwable cause) {
                log.warn("[Session:{}] {} pipeline error: {}",
                        eduUsername, side, cause.getMessage() != null ? cause.getMessage() : cause.getClass().getSimpleName());
                log.debug("[Session:{}] {} pipeline stacktrace", eduUsername, side, cause);
            }
        });
    }

    public void close(String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        onClosed.accept(this);
        discardProbeBuffer();

        BedrockClientSession up = this.upstream;
        if (up != null && up.isConnected()) {
            try {
                up.disconnect(reason);
            } catch (Exception ignored) {
            }
        }
        if (downstream.isConnected()) {
            try {
                downstream.disconnect(reason);
            } catch (Exception ignored) {
            }
        }
    }

    private void discardProbeBuffer() {
        synchronized (probeLock) {
            probingEmptyPacks = false;
            flushingDeferredPacks = false;
            if (probeFlushTask != null) {
                probeFlushTask.cancel(false);
                probeFlushTask = null;
            }
            heldPacksInfo = null;
            heldPacksStack = null;
            for (BedrockPacket pkt : deferredPackets) {
                ReferenceCountUtil.safeRelease(pkt);
            }
            deferredPackets.clear();
        }
    }

    private void beginDeferredFlush() {
        ResourcePacksInfoPacket info;
        synchronized (probeLock) {
            if (!probingEmptyPacks || closed.get()) {
                return;
            }
            probingEmptyPacks = false;
            flushingDeferredPacks = true;
            info = heldPacksInfo;
            heldPacksInfo = null;
            probeFlushTask = null;
        }
        if (info != null && downstream.isConnected()) {
            sentDownstreamResourcePacks = true;
            log.debug("[Session:{}] No gateway transfer detected; flushing deferred ResourcePacksInfoPacket", eduUsername);
            downstream.sendPacket(info);
        }
    }

    private void flushDeferredGameplayPackets() {
        List<BedrockPacket> toSend;
        synchronized (probeLock) {
            flushingDeferredPacks = false;
            heldPacksStack = null;
            toSend = new ArrayList<>(deferredPackets);
            deferredPackets.clear();
        }
        for (BedrockPacket pkt : toSend) {
            if (!downstream.isConnected()) {
                ReferenceCountUtil.safeRelease(pkt);
                continue;
            }
            if (pkt instanceof StartGamePacket sg) {
                sentDownstreamStartGame = true;
                translator.setInitialEntityIds(sg.getRuntimeEntityId(), sg.getUniqueEntityId());
                log.info("[Session:{}] Forwarding StartGamePacket to Education client (dim={}, pos={}, runtimeId={})",
                        eduUsername, sg.getDimensionId(), sg.getPlayerPosition(), sg.getRuntimeEntityId());
            }
            BedrockPacket translated = translator.translateServerToClient(pkt, downstreamCodec);
            if (translated != null) {
                downstream.sendPacket(translated); // transfers our retained ref to downstream
            } else {
                ReferenceCountUtil.safeRelease(pkt);
            }
        }
    }

    private void connectUpstream() {
        InetSocketAddress redirect = transferRedirects.consume(eduUuid);
        if (redirect != null) {
            log.info("[Session:{}] Applying pending server transfer redirect -> {}:{}",
                    eduUsername, redirect.getHostString(), redirect.getPort());
            connectUpstream(redirect);
            return;
        }
        connectUpstream(new InetSocketAddress(sessionUpstreamHost, sessionUpstreamPort));
    }

    private void connectUpstream(InetSocketAddress target) {
        CompletableFuture.runAsync(() -> {
            try {
                int configuredProtocol = config.upstream().protocolVersion();
                int detectedProtocol = (configuredProtocol > 0) ? configuredProtocol : resolveUpstreamProtocol(target);
                BedrockCodec codec = CodecRegistry.resolveUpstreamCodec(
                        detectedProtocol,
                        downstreamCodec.getProtocolVersion(),
                        configuredProtocol
                );
                if (configuredProtocol <= 0 && CodecRegistry.getBedrockCodec(detectedProtocol) == null) {
                    log.info("[Session:{}] Upstream protocol {} not directly registered; using compatible codec {} ({})",
                            eduUsername, detectedProtocol, codec.getProtocolVersion(), codec.getMinecraftVersion());
                }
                this.upstreamCodec = codec;

                // Prepare Xbox Live (or offline) credentials before connecting
                if (sessionOnlineMode) {
                    this.upstreamCredentials = sessionXboxAuth.buildOnlineCredentials(codec.getProtocolVersion());
                } else {
                    String offlineName = config.upstream().offlineUsername().isBlank()
                            ? eduUsername
                            : config.upstream().offlineUsername();
                    UUID offlineUuid = (eduUuid != null) ? eduUuid : UUID.randomUUID();
                    this.upstreamCredentials = sessionXboxAuth.buildOfflineCredentials(offlineName, offlineUuid);
                }

                translator.setPlayerUuids(eduUuid, upstreamCredentials.uuid());

                log.info("[Session:{}] Connecting to upstream Bedrock server {}:{} (protocol={}, auth={})",
                        eduUsername, target.getHostString(), target.getPort(),
                        codec.getProtocolVersion(),
                        sessionOnlineMode ? "Xbox:" + upstreamCredentials.displayName() : "Offline");

                new Bootstrap()
                        .channelFactory(RakChannelFactory.client(NioDatagramChannel.class))
                        .group(upstreamGroup)
                        .option(RakChannelOption.RAK_PROTOCOL_VERSION, 11)
                        .option(RakChannelOption.RAK_COMPATIBILITY_MODE, true)
                        .handler(new BedrockClientInitializer() {
                            @Override
                            protected void initSession(BedrockClientSession session) {
                                ProxySession.this.upstreamLoggedIn = false;
                                ProxySession.this.upstream = session;
                                ProxySession.this.transferring = false;
                                session.setCodec(upstreamCodec);
                                definitions.applyTo(session.getPeer().getCodecHelper());
                                installErrorLogger(session.getPeer().getChannel(), "Upstream");
                                session.setPacketHandler(new UpstreamHandler(session, target));

                                RequestNetworkSettingsPacket req = new RequestNetworkSettingsPacket();
                                req.setProtocolVersion(upstreamCodec.getProtocolVersion());
                                session.sendPacketImmediately(req);
                            }
                        })
                        .connect(target)
                        .addListener((ChannelFutureListener) future -> {
                            if (!future.isSuccess()) {
                                log.error("[Session:{}] Failed to connect to upstream {}:{}: {}",
                                        eduUsername, target.getHostString(), target.getPort(),
                                        future.cause() != null ? future.cause().getMessage() : "unknown error");
                                close("Could not connect to upstream Bedrock server");
                            }
                        });
            } catch (Exception e) {
                log.error("[Session:{}] Failed to prepare upstream connection: {}", eduUsername, e.getMessage(), e);
                close("Upstream connection error: " + e.getMessage());
            }
        });
    }

    private int resolveUpstreamProtocol(InetSocketAddress target) {
        BedrockPong pong = UpstreamPinger.ping(target, 2000);
        if (pong != null && pong.protocolVersion() > 0) {
            log.info("[Session:{}] Auto-detected upstream Bedrock server protocol: {} ({})",
                    eduUsername, pong.protocolVersion(), pong.version());
            return pong.protocolVersion();
        }
        int fallback = CodecRegistry.defaultUpstreamForDownstream(downstreamCodec.getProtocolVersion()).getProtocolVersion();
        log.info("[Session:{}] Upstream ping unavailable; defaulting to protocol {}", eduUsername, fallback);
        return fallback;
    }

    private static CompressionStrategy strategyFor(PacketCompressionAlgorithm algorithm) {
        return switch (algorithm) {
            case ZLIB -> {
                ZlibCompression zlib = new ZlibCompression(Zlib.RAW);
                zlib.setLevel(6);
                yield new SimpleCompressionStrategy(zlib);
            }
            case SNAPPY -> new SimpleCompressionStrategy(new SnappyCompression());
            case NONE -> new SimpleCompressionStrategy(new NoopCompression());
        };
    }

    /**
     * Handles packets arriving from the Minecraft: Education Edition client.
     */
    private final class DownstreamHandler implements BedrockPacketHandler {

        @Override
        public void onDisconnect(CharSequence reason) {
            log.info("[Session:{}] Education client disconnected: {}", eduUsername, reason);
            close("Client disconnected");
        }

        @Override
        public PacketSignal handle(RequestNetworkSettingsPacket packet) {
            int proto = packet.getProtocolVersion();
            BedrockCodec codec = CodecRegistry.resolveDownstreamCodec(proto);
            if (codec == null) {
                log.warn("[Session] Unsupported Education/Bedrock client protocol version: {}", proto);
                downstream.setCodec(BedrockCompat.disconnectCompat(proto));
                close("Unsupported Minecraft protocol version: " + proto);
                return PacketSignal.HANDLED;
            }

            downstreamCodec = codec;
            downstream.setCodec(codec);
            definitions.applyTo(downstream.getPeer().getCodecHelper());
            log.info("[Session] Downstream client requested protocol {} ({})", proto, codec.getMinecraftVersion());

            NetworkSettingsPacket response = new NetworkSettingsPacket();
            response.setCompressionAlgorithm(PacketCompressionAlgorithm.ZLIB);
            response.setCompressionThreshold(512);
            downstream.sendPacketImmediately(response);
            downstream.getPeer().setCompression(strategyFor(PacketCompressionAlgorithm.ZLIB));
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(LoginPacket packet) {
            try {
                AuthPayload authPayload = packet.getAuthPayload();
                if (authPayload == null || authPayload.getAuthType() == AuthType.GUEST) {
                    close("Guest accounts are not supported");
                    return PacketSignal.HANDLED;
                }

                ChainValidationResult result = EncryptionUtils.validatePayload(authPayload);
                PublicKey identityKey = result.identityClaims().parsedIdentityPublicKey();

                // Verify NetherNet transport key binding (prevents login replay)
                Channel channel = downstream.getPeer().getChannel();
                TransportIdentityBinding.Result binding = TransportIdentityBinding.verifyLogin(channel, identityKey);
                if (binding == TransportIdentityBinding.Result.MISMATCH
                        || binding == TransportIdentityBinding.Result.SPENT) {
                    log.warn("[Session] Rejected login: transport identity key mismatch ({})", binding);
                    close("Invalid login signature for this NetherNet connection");
                    return PacketSignal.HANDLED;
                }

                byte[] clientDataBytes = EncryptionUtils.verifyClientData(packet.getClientJwt(), identityKey);
                if (clientDataBytes == null) {
                    close("Invalid client data signature");
                    return PacketSignal.HANDLED;
                }

                JsonObject clientData = JsonParser.parseString(
                        new String(clientDataBytes, StandardCharsets.UTF_8)).getAsJsonObject();
                eduClientData = clientData;

                boolean isEdu = clientData.has("EduTokenChain")
                        && !clientData.get("EduTokenChain").isJsonNull()
                        && !clientData.get("EduTokenChain").getAsString().isBlank();
                isEducationClient = isEdu;

                String serverToken = null;
                if (isEdu) {
                    String eduTokenChain = clientData.get("EduTokenChain").getAsString();
                    try {
                        serverToken = EncryptionUtils.extractServerTokenFromEduTokenChain(eduTokenChain);
                    } catch (Exception e) {
                        log.warn("[Session] Could not extract Education server token: {}", e.getMessage());
                    }

                    if (config.proxy().validateEduToken()) {
                        EducationTokenValidationResult eduResult = EncryptionUtils.validateEducationToken(serverToken);
                        if (eduResult.getStatus() == EducationTokenValidationResult.Status.EXPIRED) {
                            close("Your Education Edition session has expired. Please restart Minecraft Education Edition.");
                            return PacketSignal.HANDLED;
                        }
                        if (eduResult.getStatus() != EducationTokenValidationResult.Status.VALID) {
                            log.warn("[Session] Education token validation failed: {}", eduResult.getStatus());
                            close("Education Edition token verification failed.");
                            return PacketSignal.HANDLED;
                        }
                    }

                    // Ensure we switch to the Education codec variant (e.g. v898 -> v898.EDUCATION_CODEC)
                    BedrockCodec eduCodec = CodecRegistry.getEducationCodec(downstreamCodec.getProtocolVersion());
                    if (eduCodec != null) {
                        downstreamCodec = eduCodec;
                        downstream.setCodec(eduCodec);
                        definitions.applyTo(downstream.getPeer().getCodecHelper());
                    }
                }

                // Extract display name and UUID (handling Education 26.30 self-signed chain layout)
                ChainValidationResult.IdentityData extra = result.identityClaims().extraData;
                String displayName = extra != null ? extra.displayName : null;
                if ((displayName == null || displayName.isBlank()) && clientData.has("ThirdPartyName")) {
                    displayName = clientData.get("ThirdPartyName").getAsString();
                }
                eduUsername = (displayName != null && !displayName.isBlank()) ? displayName : "EduPlayer";

                UUID identity = extra != null ? extra.identity : null;
                if ((identity == null || EMPTY_XID_IDENTITY.equals(identity)) && clientData.has("SelfSignedId")) {
                    try {
                        identity = UUID.fromString(clientData.get("SelfSignedId").getAsString());
                    } catch (IllegalArgumentException ignored) {
                    }
                }
                eduUuid = (identity != null) ? identity : UUID.randomUUID();

                log.info("[Session:{}] Authenticated downstream {} client (uuid={}, protocol={})",
                        eduUsername, isEdu ? "Education Edition" : "Bedrock",
                        eduUuid, downstreamCodec.getProtocolVersion());

                // Education Edition expects ServerToClientHandshakePacket carrying its MESS server token
                // (without enabling Bedrock AES encryption since NetherNet uses DTLS)
                if (isEdu && serverToken != null) {
                    String handshakeJwt = EncryptionUtils.createHandshakeJwt(
                            EncryptionUtils.createKeyPair(),
                            EncryptionUtils.generateRandomToken(),
                            serverToken
                    );
                    ServerToClientHandshakePacket handshake = new ServerToClientHandshakePacket();
                    handshake.setJwt(handshakeJwt);
                    downstream.sendPacketImmediately(handshake);
                }

                if (sessionOnlineMode && !sessionXboxAuth.isAuthenticated()) {
                    log.info("[Session:{}] Xbox Live account is not signed in yet", eduUsername);
                    close("§c§lXbox Sign-In Required\n§fRun 'auth' in the EE2BE CLI console and reconnect");
                    return PacketSignal.HANDLED;
                }

                // Now establish the upstream RakNet connection to the target Bedrock server
                connectUpstream();
            } catch (Exception e) {
                log.error("[Session] Error handling downstream LoginPacket: {}", e.getMessage(), e);
                close("Login failed: " + e.getMessage());
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ClientToServerHandshakePacket packet) {
            // Handled locally for Education Edition DTLS handshake; never forward to upstream
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ResourcePackClientResponsePacket packet) {
            // If we buffered a 0-pack handshake to check for a gateway transfer and none occurred,
            // complete the client's resource pack handshake locally before flushing deferred packets.
            if (flushingDeferredPacks) {
                if (packet.getStatus() == ResourcePackClientResponsePacket.Status.HAVE_ALL_PACKS) {
                    ResourcePackStackPacket stack;
                    synchronized (probeLock) {
                        stack = heldPacksStack;
                        heldPacksStack = null;
                    }
                    if (stack != null && downstream.isConnected()) {
                        downstream.sendPacket(stack);
                    }
                    return PacketSignal.HANDLED;
                } else if (packet.getStatus() == ResourcePackClientResponsePacket.Status.COMPLETED) {
                    flushDeferredGameplayPackets();
                    return PacketSignal.HANDLED;
                }
            }
            return PacketSignal.UNHANDLED;
        }

        @Override
        public PacketSignal handlePacket(BedrockPacket packet) {
            // Dispatch handshake packets to their typed handlers above
            if (packet instanceof RequestNetworkSettingsPacket
                    || packet instanceof LoginPacket
                    || packet instanceof ClientToServerHandshakePacket) {
                return packet.handle(this);
            }
            if (packet instanceof ResourcePackClientResponsePacket rpResp) {
                if (handle(rpResp) == PacketSignal.HANDLED) {
                    return PacketSignal.HANDLED;
                }
            }

            BedrockClientSession up = upstream;
            if (up == null || !up.isConnected() || upstreamCodec == null || !upstreamLoggedIn) {
                return PacketSignal.HANDLED;
            }

            BedrockPacket translated = translator.translateClientToServer(packet, upstreamCodec);
            if (translated != null) {
                ReferenceCountUtil.retain(translated);
                up.sendPacket(translated);
            }
            return PacketSignal.HANDLED;
        }
    }

    private static String extractEduOid(String serverToken, UUID fallbackUuid) {
        if (serverToken != null) {
            String[] parts = serverToken.split("\\|");
            if (parts.length >= 2 && !parts[1].isBlank()) {
                return parts[1].trim();
            }
        }
        return fallbackUuid != null ? fallbackUuid.toString() : "unknown";
    }

    /**
     * Handles packets arriving from the upstream Bedrock Edition server.
     */
    private final class UpstreamHandler implements BedrockPacketHandler {
        private final BedrockClientSession session;
        private final InetSocketAddress targetAddress;

        UpstreamHandler(BedrockClientSession session, InetSocketAddress targetAddress) {
            this.session = session;
            this.targetAddress = targetAddress;
        }

        @Override
        public void onDisconnect(CharSequence reason) {
            if (transferring && ProxySession.this.upstream != session) {
                return;
            }
            if (transferring) {
                log.debug("[Session:{}] Old upstream closed during server transfer: {}", eduUsername, reason);
                return;
            }
            log.info("[Session:{}] Upstream Bedrock server disconnected: {}", eduUsername, reason);
            close("Upstream disconnected: " + reason);
        }

        @Override
        public PacketSignal handle(NetworkSettingsPacket packet) {
            PacketCompressionAlgorithm algo = packet.getCompressionAlgorithm();
            if (algo == null) {
                algo = PacketCompressionAlgorithm.ZLIB;
            }
            session.getPeer().setCompression(strategyFor(algo));
            log.debug("[Session:{}] Upstream compression negotiated: {} (threshold={})",
                    eduUsername, algo, packet.getCompressionThreshold());

            try {
                String serverAddress = targetAddress.getHostString() + ":" + targetAddress.getPort();
                String clientDataJwt = XboxAuthManager.buildSignedClientDataJwt(
                        eduClientData,
                        upstreamCredentials.sessionKeyPair(),
                        serverAddress,
                        upstreamCodec.getMinecraftVersion(),
                        upstreamCredentials.displayName(),
                        upstreamCredentials.uuid(),
                        config.proxy().forwardSkin()
                );

                LoginPacket login = new LoginPacket();
                login.setProtocolVersion(upstreamCodec.getProtocolVersion());
                login.setAuthPayload(upstreamCredentials.authPayload());
                login.setClientJwt(clientDataJwt);
                session.sendPacketImmediately(login);
            } catch (Exception e) {
                log.error("[Session:{}] Failed to send upstream LoginPacket: {}", eduUsername, e.getMessage(), e);
                close("Failed to authenticate with upstream server");
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(TransferPacket packet) {
            String newHost = packet.getAddress();
            int newPort = packet.getPort();
            boolean wasProbing = probingEmptyPacks;
            if (wasProbing || !sentDownstreamStartGame) {
                // Pre-StartGame gateway transfer (e.g. geo.hivebedrock.network -> geo.hivebedrock.cloud):
                // reconnect upstream transparently so the target server's real ResourcePacksInfoPacket
                // and StartGamePacket go straight to the Education Edition client!
                discardProbeBuffer();
                log.info("[Session:{}] Intercepted gateway TransferPacket -> {}:{} before client StartGame! "
                        + "Target server's resource packs and world will be sent directly to client.",
                        eduUsername, newHost, newPort);
                transferring = true;
                upstreamLoggedIn = false;
                try {
                    session.disconnect("Transferring");
                } catch (Exception ignored) {
                }
                connectUpstream(new InetSocketAddress(newHost, newPort));
                return PacketSignal.HANDLED;
            }

            // Mid-game server transfer (after StartGamePacket has already been sent):
            // Follow ViaProxy's TransferProvider pattern so the client gets a clean
            // ResourcePacksInfoPacket, StartGamePacket, custom blocks, and inventory on reconnect.
            log.info("[Session:{}] Mid-game TransferPacket -> {}:{} (saved redirect for next reconnect)",
                    eduUsername, newHost, newPort);
            transferRedirects.put(eduUuid, new InetSocketAddress(newHost, newPort));
            close("§a§lTransfer: §e" + newHost + ":" + newPort + "\n§fReconnect with the same Connection ID");
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ServerToClientHandshakePacket packet) {
            try {
                // Perform ECDH key agreement with the upstream Bedrock server and enable AES-256-GCM
                JsonWebSignature jws = new JsonWebSignature();
                jws.setCompactSerialization(packet.getJwt());
                String serverPublicKeyB64 = jws.getHeader("x5u");
                PublicKey serverPublicKey = EncryptionUtils.parseKey(serverPublicKeyB64);

                JsonObject payload = JsonParser.parseString(jws.getUnverifiedPayload()).getAsJsonObject();
                byte[] salt = Base64.getDecoder().decode(payload.get("salt").getAsString());

                SecretKey secretKey = EncryptionUtils.getSecretKey(
                        upstreamCredentials.sessionKeyPair().getPrivate(),
                        serverPublicKey,
                        salt
                );
                session.enableEncryption(secretKey);

                session.sendPacketImmediately(new ClientToServerHandshakePacket());
                log.debug("[Session:{}] Upstream Bedrock encryption enabled", eduUsername);
            } catch (Exception e) {
                log.error("[Session:{}] Upstream encryption handshake failed: {}", eduUsername, e.getMessage(), e);
                close("Upstream encryption handshake failed");
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(DisconnectPacket packet) {
            log.info("[Session:{}] Upstream kicked player: {}", eduUsername, packet.getKickMessage());
            if (downstream.isConnected()) {
                downstream.sendPacketImmediately(packet);
            }
            close("Upstream disconnect");
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ResourcePacksInfoPacket packet) {
            if (sentDownstreamResourcePacks) {
                // Downstream client already completed resource pack handshake before transfer;
                // answer the new upstream server directly so it proceeds to StartGamePacket.
                log.info("[Session:{}] Auto-answering post-transfer ResourcePacksInfoPacket (HAVE_ALL_PACKS)", eduUsername);
                ResourcePackClientResponsePacket resp = new ResourcePackClientResponsePacket();
                resp.setStatus(ResourcePackClientResponsePacket.Status.HAVE_ALL_PACKS);
                session.sendPacketImmediately(resp);
                return PacketSignal.HANDLED;
            }

            // If this initial server advertises 0 resource packs, probe briefly for a gateway TransferPacket
            // (like Hive's geo.hivebedrock.network -> geo.hivebedrock.cloud) so the real server's resource packs
            // can be forwarded cleanly to the Education Edition client.
            if (!transferred && (packet.getResourcePackInfos() == null || packet.getResourcePackInfos().isEmpty())) {
                synchronized (probeLock) {
                    probingEmptyPacks = true;
                    heldPacksInfo = packet;
                }
                log.debug("[Session:{}] Empty ResourcePacksInfoPacket received; probing briefly for gateway transfer...",
                        eduUsername);
                ResourcePackClientResponsePacket resp = new ResourcePackClientResponsePacket();
                resp.setStatus(ResourcePackClientResponsePacket.Status.HAVE_ALL_PACKS);
                session.sendPacketImmediately(resp);
                return PacketSignal.HANDLED;
            }

            sentDownstreamResourcePacks = true;
            int packCount = packet.getResourcePackInfos() != null ? packet.getResourcePackInfos().size() : 0;
            log.info("[Session:{}] Forwarding ResourcePacksInfoPacket ({} packs, forced={}) to Education client",
                    eduUsername, packCount, packet.isForcedToAccept());
            if (downstream.isConnected()) {
                ReferenceCountUtil.retain(packet);
                downstream.sendPacket(packet);
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ResourcePackStackPacket packet) {
            if (probingEmptyPacks) {
                synchronized (probeLock) {
                    heldPacksStack = packet;
                }
                ResourcePackClientResponsePacket resp = new ResourcePackClientResponsePacket();
                resp.setStatus(ResourcePackClientResponsePacket.Status.COMPLETED);
                session.sendPacketImmediately(resp);
                return PacketSignal.HANDLED;
            }
            if (transferred) {
                log.info("[Session:{}] Auto-answering post-transfer ResourcePackStackPacket (COMPLETED)", eduUsername);
                ResourcePackClientResponsePacket resp = new ResourcePackClientResponsePacket();
                resp.setStatus(ResourcePackClientResponsePacket.Status.COMPLETED);
                session.sendPacketImmediately(resp);
                return PacketSignal.HANDLED;
            }
            if (downstream.isConnected()) {
                ReferenceCountUtil.retain(packet);
                downstream.sendPacket(packet);
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(ItemComponentPacket packet) {
            definitions.registerItems(packet.getItems());
            if (probingEmptyPacks || flushingDeferredPacks) {
                synchronized (probeLock) {
                    if (probingEmptyPacks || flushingDeferredPacks) {
                        ReferenceCountUtil.retain(packet);
                        deferredPackets.add(packet);
                        return PacketSignal.HANDLED;
                    }
                }
            }
            if (downstream.isConnected() && downstreamCodec != null) {
                BedrockPacket translated = translator.translateServerToClient(packet, downstreamCodec);
                if (translated != null) {
                    ReferenceCountUtil.retain(translated);
                    downstream.sendPacket(translated);
                }
            }
            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handle(StartGamePacket packet) {
            definitions.registerItems(packet.getItemDefinitions());

            if (probingEmptyPacks || flushingDeferredPacks) {
                synchronized (probeLock) {
                    if (probingEmptyPacks || flushingDeferredPacks) {
                        ReferenceCountUtil.retain(packet);
                        deferredPackets.add(packet);
                        if (probingEmptyPacks && probeFlushTask == null) {
                            probeFlushTask = upstreamGroup.schedule(
                                    ProxySession.this::beginDeferredFlush, 500, TimeUnit.MILLISECONDS);
                        }
                        return PacketSignal.HANDLED;
                    }
                }
            }

            if (!sentDownstreamStartGame) {
                sentDownstreamStartGame = true;
                translator.setInitialEntityIds(packet.getRuntimeEntityId(), packet.getUniqueEntityId());
                log.info("[Session:{}] Forwarding StartGamePacket to Education client (dim={}, pos={}, runtimeId={})",
                        eduUsername, packet.getDimensionId(), packet.getPlayerPosition(), packet.getRuntimeEntityId());
                BedrockPacket translated = translator.translateServerToClient(packet, downstreamCodec);
                if (translated != null && downstream.isConnected()) {
                    ReferenceCountUtil.retain(translated);
                    downstream.sendPacket(translated);
                }
                return PacketSignal.HANDLED;
            }

            // Post-transfer StartGamePacket: Bedrock/Education clients ignore a second StartGamePacket.
            // Update upstream entity ID mapping, force a real dimension swap (dim -> other -> targetDim)
            // so the client clears the old server's chunks/entities, and notify the new upstream server.
            translator.setUpstreamEntityIds(packet.getRuntimeEntityId(), packet.getUniqueEntityId());
            log.info("[Session:{}] Handling post-transfer StartGamePacket (dim={}, pos={}, upstreamId={} -> downstreamId={})",
                    eduUsername, packet.getDimensionId(), packet.getPlayerPosition(),
                    packet.getRuntimeEntityId(), translator.getDownstreamRuntimeEntityId());
            translator.translateServerToClient(packet, downstreamCodec);

            if (downstream.isConnected()) {
                int targetDim = packet.getDimensionId();
                int tempDim = (targetDim == 0) ? 1 : 0;

                ChangeDimensionPacket dimOut = new ChangeDimensionPacket();
                dimOut.setDimension(tempDim);
                dimOut.setPosition(packet.getPlayerPosition());
                dimOut.setRespawn(true);
                downstream.sendPacket(dimOut);

                ChangeDimensionPacket dimIn = new ChangeDimensionPacket();
                dimIn.setDimension(targetDim);
                dimIn.setPosition(packet.getPlayerPosition());
                dimIn.setRespawn(true);
                downstream.sendPacket(dimIn);

                SetPlayerGameTypePacket gameType = new SetPlayerGameTypePacket();
                gameType.setGamemode(packet.getPlayerGameType().ordinal());
                downstream.sendPacket(gameType);

                MovePlayerPacket move = new MovePlayerPacket();
                move.setRuntimeEntityId(translator.getDownstreamRuntimeEntityId());
                move.setPosition(packet.getPlayerPosition());
                move.setRotation(org.cloudburstmc.math.vector.Vector3f.from(
                        packet.getRotation().getX(), packet.getRotation().getY(), packet.getRotation().getY()));
                move.setMode(MovePlayerPacket.Mode.TELEPORT);
                move.setTeleportationCause(MovePlayerPacket.TeleportationCause.BEHAVIOR);
                move.setOnGround(false);
                downstream.sendPacket(move);
            }

            // Prompt the new upstream server to stream chunks and spawn the player
            RequestChunkRadiusPacket chunkRadius = new RequestChunkRadiusPacket();
            chunkRadius.setRadius(8);
            chunkRadius.setMaxRadius(16);
            session.sendPacket(chunkRadius);

            SetLocalPlayerAsInitializedPacket init = new SetLocalPlayerAsInitializedPacket();
            init.setRuntimeEntityId(packet.getRuntimeEntityId());
            session.sendPacket(init);

            return PacketSignal.HANDLED;
        }

        @Override
        public PacketSignal handlePacket(BedrockPacket packet) {
            if (packet instanceof NetworkSettingsPacket
                    || packet instanceof ServerToClientHandshakePacket
                    || packet instanceof DisconnectPacket
                    || packet instanceof TransferPacket
                    || packet instanceof ResourcePacksInfoPacket
                    || packet instanceof ResourcePackStackPacket
                    || packet instanceof ItemComponentPacket
                    || packet instanceof StartGamePacket) {
                return packet.handle(this);
            }

            if (!downstream.isConnected() || downstreamCodec == null) {
                return PacketSignal.HANDLED;
            }

            if (packet instanceof PlayStatusPacket playStatus) {
                if (playStatus.getStatus() == PlayStatusPacket.Status.LOGIN_SUCCESS) {
                    upstreamLoggedIn = true;
                    if (sentDownstreamLoginSuccess) {
                        log.info("[Session:{}] Upstream transfer login succeeded!", eduUsername);
                        return PacketSignal.HANDLED;
                    }
                    sentDownstreamLoginSuccess = true;
                    log.info("[Session:{}] Upstream login succeeded! Bridging gameplay...", eduUsername);
                } else if (playStatus.getStatus() == PlayStatusPacket.Status.PLAYER_SPAWN) {
                    log.info("[Session:{}] Player spawned in world!", eduUsername);
                } else {
                    log.warn("[Session:{}] Upstream sent PlayStatus: {}", eduUsername, playStatus.getStatus());
                }
            }

            if (probingEmptyPacks || flushingDeferredPacks) {
                synchronized (probeLock) {
                    if (probingEmptyPacks || flushingDeferredPacks) {
                        ReferenceCountUtil.retain(packet);
                        deferredPackets.add(packet);
                        return PacketSignal.HANDLED;
                    }
                }
            }

            BedrockPacket translated = translator.translateServerToClient(packet, downstreamCodec);
            if (translated != null) {
                ReferenceCountUtil.retain(translated);
                downstream.sendPacket(translated);
            }
            return PacketSignal.HANDLED;
        }
    }
}
