package com.ee2be.nethernet;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.Map;
import java.util.UUID;

/**
 * Persists the NetherNet Connection ID number and the anonymous PlayFab identity
 * ({@code playfab-custom-id} and {@code playfab-device-id}) across restarts so that
 * the full Connection ID ({@code <connectionId><pmid>}) remains stable.
 */
public final class ConnectionIdStore {
    private static final Logger log = LoggerFactory.getLogger(ConnectionIdStore.class);
    private static final SecureRandom RANDOM = new SecureRandom();

    public record Identity(String connectionId, String playfabCustomId, String playfabDeviceId) {}

    private ConnectionIdStore() {
    }

    @SuppressWarnings("unchecked")
    public static Identity loadOrCreate(Path file) throws IOException {
        String connectionId = null;
        String customId = null;
        String deviceId = null;

        if (Files.exists(file)) {
            Yaml yaml = new Yaml();
            try (InputStream in = Files.newInputStream(file)) {
                Object loaded = yaml.load(in);
                Map<String, Object> map = (loaded instanceof Map<?, ?> m)
                        ? (Map<String, Object>) m
                        : Collections.emptyMap();
                connectionId = asNonBlank(map.get("connection-id"));
                customId = asNonBlank(map.get("playfab-custom-id"));
                deviceId = asNonBlank(map.get("playfab-device-id"));
            }
        }

        boolean changed = false;
        if (connectionId == null || !isValidConnectionId(connectionId)) {
            connectionId = generate18DigitId();
            changed = true;
        }
        if (customId == null) {
            customId = "EE2BE-" + UUID.randomUUID().toString().replace("-", "").toUpperCase();
            changed = true;
        }
        if (deviceId == null) {
            deviceId = UUID.randomUUID().toString().replace("-", "");
            changed = true;
        }

        if (changed || !Files.exists(file)) {
            Path parent = file.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String content = """
                    # Persistent NetherNet signaling identity for EE2BE.
                    # Delete this file to regenerate a brand-new Connection ID.
                    connection-id: "%s"
                    playfab-custom-id: "%s"
                    playfab-device-id: "%s"
                    """.formatted(connectionId, customId, deviceId);
            Files.writeString(file, content, StandardCharsets.UTF_8);
            log.info("[NetherNet] Saved persistent Connection ID identity to {}", file.toAbsolutePath());
        }

        return new Identity(connectionId, customId, deviceId);
    }

    private static String asNonBlank(Object value) {
        if (value == null) {
            return null;
        }
        String str = value.toString().trim();
        return str.isEmpty() ? null : str;
    }

    private static boolean isValidConnectionId(String id) {
        if (id.length() < 10 || id.length() > 18) {
            return false;
        }
        for (int i = 0; i < id.length(); i++) {
            if (!Character.isDigit(id.charAt(i))) {
                return false;
            }
        }
        return true;
    }

    private static String generate18DigitId() {
        long min = 100_000_000_000_000_000L;
        long bound = 900_000_000_000_000_000L;
        long value = min + Math.floorMod(RANDOM.nextLong(), bound);
        return Long.toString(value);
    }
}
