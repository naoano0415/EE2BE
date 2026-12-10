package com.ee2be.protocol;

import org.cloudburstmc.protocol.bedrock.codec.BedrockCodec;
import org.cloudburstmc.protocol.bedrock.data.GameRuleData;
import org.cloudburstmc.protocol.bedrock.data.ParticleType;
import org.cloudburstmc.protocol.bedrock.data.SoundEvent;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityDataMap;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityDataType;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityDataTypes;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityFlag;
import org.cloudburstmc.protocol.bedrock.packet.*;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.EnumMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * Translates and sanitizes Bedrock packets between a Minecraft: Education Edition
 * downstream session and a standard Bedrock Edition upstream server.
 *
 * <p>Because both sides share Cloudburst's {@link BedrockPacket} object model while
 * encoding/decoding through their own {@link BedrockCodec} (e.g. {@code Bedrock_v1002.EDUCATION_CODEC}
 * vs {@code Bedrock_v1001.CODEC} or {@code Bedrock_v2225.CODEC}), most packets translate
 * automatically on re-encoding. This class handles the remaining semantic and version
 * compatibility edge cases:
 * <ul>
 *   <li>Dropping packets unsupported by the target codec (e.g. Education-only packets going
 *       upstream, or newer retail-only packets going downstream).</li>
 *   <li>Populating Education Edition {@link StartGamePacket} metadata fields so the
 *       Education serializer never writes nulls.</li>
 *   <li>Rewriting the local player's UUID in {@link PlayerListPacket} when the proxy
 *       authenticates upstream with a different Xbox Live identity than the Education
 *       client's {@code SelfSignedId}.</li>
 *   <li>Sanitizing {@link EntityDataMap} / {@link EntityFlag} entries on entity sync
 *       packets so newer flags/types never crash encoding to an older codec.</li>
 *   <li>Ensuring {@link TextPacket} (chat) and inventory/block packets remain well-formed.</li>
 * </ul>
 */
public final class PacketTranslator {
    private static final Logger log = LoggerFactory.getLogger(PacketTranslator.class);

    /** Education-only packets that should never be forwarded to a retail Bedrock server. */
    private static final Set<Class<? extends BedrockPacket>> EDUCATION_ONLY_PACKETS = Set.of(
            EducationSettingsPacket.class,
            EduUriResourcePacket.class,
            CodeBuilderPacket.class,
            CodeBuilderSourcePacket.class,
            AgentAnimationPacket.class,
            CreatePhotoPacket.class,
            PhotoTransferPacket.class,
            PhotoInfoRequestPacket.class,
            LabTablePacket.class,
            LessonProgressPacket.class,
            NpcDialoguePacket.class
    );

    /** v2168+ ParticleTypes that do not exist in v1001/v1002 (26.30). */
    private static final Set<ParticleType> V2168_ONLY_PARTICLES = Set.of(
            ParticleType.ORANGE_POPLAR_LEAVES,
            ParticleType.RED_POPLAR_LEAVES,
            ParticleType.YELLOW_POPLAR_LEAVES
    );

    /** v2168+ SoundEvents that do not exist in v1001/v1002 (26.30). */
    private static final Set<SoundEvent> V2168_ONLY_SOUNDS = Set.of(
            SoundEvent.MOUNT,
            SoundEvent.DISMOUNT,
            SoundEvent.STRAW_BED_BREAK_LEAVE
    );

    private final boolean logPackets;
    private volatile UUID downstreamUuid;
    private volatile UUID upstreamUuid;
    private volatile long downstreamRuntimeEntityId = -1L;
    private volatile long downstreamUniqueEntityId = -1L;
    private volatile long upstreamRuntimeEntityId = -1L;
    private volatile long upstreamUniqueEntityId = -1L;

    public PacketTranslator(boolean logPackets) {
        this.logPackets = logPackets;
    }

    public void setPlayerUuids(UUID downstreamUuid, UUID upstreamUuid) {
        this.downstreamUuid = downstreamUuid;
        this.upstreamUuid = upstreamUuid;
    }

    public void setInitialEntityIds(long runtimeId, long uniqueId) {
        this.downstreamRuntimeEntityId = runtimeId;
        this.downstreamUniqueEntityId = uniqueId;
        this.upstreamRuntimeEntityId = runtimeId;
        this.upstreamUniqueEntityId = uniqueId;
    }

    public void setUpstreamEntityIds(long runtimeId, long uniqueId) {
        this.upstreamRuntimeEntityId = runtimeId;
        this.upstreamUniqueEntityId = uniqueId;
    }

    public long getDownstreamRuntimeEntityId() {
        return downstreamRuntimeEntityId;
    }

    /**
     * Translates a packet sent by the Education Edition client before forwarding to the
     * upstream Bedrock Edition server.
     *
     * @return the packet to forward, or {@code null} to drop it
     */
    public BedrockPacket translateClientToServer(BedrockPacket packet, BedrockCodec upstreamCodec) {
        if (logPackets) {
            log.debug("[C->S] {}", packet.getClass().getSimpleName());
        }

        // Drop Education-only packets that retail BDS does not expect
        if (EDUCATION_ONLY_PACKETS.contains(packet.getClass())) {
            log.debug("[C->S] Dropping Education-only packet {}", packet.getClass().getSimpleName());
            return null;
        }

        // Ensure target codec supports this packet
        if (upstreamCodec.getPacketDefinition(packet.getClass()) == null) {
            log.debug("[C->S] Dropping packet {} unsupported by upstream protocol {}",
                    packet.getClass().getSimpleName(), upstreamCodec.getProtocolVersion());
            return null;
        }

        // Normalize chat / TextPacket fields
        if (packet instanceof TextPacket text) {
            if (text.getXuid() == null) {
                text.setXuid("");
            }
            if (text.getPlatformChatId() == null) {
                text.setPlatformChatId("");
            }
            if (text.getFilteredMessage() == null) {
                text.setFilteredMessage("");
            }
        }

        remapEntityIdsClientToServer(packet);
        return packet;
    }

    /**
     * Translates a packet sent by the upstream Bedrock Edition server before forwarding
     * to the Education Edition client.
     *
     * @return the packet to forward, or {@code null} to drop it
     */
    public BedrockPacket translateServerToClient(BedrockPacket packet, BedrockCodec downstreamCodec) {
        if (logPackets) {
            log.debug("[S->C] {}", packet.getClass().getSimpleName());
        }

        // Drop packets that don't exist in the Education Edition client's codec
        if (downstreamCodec.getPacketDefinition(packet.getClass()) == null) {
            log.debug("[S->C] Dropping packet {} unsupported by downstream protocol {}",
                    packet.getClass().getSimpleName(), downstreamCodec.getProtocolVersion());
            return null;
        }

        boolean pre26_40Downstream = !CodecRegistry.is26_40OrHigher(downstreamCodec.getProtocolVersion());

        switch (packet) {
            case StartGamePacket startGame -> adaptStartGame(startGame);
            case PlayerListPacket playerList -> adaptPlayerList(playerList);
            case AddPlayerPacket addPlayer -> {
                adaptAddPlayer(addPlayer);
                sanitizeEntityData(addPlayer.getMetadata(), downstreamCodec);
            }
            case AddEntityPacket addEntity -> sanitizeEntityData(addEntity.getMetadata(), downstreamCodec);
            case SetEntityDataPacket setEntityData -> sanitizeEntityData(setEntityData.getMetadata(), downstreamCodec);
            case TextPacket text -> adaptServerText(text);
            case LevelEventPacket levelEvent -> {
                if (pre26_40Downstream && levelEvent.getType() instanceof ParticleType pt && V2168_ONLY_PARTICLES.contains(pt)) {
                    return null;
                }
            }
            case LevelEventGenericPacket levelEventGeneric -> {
                if (pre26_40Downstream && levelEventGeneric.getType() instanceof ParticleType pt && V2168_ONLY_PARTICLES.contains(pt)) {
                    return null;
                }
            }
            case LevelSoundEventPacket soundEvent -> {
                if (pre26_40Downstream && soundEvent.getSound() != null && V2168_ONLY_SOUNDS.contains(soundEvent.getSound())) {
                    return null;
                }
            }
            default -> {
                // Forward as-is (blocks, chunks, inventory, movement, combat, etc.)
            }
        }

        remapEntityIdsServerToClient(packet);
        return packet;
    }

    private long mapRuntimeS2C(long id) {
        return (downstreamRuntimeEntityId != -1L && id == upstreamRuntimeEntityId) ? downstreamRuntimeEntityId : id;
    }

    private long mapUniqueS2C(long id) {
        return (downstreamUniqueEntityId != -1L && id == upstreamUniqueEntityId) ? downstreamUniqueEntityId : id;
    }

    private long mapRuntimeC2S(long id) {
        return (upstreamRuntimeEntityId != -1L && id == downstreamRuntimeEntityId) ? upstreamRuntimeEntityId : id;
    }

    private void remapEntityIdsServerToClient(BedrockPacket packet) {
        if (downstreamRuntimeEntityId == upstreamRuntimeEntityId && downstreamUniqueEntityId == upstreamUniqueEntityId) {
            return;
        }
        switch (packet) {
            case MovePlayerPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case SetEntityDataPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case SetEntityMotionPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case UpdateAttributesPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case MobEquipmentPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case MobArmorEquipmentPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case MobEffectPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case AnimatePacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case EntityEventPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case RespawnPacket p -> p.setRuntimeEntityId(mapRuntimeS2C(p.getRuntimeEntityId()));
            case UpdateAbilitiesPacket p -> p.setUniqueEntityId(mapUniqueS2C(p.getUniqueEntityId()));
            case UpdateAdventureSettingsPacket ignored -> {}
            default -> {}
        }
    }

    private void remapEntityIdsClientToServer(BedrockPacket packet) {
        if (downstreamRuntimeEntityId == upstreamRuntimeEntityId) {
            return;
        }
        switch (packet) {
            case MovePlayerPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case PlayerActionPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case AnimatePacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case MobEquipmentPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case InteractPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case EntityEventPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case RespawnPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            case SetLocalPlayerAsInitializedPacket p -> p.setRuntimeEntityId(mapRuntimeC2S(p.getRuntimeEntityId()));
            default -> {}
        }
    }

    private void adaptStartGame(StartGamePacket startGame) {
        // EducationStartGameSerializer_v898 / v1002 writes these three strings directly.
        // Retail BDS leaves them null, which would NPE during Education encoding.
        startGame.setEduFeaturesEnabled(false);
        startGame.setEduEditionOffers(0);
        startGame.setEducationProductionId("");
        startGame.setEducationCreatorId("");
        startGame.setEducationCreatorWorldId("");
        startGame.setEducationReferrerId("");
        if (startGame.getServerId() == null) {
            startGame.setServerId("");
        }
        if (startGame.getWorldId() == null) {
            startGame.setWorldId("");
        }
        if (startGame.getScenarioId() == null) {
            startGame.setScenarioId("");
        }
        if (startGame.getOwnerId() == null) {
            startGame.setOwnerId("");
        }
        if (startGame.getVanillaVersion() == null || startGame.getVanillaVersion().isEmpty()) {
            startGame.setVanillaVersion("*");
        }
        // Disable Code Builder on Education clients so opening it cannot trigger an illegal packet kick
        boolean hasCodeBuilder = startGame.getGamerules().stream()
                .anyMatch(r -> "codebuilder".equalsIgnoreCase(r.getName()));
        if (!hasCodeBuilder) {
            startGame.getGamerules().add(new GameRuleData<>("codebuilder", false));
        }
    }

    private void adaptPlayerList(PlayerListPacket packet) {
        UUID dsUuid = this.downstreamUuid;
        UUID usUuid = this.upstreamUuid;
        if (dsUuid == null || usUuid == null || dsUuid.equals(usUuid)) {
            return;
        }
        // Education Edition 26.30 looks itself up in the PlayerList by its SelfSignedId;
        // receiving only the upstream Xbox UUID can crash the pause menu.
        List<PlayerListPacket.Entry> entries = packet.getEntries();
        for (int i = 0; i < entries.size(); i++) {
            PlayerListPacket.Entry entry = entries.get(i);
            if (usUuid.equals(entry.getUuid())) {
                PlayerListPacket.Entry remapped = new PlayerListPacket.Entry(dsUuid);
                remapped.setEntityId(entry.getEntityId());
                remapped.setName(entry.getName());
                remapped.setXuid(entry.getXuid());
                remapped.setPlatformChatId(entry.getPlatformChatId());
                remapped.setBuildPlatform(entry.getBuildPlatform());
                remapped.setSkin(entry.getSkin());
                remapped.setTeacher(entry.isTeacher());
                remapped.setHost(entry.isHost());
                remapped.setTrustedSkin(entry.isTrustedSkin());
                remapped.setSubClient(entry.isSubClient());
                remapped.setColor(entry.getColor());
                entries.set(i, remapped);
            }
        }
    }

    private void adaptAddPlayer(AddPlayerPacket packet) {
        UUID dsUuid = this.downstreamUuid;
        UUID usUuid = this.upstreamUuid;
        if (dsUuid != null && usUuid != null && usUuid.equals(packet.getUuid())) {
            packet.setUuid(dsUuid);
        }
    }

    private void adaptServerText(TextPacket text) {
        if (text.getSourceName() == null) {
            text.setSourceName("");
        }
        if (text.getMessage() == null) {
            text.setMessage("");
        }
        if (text.getXuid() == null) {
            text.setXuid("");
        }
        if (text.getPlatformChatId() == null) {
            text.setPlatformChatId("");
        }
        if (text.getFilteredMessage() == null) {
            text.setFilteredMessage("");
        }
    }

    /**
     * Removes any entity metadata keys or {@link EntityFlag} values that are not
     * mapped in the downstream codec's {@code TypeMap}, preventing encoding failures
     * when a newer Bedrock server sends flags unknown to an older Education client.
     */
    private void sanitizeEntityData(EntityDataMap metadata, BedrockCodec targetCodec) {
        if (metadata == null || metadata.isEmpty()) {
            return;
        }
        boolean pre26_40 = !CodecRegistry.is26_40OrHigher(targetCodec.getProtocolVersion());

        // Sanitize flags first
        EnumMap<EntityFlag, Boolean> flags = metadata.getFlags();
        if (flags != null && !flags.isEmpty()) {
            flags.entrySet().removeIf(e -> e.getKey() == null || e.getValue() == null
                    || (pre26_40 && e.getKey() == EntityFlag.NOT_PICKABLE_FROM_INSIDE));
        }
        if (pre26_40) {
            metadata.remove(EntityDataTypes.UNKNOWN_HORSE_INT_25);
            Object particle = metadata.get(EntityDataTypes.AREA_EFFECT_CLOUD_PARTICLE);
            if (particle instanceof ParticleType pt && V2168_ONLY_PARTICLES.contains(pt)) {
                metadata.remove(EntityDataTypes.AREA_EFFECT_CLOUD_PARTICLE);
            }
        }
        // Remove null values that could cause NPE during encoding
        Iterator<Map.Entry<EntityDataType<?>, Object>> it = metadata.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<EntityDataType<?>, Object> entry = it.next();
            if (entry.getKey() == null || entry.getValue() == null) {
                it.remove();
            }
        }
    }

    public long getLocalRuntimeEntityId() {
        return upstreamRuntimeEntityId;
    }
}
