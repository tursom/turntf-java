package io.github.tursom.turntf.java;

import io.github.tursom.turntf.java.internal.Validation;

/**
 * 专用点对点 Stream 发送帧，不封装为 packet。SDK 只承载帧，不自动实现可靠字节流。
 * epoch、offset、window 均使用 long 的完整 uint64 位模式；比较请用 Long.compareUnsigned。
 *
 * @param target 目标用户，两个坐标均为正
 * @param targetSession 必填且满足服务端 Valid 的具体会话
 * @param streamId 恰好 16 字节的不透明 ID
 * @param kind Open=1、OpenAck=2、Resume=3、Data=4、Ack=5、Close=6
 * @param epoch 流世代，uint64
 * @param offset 字节偏移或累计确认位置，uint64
 * @param window 绝对窗口上限，uint64
 * @param payload 最多 128 KiB，null 规范化为空
 */
public record StreamFrameRequest(UserRef target, SessionRef targetSession, byte[] streamId,
                                 StreamFrameKind kind, long epoch, long offset, long window, byte[] payload) {
    public StreamFrameRequest {
        streamId = Validation.copy(streamId);
        payload = Validation.copy(payload);
    }
    @Override public byte[] streamId() { return streamId.clone(); }
    @Override public byte[] payload() { return payload.clone(); }
}
