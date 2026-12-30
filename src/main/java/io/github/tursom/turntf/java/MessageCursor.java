package io.github.tursom.turntf.java;

/**
 * 持久化消息的完整去重键，收件箱不同但生产节点和序号相同的消息必须分别保存。
 *
 * @param nodeId 生产节点
 * @param seq 该目标在生产节点上的序号
 * @param recipient 目标用户、频道或广播；null 表示旧格式，由服务端解释为登录用户
 */
public record MessageCursor(long nodeId, long seq, UserRef recipient) {
    /** 兼容旧游标构造和已有存储；上报时省略 recipient。 */
    public MessageCursor(long nodeId, long seq) {
        this(nodeId, seq, null);
    }
}
