package io.github.tursom.turntf.java;

/**
 * 瞬时包发送参数，不参与游标或同步写入。
 * @param target 目标可登录用户
 * @param body 非空正文
 * @param deliveryMode 节点间投递模式
 * @param targetSession 可选的具体会话，仅 WS/UDS 支持；HTTP 服务端没有该请求字段
 * @param traceRequested 是否采集轨迹，可通过 sendPacketResult 取得 traceId
 */
public record SendPacketInput(
    UserRef target,
    byte[] body,
    DeliveryMode deliveryMode,
    SessionRef targetSession,
    boolean traceRequested
) {
    /** 兼容旧构造，不采集轨迹。 */
    public SendPacketInput(UserRef target, byte[] body, DeliveryMode deliveryMode, SessionRef targetSession) {
        this(target, body, deliveryMode, targetSession, false);
    }
}
