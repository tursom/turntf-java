package io.github.tursom.turntf.java;

/**
 * 发送消息的输入参数记录。
 * <p>
 * 封装了发送消息操作所需的目标用户和消息体。消息体以字节数组形式传递，
 * 上层应用可自行定义序列化协议（如 JSON、Protobuf 等）。
 *
 * @param target 消息的目标用户引用
 * @param body   消息体的原始字节数据
 * @param syncMode 单条持久化策略；null 与 UNSPECIFIED 使用服务端默认值，SQLite 接受但无额外语义
 * @param traceRequested 是否显式采集发送轨迹，可通过 sendMessageResult 取得 traceId
 */
public record SendMessageInput(UserRef target, byte[] body, MessageSyncMode syncMode, boolean traceRequested) {
    /** 兼容旧调用，使用服务端默认同步策略，不采集轨迹。 */
    public SendMessageInput(UserRef target, byte[] body) {
        this(target, body, MessageSyncMode.UNSPECIFIED, false);
    }

    /** 指定同步策略，不采集轨迹。 */
    public SendMessageInput(UserRef target, byte[] body, MessageSyncMode syncMode) {
        this(target, body, syncMode, false);
    }
}
