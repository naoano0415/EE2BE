package com.ee2be.proxy;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Temporary per-player server transfer redirect cache, modeled after ViaProxy's
 * {@code TransferDataHolder}.
 *
 * <p>When an upstream Bedrock server sends a {@code TransferPacket} mid-game
 * (after {@code StartGamePacket} has already been sent to the Education Edition
 * client), Bedrock clients cannot accept a second {@code ResourcePacksInfoPacket}
 * or {@code StartGamePacket} on the same connection. Storing the redirect target
 * here and having the client reconnect lets the Education Edition client join the
 * transferred server directly with a clean handshake, full resource packs, custom
 * blocks, and inventory.
 */
public final class TransferRedirectCache {

    private static final long TTL_MILLIS = Duration.ofSeconds(90).toMillis();

    private record Entry(InetSocketAddress target, long expiresAtMillis) {}

    private final Map<UUID, Entry> redirects = new ConcurrentHashMap<>();

    public void put(UUID playerUuid, InetSocketAddress target) {
        if (playerUuid == null || target == null) {
            return;
        }
        redirects.put(playerUuid, new Entry(target, System.currentTimeMillis() + TTL_MILLIS));
    }

    public InetSocketAddress consume(UUID playerUuid) {
        if (playerUuid == null) {
            return null;
        }
        Entry entry = redirects.remove(playerUuid);
        if (entry == null) {
            return null;
        }
        if (System.currentTimeMillis() > entry.expiresAtMillis()) {
            return null;
        }
        return entry.target();
    }
}
