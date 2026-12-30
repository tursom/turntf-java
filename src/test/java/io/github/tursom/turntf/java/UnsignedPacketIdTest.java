package io.github.tursom.turntf.java;

import io.github.tursom.turntf.java.internal.ProtoAdapters;
import org.junit.jupiter.api.Test;
import notifier.client.v1.Client;

import static org.junit.jupiter.api.Assertions.assertEquals;

class UnsignedPacketIdTest {
    @Test
    void preservesAllUint64BitsInPushAndAcceptance() throws Exception {
        for (long id : new long[]{0, Long.MAX_VALUE, Long.MIN_VALUE, Long.MIN_VALUE + 1, -1}) {
            // 经过真实 protobuf 编解码，覆盖服务端的高位瞬时 ID 命名空间。
            Client.Packet packet = Client.Packet.parseFrom(
                Client.Packet.newBuilder().setPacketId(id).build().toByteArray());
            Client.TransientAccepted accepted = Client.TransientAccepted.parseFrom(
                Client.TransientAccepted.newBuilder().setPacketId(id).build().toByteArray());
            assertEquals(id, ProtoAdapters.fromProto(packet).packetId());
            assertEquals(id, ProtoAdapters.fromProto(accepted).packetId());
        }
        assertEquals("18446744073709551615", Long.toUnsignedString(-1));
    }
}
