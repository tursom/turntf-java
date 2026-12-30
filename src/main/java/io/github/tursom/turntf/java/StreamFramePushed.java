package io.github.tursom.turntf.java;

import io.github.tursom.turntf.java.internal.Validation;

/**
 * 服务端专用 Stream 推送，不进入 packet listener、游标存储或自动 AckMessage。
 * 调用方负责 OpenAck、累计 Ack、窗口、epoch 和恢复状态机；所有 uint64 均保留 long 完整位模式。
 * @param sender 发送用户
 * @param recipient 接收用户
 * @param sourceSession 发送会话，回复时用作 targetSession
 * @param streamId 16 字节流 ID
 * @param kind 正式帧种类
 * @param epoch uint64 世代
 * @param offset uint64 字节位置
 * @param window uint64 绝对窗口上限
 * @param payload 原始字节
 */
public record StreamFramePushed(UserRef sender, UserRef recipient, SessionRef sourceSession, byte[] streamId,
                                StreamFrameKind kind, long epoch, long offset, long window, byte[] payload) {
    public StreamFramePushed {
        streamId = Validation.copy(streamId);
        payload = Validation.copy(payload);
    }
    @Override public byte[] streamId() { return streamId.clone(); }
    @Override public byte[] payload() { return payload.clone(); }
}
