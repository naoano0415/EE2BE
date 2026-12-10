package com.ee2be.protocol;

import org.cloudburstmc.protocol.bedrock.codec.BedrockCodec;
import org.cloudburstmc.protocol.bedrock.codec.v1001.Bedrock_v1001;
import org.cloudburstmc.protocol.bedrock.codec.v1002.Bedrock_v1002;
import org.cloudburstmc.protocol.bedrock.codec.v2168.Bedrock_v2168;
import org.cloudburstmc.protocol.bedrock.codec.v2168.Bedrock_v2168_hotfix4;
import org.cloudburstmc.protocol.bedrock.codec.v2169.Bedrock_v2169;
import org.cloudburstmc.protocol.bedrock.codec.v2193.Bedrock_v2193;
import org.cloudburstmc.protocol.bedrock.codec.v2225.Bedrock_v2225;
import org.cloudburstmc.protocol.bedrock.codec.v800.Bedrock_v800;
import org.cloudburstmc.protocol.bedrock.codec.v818.Bedrock_v818;
import org.cloudburstmc.protocol.bedrock.codec.v819.Bedrock_v819;
import org.cloudburstmc.protocol.bedrock.codec.v827.Bedrock_v827;
import org.cloudburstmc.protocol.bedrock.codec.v844.Bedrock_v844;
import org.cloudburstmc.protocol.bedrock.codec.v859.Bedrock_v859;
import org.cloudburstmc.protocol.bedrock.codec.v860.Bedrock_v860;
import org.cloudburstmc.protocol.bedrock.codec.v898.Bedrock_v898;
import org.cloudburstmc.protocol.bedrock.codec.v924.Bedrock_v924;
import org.cloudburstmc.protocol.bedrock.codec.v944.Bedrock_v944;
import org.cloudburstmc.protocol.bedrock.codec.v975.Bedrock_v975;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Registry of Bedrock Edition and Minecraft: Education Edition protocol codecs
 * provided by {@code EduGeyser/education-edition-support}.
 */
public final class CodecRegistry {

    private static final Map<Integer, BedrockCodec> BEDROCK_CODECS = new LinkedHashMap<>();
    private static final Map<Integer, BedrockCodec> EDUCATION_CODECS = new LinkedHashMap<>();

    static {
        // Retail Bedrock Edition codecs (1.21.80 -> 26.63)
        registerBedrock(Bedrock_v800.CODEC);
        registerBedrock(Bedrock_v818.CODEC);
        registerBedrock(Bedrock_v819.CODEC);
        registerBedrock(Bedrock_v827.CODEC);
        registerBedrock(Bedrock_v844.CODEC);
        registerBedrock(Bedrock_v859.CODEC);
        registerBedrock(Bedrock_v860.CODEC);
        registerBedrock(Bedrock_v898.CODEC);
        registerBedrock(Bedrock_v924.CODEC);
        registerBedrock(Bedrock_v944.CODEC);
        registerBedrock(Bedrock_v975.CODEC);
        registerBedrock(Bedrock_v1001.CODEC);
        registerBedrock(Bedrock_v2168_hotfix4.CODEC);
        registerBedrock(Bedrock_v2169.CODEC);
        registerBedrock(Bedrock_v2193.CODEC);
        registerBedrock(Bedrock_v2225.CODEC);

        // Minecraft: Education Edition codecs
        registerEducation(Bedrock_v898.EDUCATION_CODEC);  // Education 1.21.132
        registerEducation(Bedrock_v1002.EDUCATION_CODEC); // Education 26.30 - 26.33
    }

    private CodecRegistry() {
    }

    private static void registerBedrock(BedrockCodec codec) {
        BEDROCK_CODECS.put(codec.getProtocolVersion(), codec);
    }

    private static void registerEducation(BedrockCodec codec) {
        EDUCATION_CODECS.put(codec.getProtocolVersion(), codec);
    }

    public static BedrockCodec getBedrockCodec(int protocolVersion) {
        return BEDROCK_CODECS.get(protocolVersion);
    }

    public static BedrockCodec getEducationCodec(int protocolVersion) {
        return EDUCATION_CODECS.get(protocolVersion);
    }

    /**
     * Resolves the initial downstream codec for a client's requested protocol version.
     * Education-only protocol numbers (like 1002) resolve directly to their Education codec.
     */
    public static BedrockCodec resolveDownstreamCodec(int protocolVersion) {
        BedrockCodec codec = BEDROCK_CODECS.get(protocolVersion);
        if (codec != null) {
            return codec;
        }
        return EDUCATION_CODECS.get(protocolVersion);
    }

    /**
     * Maps an Education Edition protocol version to the closest standard Bedrock Edition
     * protocol version when no explicit upstream protocol version is configured or detected.
     */
    public static BedrockCodec defaultUpstreamForDownstream(int downstreamProtocol) {
        if (downstreamProtocol == Bedrock_v1002.EDUCATION_CODEC.getProtocolVersion()) {
            return Bedrock_v1001.CODEC;
        }
        BedrockCodec exact = BEDROCK_CODECS.get(downstreamProtocol);
        if (exact != null) {
            return exact;
        }
        return Bedrock_v2225.CODEC;
    }

    /**
     * Resolves the best upstream Bedrock codec for a session.
     * <ul>
     *   <li>If {@code forcedProtocol > 0} is registered, it is used directly.</li>
     *   <li>If {@code detectedProtocol} is an exact match, it is used.</li>
     *   <li>If {@code detectedProtocol >= 2168} (26.40+, e.g. GeyserMC reporting 26.70),
     *       falls back to {@code Bedrock_v2168_hotfix4} (26.40) — accepted by 26.40–26.70 servers
     *       while staying as close as possible to Education Edition 26.30.</li>
     *   <li>Otherwise falls back to {@link #defaultUpstreamForDownstream(int)}.</li>
     * </ul>
     */
    public static BedrockCodec resolveUpstreamCodec(int detectedProtocol, int downstreamProtocol, int forcedProtocol) {
        if (forcedProtocol > 0) {
            BedrockCodec forced = BEDROCK_CODECS.get(forcedProtocol);
            if (forced != null) {
                return forced;
            }
        }
        if (detectedProtocol > 0) {
            BedrockCodec exact = BEDROCK_CODECS.get(detectedProtocol);
            if (exact != null) {
                return exact;
            }
            if (detectedProtocol >= Bedrock_v2168.CODEC.getProtocolVersion()) {
                return Bedrock_v2168_hotfix4.CODEC;
            }
        }
        return defaultUpstreamForDownstream(downstreamProtocol);
    }

    public static BedrockCodec latestBedrock() {
        return Bedrock_v2225.CODEC;
    }

    public static Map<Integer, BedrockCodec> allBedrockCodecs() {
        return Collections.unmodifiableMap(BEDROCK_CODECS);
    }

    public static Map<Integer, BedrockCodec> allEducationCodecs() {
        return Collections.unmodifiableMap(EDUCATION_CODECS);
    }

    public static boolean is26_40OrHigher(int protocolVersion) {
        return protocolVersion >= Bedrock_v2168.CODEC.getProtocolVersion();
    }
}
