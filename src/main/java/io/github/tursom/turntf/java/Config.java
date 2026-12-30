package io.github.tursom.turntf.java;

import java.time.Duration;
import okhttp3.OkHttpClient;

/**
 * {@link TurntfClient} 的不可变运行配置。
 *
 * <p>{@code unixSocketPath} 为 null 或空串时使用 WebSocket，否则使用 JDK 21 原生 UNIX
 * 流；相对路径以进程工作目录为准，不作空白裁剪。UDS 不改变必填的 {@code baseUrl}，
 * HTTP helper 仍使用该地址。{@code realtimeStream} 分别映射 UDS mode 1/2。
 *
 * @param baseUrl 必填 HTTP/WS 基地址，即使启用 UDS 也保留 HTTP helper 契约
 * @param credentials 登录选择器和密码，两种实时传输共用
 * @param cursorStore 游标存储；null 使用内存实现，先保存消息再保存游标
 * @param listener 登录及推送事件监听器；null 使用空实现
 * @param httpClient HTTP/WS 复用客户端；null 自动创建，UDS 不经其代理或连接池
 * @param reconnect 是否在可重试错误后自动重新拨号登录
 * @param initialReconnectDelay 初始重试间隔；null/非正数默认 1 秒
 * @param maxReconnectDelay 最大退避间隔；null/非正数默认 30 秒
 * @param pingInterval 协议 Ping 周期；null/非正数默认 30 秒
 * @param requestTimeout RPC、连接登录及 UDS 排队写入期限；null/非正数默认 10 秒
 * @param ackMessages 是否在消息和游标持久化后自动发送连接内去重提示
 * @param transientOnly LoginRequest.transient_only；与 realtime 传输 mode 独立
 * @param realtimeStream WebSocket 使用 /ws/realtime，UDS 使用 mode 2；否则普通 mode 1
 * @param unixSocketPath 原生 UNIX socket 路径；null 或空串禁用 UDS
 * @param unixMaxFrameBytes UDS 双向 Protobuf 帧上限，默认 1 MiB，启用 UDS 时须为 1..8 MiB
 */
public record Config(
    String baseUrl,
    Credentials credentials,
    CursorStore cursorStore,
    ClientListener listener,
    OkHttpClient httpClient,
    boolean reconnect,
    Duration initialReconnectDelay,
    Duration maxReconnectDelay,
    Duration pingInterval,
    Duration requestTimeout,
    boolean ackMessages,
    boolean transientOnly,
    boolean realtimeStream,
    String unixSocketPath,
    int unixMaxFrameBytes
) {
    /** UDS 默认帧上限（不含四字节长度头）。 */
    public static final int DEFAULT_UNIX_MAX_FRAME_BYTES = 1024 * 1024;

    public Config {
        if (unixSocketPath != null && !unixSocketPath.isEmpty()
            && (unixMaxFrameBytes < 1 || unixMaxFrameBytes > 8 * 1024 * 1024)) {
            throw new IllegalArgumentException("unixMaxFrameBytes must be in 1..8388608 for UDS");
        }
    }

    /**
     * 保留原 record 的完整构造签名；旧调用继续使用 WebSocket。
     */
    public Config(String baseUrl, Credentials credentials, CursorStore cursorStore,
                  ClientListener listener, OkHttpClient httpClient, boolean reconnect,
                  Duration initialReconnectDelay, Duration maxReconnectDelay,
                  Duration pingInterval, Duration requestTimeout, boolean ackMessages,
                  boolean transientOnly, boolean realtimeStream) {
        this(baseUrl, credentials, cursorStore, listener, httpClient, reconnect,
            initialReconnectDelay, maxReconnectDelay, pingInterval, requestTimeout,
            ackMessages, transientOnly, realtimeStream, null, DEFAULT_UNIX_MAX_FRAME_BYTES);
    }

    /** 使用默认参数和 WebSocket 的便捷构造器。 */
    public Config(String baseUrl, Credentials credentials) {
        this(
            baseUrl,
            credentials,
            null,
            null,
            null,
            true,
            Duration.ofSeconds(1),
            Duration.ofSeconds(30),
            Duration.ofSeconds(30),
            Duration.ofSeconds(10),
            true,
            false,
            false
        );
    }

    /**
     * 使用默认帧上限的 UDS 便捷构造器；HTTP helper 仍通过 baseUrl 访问。
     */
    public Config(String baseUrl, Credentials credentials, String unixSocketPath) {
        this(baseUrl, credentials, null, null, null, true, Duration.ofSeconds(1),
            Duration.ofSeconds(30), Duration.ofSeconds(30), Duration.ofSeconds(10),
            true, false, false, unixSocketPath, DEFAULT_UNIX_MAX_FRAME_BYTES);
    }
}
