package io.github.tursom.turntf.java;

/** 单条持久化消息写入策略，仅 Pebble 提供额外同步语义，不适用于 transient packet。 */
public enum MessageSyncMode {
    /** 使用服务端默认策略。 */
    UNSPECIFIED(""),
    /** 请求同步落盘。 */
    FORCE_SYNC("force_sync"),
    /** 请求不执行同步落盘。 */
    NO_SYNC("no_sync");

    private final String wireValue;
    MessageSyncMode(String wireValue) { this.wireValue = wireValue; }
    /** HTTP JSON 中的值，空串表示省略。 */
    public String wireValue() { return wireValue; }
}
