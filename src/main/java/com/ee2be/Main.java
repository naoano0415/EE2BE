package com.ee2be;

import com.ee2be.auth.XboxAuthManager;
import com.ee2be.config.ProxyConfig;
import com.ee2be.nethernet.NetherNetListener;
import com.ee2be.proxy.ProxySession;
import com.ee2be.proxy.TransferRedirectCache;
import com.ee2be.proxy.UpstreamPinger;
import io.netty.channel.EventLoopGroup;
import io.netty.channel.MultiThreadIoEventLoopGroup;
import io.netty.channel.nio.NioIoHandler;
import org.cloudburstmc.protocol.bedrock.BedrockPong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Legacy CLI entry point for EE2BE (Minecraft: Education Edition -> Bedrock Edition Proxy).
 */
public final class Main {
    private static final Logger log = LoggerFactory.getLogger(Main.class);

    public static void main(String[] args) {
        Path configPath = (args.length > 0) ? Path.of(args[0]) : Path.of("config.yml");

        log.info("=================================================================");
        log.info("  EE2BE CLI - Minecraft: Education Edition -> Bedrock Proxy");
        log.info("  Transport: NetherNet (WebRTC / Xbox RPC Signaling) -> RakNet");
        log.info("=================================================================");

        ProxyConfig config;
        try {
            config = ProxyConfig.loadOrCreate(configPath);
        } catch (Exception e) {
            log.error("Failed to load configuration from {}: {}", configPath, e.getMessage(), e);
            System.exit(1);
            return;
        }

        ProxyConfig.UpstreamConfig up = config.upstream();
        log.info("Upstream Bedrock Server : {}:{} (online-mode={})", up.host(), up.port(), up.onlineMode());

        BedrockPong pong = UpstreamPinger.ping(new InetSocketAddress(up.host(), up.port()), 2500);
        if (pong != null) {
            String motd = pong.motd() != null ? pong.motd().replaceAll("§.", "") : "";
            log.info("Upstream Server Ping    : \"{}\" | version={} (protocol={}) | players={}/{}",
                    motd, pong.version(), pong.protocolVersion(), pong.playerCount(), pong.maximumPlayerCount());
        } else {
            log.warn("Upstream Server Ping    : no response (server may be offline or block RakNet ping)");
        }

        XboxAuthManager xboxAuth = new XboxAuthManager(up.xboxAuthFile());
        if (up.onlineMode()) {
            if (!xboxAuth.loadCached()) {
                log.info("No cached Xbox Live session found. Starting interactive sign-in...");
                try {
                    xboxAuth.loginInteractive();
                } catch (Exception e) {
                    log.error("Xbox Live authentication failed: {}", e.getMessage(), e);
                    log.error("You can retry later with the 'auth' command, or set online-mode: false in config.yml.");
                }
            }
        } else {
            log.info("Running in offline mode (Xbox Live authentication skipped)");
        }

        EventLoopGroup upstreamGroup = new MultiThreadIoEventLoopGroup(
                Math.max(2, Runtime.getRuntime().availableProcessors()),
                NioIoHandler.newFactory()
        );
        TransferRedirectCache transferRedirects = new TransferRedirectCache();
        Set<ProxySession> activeSessions = ConcurrentHashMap.newKeySet();

        NetherNetListener listener = new NetherNetListener(config, downstream -> {
            ProxySession session = new ProxySession(
                    config,
                    xboxAuth,
                    upstreamGroup,
                    transferRedirects,
                    downstream,
                    activeSessions::remove
            );
            activeSessions.add(session);
            session.init();
        });

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            log.info("Shutting down EE2BE CLI...");
            for (ProxySession s : activeSessions) {
                s.close("Proxy shutting down");
            }
            activeSessions.clear();
            listener.shutdown();
            upstreamGroup.shutdownGracefully(100, 500, TimeUnit.MILLISECONDS).syncUninterruptibly();
            log.info("Goodbye!");
        }, "ee2be-shutdown"));

        try {
            listener.start();
        } catch (Exception e) {
            log.error("Failed to start NetherNet listener: {}", e.getMessage(), e);
            System.exit(1);
            return;
        }

        log.info("EE2BE CLI is ready! Type 'help' for console commands, or 'stop' to exit.");
        runConsoleLoop(config, xboxAuth, listener, activeSessions);
        System.exit(0);
    }

    private static void runConsoleLoop(
            ProxyConfig config,
            XboxAuthManager xboxAuth,
            NetherNetListener listener,
            Set<ProxySession> activeSessions
    ) {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                String trimmed = line.trim();
                if (trimmed.isEmpty()) continue;

                String[] parts = trimmed.split("\\s+");
                String cmd = parts[0].toLowerCase();

                switch (cmd) {
                    case "help", "?" -> {
                        log.info("Available commands:");
                        log.info("  status               - Show Connection ID, signaling state, and active sessions");
                        log.info("  auth                 - Sign in to Xbox Live (if not already authenticated)");
                        log.info("  reauth               - Sign out and sign in with a different Xbox Live account");
                        log.info("  target <host> [port] - Change upstream Bedrock server at runtime");
                        log.info("  stop / exit / quit   - Stop the proxy");
                    }
                    case "status" -> {
                        ProxyConfig.UpstreamConfig up = config.upstream();
                        log.info("Connection ID : {}", listener.getFullConnectionId());
                        log.info("Signaling     : {}", listener.isSignalingConnected() ? "CONNECTED" : "CONNECTING / OFFLINE");
                        log.info("Upstream      : {}:{} (online-mode={})", up.host(), up.port(), up.onlineMode());
                        log.info("Xbox Account  : {}", xboxAuth.isAuthenticated() ? xboxAuth.getDisplayName() : "Not signed in");
                        log.info("Active Players: {}", activeSessions.size());
                    }
                    case "auth" -> {
                        if (xboxAuth.isAuthenticated()) {
                            log.info("Already signed in as {}. Use 'reauth' to switch accounts.", xboxAuth.getDisplayName());
                        } else {
                            try {
                                xboxAuth.loginInteractive();
                            } catch (Exception e) {
                                log.error("Xbox Live sign-in failed: {}", e.getMessage());
                            }
                        }
                    }
                    case "reauth" -> {
                        xboxAuth.logout();
                        try {
                            xboxAuth.loginInteractive();
                        } catch (Exception e) {
                            log.error("Xbox Live sign-in failed: {}", e.getMessage());
                        }
                    }
                    case "target" -> {
                        if (parts.length < 2) {
                            log.info("Usage: target <host> [port]");
                            break;
                        }
                        String host = parts[1];
                        int port = 19132;
                        if (parts.length >= 3) {
                            try {
                                port = Integer.parseInt(parts[2]);
                            } catch (NumberFormatException e) {
                                log.warn("Invalid port: {}", parts[2]);
                                break;
                            }
                        }
                        config.updateUpstreamTarget(host, port);
                        log.info("Updated upstream target to {}:{} (applies to next join)", host, port);
                    }
                    case "stop", "exit", "quit" -> {
                        return;
                    }
                    default -> log.info("Unknown command '{}'. Type 'help' for a list of commands.", cmd);
                }
            }
        } catch (Exception e) {
            log.debug("Console loop ended: {}", e.getMessage());
        }
    }
}
