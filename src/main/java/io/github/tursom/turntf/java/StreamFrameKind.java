package io.github.tursom.turntf.java;

/** 专用 Stream 协议种类，与 relay.proto 的 RelayKind 编号不同。 */
public enum StreamFrameKind {
    /** 建立逻辑流。 */ OPEN(1),
    /** 对端接受逻辑流。 */ OPEN_ACK(2),
    /** 用新 epoch 恢复流。 */ RESUME(3),
    /** offset 起始的字节数据。 */ DATA(4),
    /** 累计 offset 确认及绝对 window 上限。 */ ACK(5),
    /** 关闭逻辑流。 */ CLOSE(6);

    private final int wireValue;
    StreamFrameKind(int wireValue) { this.wireValue = wireValue; }
    /** protobuf uint32 kind 的正式编号。 */
    public int wireValue() { return wireValue; }
    /** 解码正式编号，未知编号不能当作其他种类继续处理。 */
    public static StreamFrameKind fromWireValue(int value) {
        for (StreamFrameKind kind : values()) if (kind.wireValue == value) return kind;
        throw new IllegalArgumentException("unsupported stream kind " + value);
    }
}
