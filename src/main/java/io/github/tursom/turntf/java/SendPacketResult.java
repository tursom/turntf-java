package io.github.tursom.turntf.java;

/**
 * 瞬时发送受理结果，仅表示进入路由层，不保证目标已接收。
 * @param accepted 保留完整 uint64 packetId 位模式的受理信息
 * @param traceId 诊断轨迹 ID，未采集时为空串
 */
public record SendPacketResult(RelayAccepted accepted, String traceId) { }
