package com.ee2be.auth;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.lenni0451.commons.httpclient.HttpClient;
import net.lenni0451.commons.httpclient.executor.ExecutorType;
import net.lenni0451.commons.httpclient.proxy.ProxyHandler;
import net.raphimc.minecraftauth.MinecraftAuth;
import net.raphimc.minecraftauth.bedrock.BedrockAuthManager;
import net.raphimc.minecraftauth.bedrock.model.MinecraftCertificateChain;
import net.raphimc.minecraftauth.bedrock.model.MinecraftMultiplayerToken;
import net.raphimc.minecraftauth.msa.model.MsaDeviceCode;
import net.raphimc.minecraftauth.msa.service.impl.DeviceCodeMsaAuthService;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthPayload;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload;
import org.cloudburstmc.protocol.bedrock.data.auth.TokenPayload;
import org.cloudburstmc.protocol.bedrock.util.EncryptionUtils;
import org.jose4j.jws.JsonWebSignature;
import org.jose4j.jwt.JwtClaims;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Manages Microsoft / Xbox Live authentication for connecting to online-mode
 * Minecraft: Bedrock Edition servers using {@code net.raphimc:MinecraftAuth}.
 */
public final class XboxAuthManager {
    private static final Logger log = LoggerFactory.getLogger(XboxAuthManager.class);
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final String DEFAULT_GAME_VERSION = "1.21.130";

    private final Path cacheFile;
    private final HttpClient httpClient;

    private volatile BedrockAuthManager authManager;
    private volatile String cachedDisplayName;
    private volatile UUID cachedUuid;
    private volatile String cachedXuid;

    public record UpstreamCredentials(
            AuthPayload authPayload,
            KeyPair sessionKeyPair,
            String displayName,
            UUID uuid,
            String xuid
    ) {}

    public XboxAuthManager(Path cacheFile) {
        this.cacheFile = cacheFile;
        this.httpClient = MinecraftAuth.createHttpClient("EE2BE-CLI/1.0")
                .setExecutor(ExecutorType.URL_CONNECTION::makeExecutor);
    }

    public void setProxyHandler(ProxyHandler proxyHandler) {
        this.httpClient.setProxyHandler(proxyHandler != null ? proxyHandler : new ProxyHandler());
    }

    public synchronized boolean loadCached() {
        if (!Files.exists(cacheFile)) {
            return false;
        }
        try {
            String raw = Files.readString(cacheFile, StandardCharsets.UTF_8);
            JsonObject json = JsonParser.parseString(raw).getAsJsonObject();
            BedrockAuthManager loaded = BedrockAuthManager.fromJson(httpClient, DEFAULT_GAME_VERSION, json);
            loaded.getChangeListeners().add(() -> saveCache(loaded));

            MinecraftMultiplayerToken mp = loaded.getMinecraftMultiplayerToken().getUpToDate();
            this.authManager = loaded;
            this.cachedDisplayName = mp.getDisplayName();
            this.cachedUuid = mp.getUuid();
            this.cachedXuid = mp.getXuid();
            saveCache(loaded);

            log.info("[XboxAuth] Loaded cached Xbox Live account: {} (XUID: {})", cachedDisplayName, cachedXuid);
            return true;
        } catch (Exception e) {
            log.warn("[XboxAuth] Failed to load cached Xbox Live session from {}: {}",
                    cacheFile.toAbsolutePath(), e.getMessage());
            return false;
        }
    }

    public synchronized void loginInteractive() throws Exception {
        loginInteractive(this::printDeviceCodePrompt);
    }

    public synchronized void loginInteractive(Consumer<MsaDeviceCode> deviceCodeConsumer) throws Exception {
        BedrockAuthManager manager = BedrockAuthManager.create(httpClient, DEFAULT_GAME_VERSION)
                .login(DeviceCodeMsaAuthService::new, deviceCodeConsumer);
        manager.getChangeListeners().add(() -> saveCache(manager));

        MinecraftMultiplayerToken mp = manager.getMinecraftMultiplayerToken().getUpToDate();
        this.authManager = manager;
        this.cachedDisplayName = mp.getDisplayName();
        this.cachedUuid = mp.getUuid();
        this.cachedXuid = mp.getXuid();
        saveCache(manager);

        log.info("[XboxAuth] Signed in as {} (XUID: {})", cachedDisplayName, cachedXuid);
    }

    public synchronized void logout() {
        this.authManager = null;
        this.cachedDisplayName = null;
        this.cachedUuid = null;
        this.cachedXuid = null;
        try {
            Files.deleteIfExists(cacheFile);
        } catch (IOException e) {
            log.warn("[XboxAuth] Failed to delete cache file {}: {}", cacheFile, e.getMessage());
        }
    }

    private void printDeviceCodePrompt(MsaDeviceCode deviceCode) {
        log.info("=================================================================");
        log.info("[XboxAuth] Microsoft / Xbox Live Sign-In Required");
        log.info("  1. Open URL : {}", deviceCode.getVerificationUri());
        log.info("  2. Enter Code: {}", deviceCode.getUserCode());
        log.info("  (Direct URL : {})", deviceCode.getDirectVerificationUri());
        log.info("  Waiting for sign-in to complete...");
        log.info("=================================================================");
    }

    private void saveCache(BedrockAuthManager manager) {
        try {
            Path parent = cacheFile.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            JsonObject json = BedrockAuthManager.toJson(manager);
            Files.writeString(cacheFile, GSON.toJson(json), StandardCharsets.UTF_8);
        } catch (Exception e) {
            log.warn("[XboxAuth] Failed to save Xbox auth cache to {}: {}", cacheFile, e.getMessage());
        }
    }

    public boolean isAuthenticated() {
        return authManager != null;
    }

    public String getDisplayName() {
        return cachedDisplayName;
    }

    public String getXuid() {
        return cachedXuid;
    }

    public UpstreamCredentials buildOnlineCredentials(int upstreamProtocolVersion) throws Exception {
        BedrockAuthManager manager = this.authManager;
        if (manager == null) {
            throw new IllegalStateException("Xbox Live account is not authenticated. Run 'auth' in console first.");
        }

        KeyPair keyPair = manager.getSessionKeyPair();
        if (upstreamProtocolVersion >= 818) {
            MinecraftMultiplayerToken mp = manager.getMinecraftMultiplayerToken().getUpToDate();
            this.cachedDisplayName = mp.getDisplayName();
            this.cachedUuid = mp.getUuid();
            this.cachedXuid = mp.getXuid();
            AuthPayload payload = new TokenPayload(mp.getToken(), AuthType.FULL);
            return new UpstreamCredentials(payload, keyPair, mp.getDisplayName(), mp.getUuid(), mp.getXuid());
        } else {
            MinecraftCertificateChain chain = manager.getMinecraftCertificateChain().getUpToDate();
            String selfSignedJwt = createSelfSignedChainJwt(keyPair, chain.getMojangJwt());
            AuthPayload payload = new CertificateChainPayload(
                    List.of(selfSignedJwt, chain.getMojangJwt(), chain.getIdentityJwt()),
                    AuthType.FULL
            );
            return new UpstreamCredentials(
                    payload,
                    keyPair,
                    chain.getIdentityDisplayName(),
                    chain.getIdentityUuid(),
                    chain.getIdentityXuid()
            );
        }
    }

    public UpstreamCredentials buildOfflineCredentials(String username, UUID uuid) throws Exception {
        KeyPair keyPair = EncryptionUtils.createKeyPair();
        String pubKeyBase64 = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());

        JwtClaims claims = new JwtClaims();
        long now = Instant.now().getEpochSecond();
        claims.setClaim("nbf", now - 60);
        claims.setClaim("exp", now + 86400);
        claims.setClaim("iat", now);
        claims.setClaim("iss", "Mojang");
        claims.setClaim("certificateAuthority", true);
        claims.setClaim("identityPublicKey", pubKeyBase64);
        claims.setClaim("extraData", Map.of(
                "displayName", username,
                "identity", uuid.toString(),
                "XUID", ""
        ));

        JsonWebSignature jws = new JsonWebSignature();
        jws.setPayload(claims.toJson());
        jws.setKey(keyPair.getPrivate());
        jws.setAlgorithmHeaderValue(EncryptionUtils.ALGORITHM_TYPE);
        jws.setHeader("x5u", pubKeyBase64);

        AuthPayload payload = new CertificateChainPayload(List.of(jws.getCompactSerialization()), AuthType.SELF_SIGNED);
        return new UpstreamCredentials(payload, keyPair, username, uuid, "");
    }

    public static String buildSignedClientDataJwt(
            JsonObject downstreamClientData,
            KeyPair sessionKeyPair,
            String serverAddress,
            String gameVersion,
            String displayName,
            UUID uuid,
            boolean forwardSkin
    ) throws Exception {
        JsonObject clientData = (downstreamClientData != null)
                ? downstreamClientData.deepCopy()
                : new JsonObject();

        clientData.remove("EduTokenChain");
        clientData.remove("IsEditorMode");

        clientData.addProperty("ClientRandomId", ThreadLocalRandom.current().nextLong());
        clientData.addProperty("CurrentInputMode", getOrDefaultInt(clientData, "CurrentInputMode", 1));
        clientData.addProperty("DefaultInputMode", getOrDefaultInt(clientData, "DefaultInputMode", 1));
        clientData.addProperty("DeviceId", getOrDefaultString(clientData, "DeviceId", UUID.randomUUID().toString()));
        clientData.addProperty("DeviceModel", getOrDefaultString(clientData, "DeviceModel", "EE2BE CLI"));
        clientData.addProperty("DeviceOS", getOrDefaultInt(clientData, "DeviceOS", 7));
        clientData.addProperty("GameVersion", gameVersion);
        clientData.addProperty("GuiScale", getOrDefaultInt(clientData, "GuiScale", 0));
        clientData.addProperty("LanguageCode", getOrDefaultString(clientData, "LanguageCode", "en_US"));
        clientData.addProperty("MaxViewDistance", getOrDefaultInt(clientData, "MaxViewDistance", 16));
        clientData.addProperty("MemoryTier", getOrDefaultInt(clientData, "MemoryTier", 4));
        clientData.addProperty("PlatformOfflineId", "");
        clientData.addProperty("PlatformOnlineId", "");
        clientData.addProperty("PlatformType", getOrDefaultInt(clientData, "PlatformType", 0));
        clientData.addProperty("SelfSignedId", uuid.toString());
        clientData.addProperty("ServerAddress", serverAddress);
        clientData.addProperty("ThirdPartyName", displayName);
        clientData.addProperty("ThirdPartyNameOnly", false);
        clientData.addProperty("UIProfile", getOrDefaultInt(clientData, "UIProfile", 0));

        if (!forwardSkin) {
            clientData.addProperty("SkinData", Base64.getEncoder().encodeToString(new byte[64 * 64 * 4]));
            clientData.addProperty("SkinImageHeight", 64);
            clientData.addProperty("SkinImageWidth", 64);
            clientData.addProperty("SkinId", "Custom_" + uuid);
        }

        String pubKeyBase64 = Base64.getEncoder().encodeToString(sessionKeyPair.getPublic().getEncoded());
        JsonWebSignature jws = new JsonWebSignature();
        jws.setPayload(clientData.toString());
        jws.setKey(sessionKeyPair.getPrivate());
        jws.setAlgorithmHeaderValue(EncryptionUtils.ALGORITHM_TYPE);
        jws.setHeader("x5u", pubKeyBase64);
        return jws.getCompactSerialization();
    }

    private static String createSelfSignedChainJwt(KeyPair keyPair, String mojangJwt) throws Exception {
        String[] parts = mojangJwt.split("\\.");
        String headerJson = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        JsonObject header = JsonParser.parseString(headerJson).getAsJsonObject();
        String x5u = header.get("x5u").getAsString();

        String pubKeyBase64 = Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
        JwtClaims claims = new JwtClaims();
        long now = Instant.now().getEpochSecond();
        claims.setClaim("nbf", now - 60);
        claims.setClaim("exp", now + 3600);
        claims.setClaim("iat", now);
        claims.setClaim("identityPublicKey", x5u);

        JsonWebSignature jws = new JsonWebSignature();
        jws.setPayload(claims.toJson());
        jws.setKey(keyPair.getPrivate());
        jws.setAlgorithmHeaderValue(EncryptionUtils.ALGORITHM_TYPE);
        jws.setHeader("x5u", pubKeyBase64);
        return jws.getCompactSerialization();
    }

    private static int getOrDefaultInt(JsonObject obj, String key, int def) {
        return (obj.has(key) && obj.get(key).isJsonPrimitive()) ? obj.get(key).getAsInt() : def;
    }

    private static String getOrDefaultString(JsonObject obj, String key, String def) {
        return (obj.has(key) && obj.get(key).isJsonPrimitive()) ? obj.get(key).getAsString() : def;
    }
}
