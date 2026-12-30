package io.github.tursom.turntf.java;

/**
 * 客户端事件监听器，接收来自 {@link TurntfClient} 的实时生命周期和消息投递回调。
 * <p>
 * 回调方法在 SDK 完成对应协议帧所需的处理后触发。具体来说：
 * <ul>
 *   <li>{@link #onLogin(LoginInfo)} 在登录认证完成后调用</li>
 *   <li>{@link #onMessage(Message)} 在客户端完成消息/游标持久化并（如果启用）尝试排队发送 ACK 后调用</li>
 *   <li>{@link #onPacket(Packet)} 在收到数据包后调用</li>
 *   <li>{@link #onError(Throwable)} 和 {@link #onDisconnect(Throwable)} 在出现异常或断开连接时调用</li>
 * </ul>
 * <p>
 * 登录、消息和 packet 回调在每连接独立的串行虚拟线程队列上执行，不占用传输 reader。
 * RPC future 在独立虚拟线程完成，因此回调可以等待 RPC，但耗时操作会延迟后续事件。
 * 连接退役后不再执行排队的旧事件；已经进入用户代码的回调只能尽力中断。
 * 生命周期错误及断开通知在独立虚拟线程执行，不保证跨连接的全局顺序。
 */
public interface ClientListener {
    /**
     * 用户登录成功后的回调。
     * <p>
     * 当客户端成功完成登录认证并获取到登录信息后触发。
     *
     * @param info 登录信息，包含协议版本、用户身份及 session_ref
     */
    void onLogin(LoginInfo info);

    /**
     * 收到新消息的回调。
     * <p>
     * 在客户端按 saveMessage → saveCursor 完成本地持久化，并（如果启用 ackMessages）
     * 尝试排队发送 ACK 后触发。回调不保证 ACK 已送达服务端；ACK 仅是连接内去重提示，
     * 可靠重连以持久化游标为准。
     *
     * @param message 接收到的消息对象
     */
    void onMessage(Message message);

    /**
     * 收到数据包的回调。
     * <p>
     * 当收到非消息类型的协议数据包时触发（如中继消息、系统通知等）。
     *
     * @param packet 接收到的数据包对象
     */
    void onPacket(Packet packet);

    /**
     * 专用 Stream 帧回调，在本连接串行事件队列执行。默认忽略以兼容已有 listener 实现。
     * 不会转交 onPacket，也不自动持久化、确认或重放；应用自行维护流状态机。
     * @param frame 含发送会话、uint64 世代和位置的原始 Stream 帧
     */
    default void onStreamFrame(StreamFramePushed frame) { }

    /**
     * 发生错误的回调。
     * <p>
     * 当客户端在运行过程中遇到非致命错误时触发。此回调不表示连接断开，
     * 仅通知上层发生了需要关注的异常情况。
     *
     * @param error 错误或异常信息
     */
    void onError(Throwable error);

    /**
     * 连接断开的回调。
     * <p>
     * 当客户端与服务器的 WebSocket 或 UDS 单次连接结束时异步通知，包括显式关闭。
     * SDK 可能已开始重连，应用层应结合 currentLogin 判断当前状态。
     *
     * @param error 导致该次连接结束的原因
     */
    void onDisconnect(Throwable error);
}
