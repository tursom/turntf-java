package io.github.tursom.turntf.java;

/**
 * 专用 Stream 请求的路由受理确认，不是对端 OpenAck 或字节 Ack。
 * @param requestId 本连接非零请求 ID，保留 uint64 的完整 long 位模式
 */
public record StreamFrameResult(long requestId) { }
