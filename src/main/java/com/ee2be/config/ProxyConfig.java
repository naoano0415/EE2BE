package com.ee2be.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Legacy YAML configuration for EE2BE CLI (config.yml).
 */
public final class ProxyConfig {
    private static final Logger log = LoggerFactory.getLogger(ProxyConfig.class);

    public static final String DEFAULT_CONFIG = """
            # ============================================================
            # EE2BE CLI - Minecraft: Education Edition -> Bedrock Proxy
            # ============================================================

            upstream:
              # Target Bedrock Edition server address and port
              host: "geo.hivebedrock.network"
              port: 19132
              # true  = authenticate with Xbox Live / Microsoft account
              # false = offline / self-signed mode (for offline BDS servers)
              online-mode: true
              # Path to cached Xbox Live credentials
              xbox-auth-file: "data/xbox-auth.json"
              # Fallback username when online-mode is false (blank = Education username)
              offline-username: ""
              # Target protocol version (0 = auto-detect via server ping)
              # Supported overrides: 1001 (26.30), 2168 (26.40), 2225 (26.63)
              protocol-version: 0

            nethernet:
              # Bind address for WebRTC ICE UDP socket (must not be 127.0.0.1)
              bind-address: "0.0.0.0"
              ice-port: 19133
              # Persistent NetherNet identity and Connection ID storage
              identity-file: "data/nethernet/identity.pem"
              connection-id-file: "data/nethernet/connection-id.yml"
              # Native libwebrtc log level: VERBOSE, INFO, WARNING, ERROR, NONE
              native-log-level: "WARNING"
              # Optional public IP:port list to advertise in WebRTC ICE candidates
              advertised-addresses: []
              # Optional STUN servers (used if advertised-addresses is empty)
              stun-servers: []
              # Optional local HTTP signaling endpoint
              http-signaling:
                enabled: false
                port: 19134

            proxy:
              max-players: 10
              validate-edu-token: true
              forward-skin: true
              log-packets: false
            """;

    public record HttpSignalingConfig(boolean enabled, int port) {}

    public record NetherNetConfig(
            String bindAddress,
            int icePort,
            Path identityFile,
            Path connectionIdFile,
            String nativeLogLevel,
            List<String> advertisedAddresses,
            List<String> stunServers,
            HttpSignalingConfig httpSignaling
    ) {}

    public record UpstreamConfig(
            String host,
            int port,
            boolean onlineMode,
            Path xboxAuthFile,
            String offlineUsername,
            int protocolVersion
    ) {}

    public record GeneralConfig(
            int maxPlayers,
            boolean validateEduToken,
            boolean forwardSkin,
            boolean logPackets
    ) {}

    private volatile UpstreamConfig upstream;
    private final NetherNetConfig nethernet;
    private final GeneralConfig proxy;

    public ProxyConfig(UpstreamConfig upstream, NetherNetConfig nethernet, GeneralConfig proxy) {
        this.upstream = upstream;
        this.nethernet = nethernet;
        this.proxy = proxy;
    }

    public UpstreamConfig upstream() {
        return upstream;
    }

    public void updateUpstreamTarget(String host, int port) {
        UpstreamConfig cur = this.upstream;
        this.upstream = new UpstreamConfig(
                host, port, cur.onlineMode(), cur.xboxAuthFile(), cur.offlineUsername(), cur.protocolVersion()
        );
    }

    public NetherNetConfig nethernet() {
        return nethernet;
    }

    public GeneralConfig proxy() {
        return proxy;
    }

    @SuppressWarnings("unchecked")
    public static ProxyConfig loadOrCreate(Path path) throws IOException {
        if (!Files.exists(path)) {
            Path parent = path.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(path, DEFAULT_CONFIG, StandardCharsets.UTF_8);
            log.info("Created default configuration file at {}", path.toAbsolutePath());
        }

        Map<String, Object> root;
        try (InputStream in = Files.newInputStream(path)) {
            Object loaded = new Yaml().load(in);
            root = (loaded instanceof Map<?, ?> m) ? (Map<String, Object>) m : Map.of();
        }

        Map<String, Object> up = section(root, "upstream");
        UpstreamConfig upstreamCfg = new UpstreamConfig(
                str(up, "host", "geo.hivebedrock.network"),
                num(up, "port", 19132),
                bool(up, "online-mode", true),
                Path.of(str(up, "xbox-auth-file", "data/xbox-auth.json")),
                str(up, "offline-username", ""),
                num(up, "protocol-version", 0)
        );

        Map<String, Object> nn = section(root, "nethernet");
        Map<String, Object> http = section(nn, "http-signaling");
        NetherNetConfig netherNetCfg = new NetherNetConfig(
                str(nn, "bind-address", "0.0.0.0"),
                num(nn, "ice-port", 19133),
                Path.of(str(nn, "identity-file", "data/nethernet/identity.pem")),
                Path.of(str(nn, "connection-id-file", "data/nethernet/connection-id.yml")),
                str(nn, "native-log-level", "WARNING"),
                strList(nn, "advertised-addresses"),
                strList(nn, "stun-servers"),
                new HttpSignalingConfig(
                        bool(http, "enabled", false),
                        num(http, "port", 19134)
                )
        );

        Map<String, Object> pr = section(root, "proxy");
        GeneralConfig generalCfg = new GeneralConfig(
                num(pr, "max-players", 10),
                bool(pr, "validate-edu-token", true),
                bool(pr, "forward-skin", true),
                bool(pr, "log-packets", false)
        );

        return new ProxyConfig(upstreamCfg, netherNetCfg, generalCfg);
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> section(Map<String, Object> map, String key) {
        Object val = map.get(key);
        return (val instanceof Map<?, ?> m) ? (Map<String, Object>) m : Map.of();
    }

    private static String str(Map<String, Object> map, String key, String def) {
        Object val = map.get(key);
        return val != null ? String.valueOf(val).trim() : def;
    }

    private static int num(Map<String, Object> map, String key, int def) {
        Object val = map.get(key);
        if (val instanceof Number n) return n.intValue();
        if (val != null) {
            try {
                return Integer.parseInt(String.valueOf(val).trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return def;
    }

    private static boolean bool(Map<String, Object> map, String key, boolean def) {
        Object val = map.get(key);
        if (val instanceof Boolean b) return b;
        if (val != null) return Boolean.parseBoolean(String.valueOf(val).trim());
        return def;
    }

    private static List<String> strList(Map<String, Object> map, String key) {
        Object val = map.get(key);
        List<String> result = new ArrayList<>();
        if (val instanceof Iterable<?> it) {
            for (Object item : it) {
                if (item != null) {
                    String s = String.valueOf(item).trim();
                    if (!s.isEmpty()) result.add(s);
                }
            }
        }
        return result;
    }
}
