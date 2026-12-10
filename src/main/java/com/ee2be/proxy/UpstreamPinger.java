package com.ee2be.proxy;

import io.netty.buffer.Unpooled;
import org.cloudburstmc.protocol.bedrock.BedrockPong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Performs a lightweight RakNet Unconnected Ping (0x01) against the upstream
 * Bedrock Edition server to auto-detect its advertised protocol version and MOTD.
 */
public final class UpstreamPinger {
    private static final Logger log = LoggerFactory.getLogger(UpstreamPinger.class);

    private static final byte ID_UNCONNECTED_PING = 0x01;
    private static final byte ID_UNCONNECTED_PONG = 0x1C;
    private static final byte[] RAKNET_MAGIC = {
            0x00, (byte) 0xFF, (byte) 0xFF, 0x00,
            (byte) 0xFE, (byte) 0xFE, (byte) 0xFE, (byte) 0xFE,
            (byte) 0xFD, (byte) 0xFD, (byte) 0xFD, (byte) 0xFD,
            0x12, 0x34, 0x56, 0x78
    };

    private UpstreamPinger() {
    }

    public static BedrockPong ping(InetSocketAddress address, int timeoutMillis) {
        try (DatagramSocket socket = new DatagramSocket()) {
            socket.setSoTimeout(timeoutMillis);

            ByteBuffer pingBuf = ByteBuffer.allocate(1 + 8 + RAKNET_MAGIC.length + 8)
                    .order(ByteOrder.BIG_ENDIAN);
            pingBuf.put(ID_UNCONNECTED_PING);
            pingBuf.putLong(System.currentTimeMillis());
            pingBuf.put(RAKNET_MAGIC);
            pingBuf.putLong(ThreadLocalRandom.current().nextLong());

            byte[] sendData = pingBuf.array();
            socket.send(new DatagramPacket(sendData, sendData.length, address));

            byte[] recvBuf = new byte[2048];
            DatagramPacket recvPacket = new DatagramPacket(recvBuf, recvBuf.length);
            socket.receive(recvPacket);

            int len = recvPacket.getLength();
            // 1 (id) + 8 (time) + 8 (serverGuid) + 16 (magic) + 2 (string length) = 35 bytes header
            if (len < 35 || recvBuf[0] != ID_UNCONNECTED_PONG) {
                return null;
            }
            ByteBuffer in = ByteBuffer.wrap(recvBuf, 0, len).order(ByteOrder.BIG_ENDIAN);
            in.position(1 + 8 + 8 + 16);
            int strLen = Short.toUnsignedInt(in.getShort());
            if (in.remaining() < strLen) {
                strLen = in.remaining();
            }
            byte[] strBytes = new byte[strLen];
            in.get(strBytes);
            return BedrockPong.fromRakNet(Unpooled.wrappedBuffer(strBytes));
        } catch (Exception e) {
            log.debug("[Upstream] RakNet ping to {}:{} failed: {}",
                    address.getHostString(), address.getPort(), e.getMessage());
            return null;
        }
    }
}
