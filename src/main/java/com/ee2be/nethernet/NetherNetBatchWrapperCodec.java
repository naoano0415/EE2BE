package com.ee2be.nethernet;

import io.github.sendablemetatype.netty.channel.nethernet.NetherNetPacket;
import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelHandler.Sharable;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToMessageCodec;
import org.cloudburstmc.protocol.bedrock.netty.BedrockBatchWrapper;

import java.util.List;

/**
 * Converts between raw NetherNet WebRTC data channel messages and Cloudburst
 * {@link BedrockBatchWrapper} frames (without RakNet's 0xFE header byte).
 */
@Sharable
public final class NetherNetBatchWrapperCodec extends MessageToMessageCodec<Object, BedrockBatchWrapper> {

    public static final String NAME = "nethernet-batch-wrapper-codec";
    public static final NetherNetBatchWrapperCodec INSTANCE = new NetherNetBatchWrapperCodec();

    private NetherNetBatchWrapperCodec() {
    }

    @Override
    protected void encode(ChannelHandlerContext ctx, BedrockBatchWrapper msg, List<Object> out) {
        if (msg.getCompressed() == null) {
            throw new IllegalStateException("Bedrock batch was not compressed");
        }
        out.add(msg.getCompressed().retainedSlice());
    }

    @Override
    public boolean acceptInboundMessage(Object msg) {
        return msg instanceof ByteBuf || msg instanceof NetherNetPacket;
    }

    @Override
    protected void decode(ChannelHandlerContext ctx, Object msg, List<Object> out) {
        ByteBuf batch = switch (msg) {
            case ByteBuf reliable -> reliable;
            case NetherNetPacket unreliable -> unreliable.content();
            default -> throw new IllegalArgumentException("Unexpected NetherNet message: " + msg.getClass().getName());
        };
        out.add(BedrockBatchWrapper.newInstance(batch.readRetainedSlice(batch.readableBytes()), null));
    }
}
