package com.ee2be.nethernet;

import io.netty.channel.Channel;
import org.cloudburstmc.protocol.bedrock.BedrockPeer;
import org.cloudburstmc.protocol.bedrock.BedrockSessionFactory;

/**
 * BedrockPeer specialization for NetherNet channels, reporting RakNet protocol
 * version 11 semantics for modern compression negotiation.
 */
public final class NetherNetProxyPeer extends BedrockPeer {

    public NetherNetProxyPeer(Channel channel, BedrockSessionFactory sessionFactory) {
        super(channel, sessionFactory);
    }

    @Override
    public int getRakVersion() {
        return 11;
    }
}
