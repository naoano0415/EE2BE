package com.ee2be.protocol;

import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodecHelper;
import org.cloudburstmc.protocol.bedrock.data.EncodingSettings;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.ItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleNamedDefinition;
import org.cloudburstmc.protocol.common.DefinitionRegistry;
import org.cloudburstmc.protocol.common.NamedDefinition;

import java.util.Collection;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Passthrough {@link DefinitionRegistry} implementations for proxying Bedrock packets
 * without failing on unknown/custom server item, block, or camera preset runtime IDs.
 */
public final class ProxyDefinitionRegistries {

    private final PassthroughItemRegistry items = new PassthroughItemRegistry();
    private final PassthroughBlockRegistry blocks = new PassthroughBlockRegistry();
    private final PassthroughNamedRegistry cameraPresets = new PassthroughNamedRegistry();

    public void applyTo(BedrockCodecHelper helper) {
        if (helper == null) {
            return;
        }
        helper.setEncodingSettings(EncodingSettings.UNLIMITED);
        helper.setItemDefinitions(items);
        helper.setBlockDefinitions(blocks);
        helper.setCameraPresetDefinitions(cameraPresets);
    }

    public void registerItems(Collection<? extends ItemDefinition> definitions) {
        if (definitions == null || definitions.isEmpty()) {
            return;
        }
        for (ItemDefinition def : definitions) {
            if (def != null) {
                items.put(def);
            }
        }
    }

    private static final class PassthroughItemRegistry implements DefinitionRegistry<ItemDefinition> {
        private final Map<Integer, ItemDefinition> byId = new ConcurrentHashMap<>();

        void put(ItemDefinition def) {
            byId.put(def.getRuntimeId(), def);
        }

        @Override
        public ItemDefinition getDefinition(int runtimeId) {
            return byId.computeIfAbsent(runtimeId,
                    id -> new SimpleItemDefinition("minecraft:unknown_" + id, id, false));
        }

        @Override
        public boolean isRegistered(ItemDefinition definition) {
            return definition != null;
        }
    }

    private static final class PassthroughBlockRegistry implements DefinitionRegistry<BlockDefinition> {
        private final Map<Integer, BlockDefinition> byId = new ConcurrentHashMap<>();

        @Override
        public BlockDefinition getDefinition(int runtimeId) {
            return byId.computeIfAbsent(runtimeId,
                    id -> new SimpleBlockDefinition("minecraft:unknown_" + id, id, NbtMap.EMPTY));
        }

        @Override
        public boolean isRegistered(BlockDefinition definition) {
            return definition != null;
        }
    }

    private static final class PassthroughNamedRegistry implements DefinitionRegistry<NamedDefinition> {
        private final Map<Integer, NamedDefinition> byId = new ConcurrentHashMap<>();

        @Override
        public NamedDefinition getDefinition(int runtimeId) {
            return byId.computeIfAbsent(runtimeId,
                    id -> new SimpleNamedDefinition("minecraft:unknown_" + id, id));
        }

        @Override
        public boolean isRegistered(NamedDefinition definition) {
            return definition != null;
        }
    }
}
