package io.github.tursom.turntf.java;

/**
 * 瞬时数据包。packetId 保存协议 uint64 的完整位模式，服务端的高位命名空间
 * 会使其表现为负 long；展示时使用 {@link Long#toUnsignedString(long)}。
 *
 * @param packetId 数据包 uint64 标识的完整位模式，在源节点内唯一
 * @param sourceNodeId 源节点 ID
 * @param targetNodeId 目标节点 ID
 * @param recipient 接收者
 * @param sender 发送者
 * @param body 原始业务字节
 * @param deliveryMode 瞬时投递模式
 * @param targetSession 目标会话引用
 */
public record Packet(
    long packetId,
    long sourceNodeId,
    long targetNodeId,
    UserRef recipient,
    UserRef sender,
    byte[] body,
    DeliveryMode deliveryMode,
    SessionRef targetSession
) {
}
