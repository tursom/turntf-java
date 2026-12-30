package io.github.tursom.turntf.java;

/**
 * 持久化发送结果。实时路径在正文与游标保存后完成，HTTP 路径仅解析响应。
 * @param message 服务端写入并回显的消息
 * @param traceId 诊断轨迹 ID；未采集时为空串，不包含消息正文
 */
public record SendMessageResult(Message message, String traceId) { }
