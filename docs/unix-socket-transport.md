# Java 21 原生 UDS 接入

`TurntfClient` 可使用 JDK 21 `UnixDomainSocketAddress` 和
`SocketChannel.open(StandardProtocolFamily.UNIX)` 连接 turntf 的原生 UDS 入口。
服务端协议参考主仓库 `turntf/docs/unix-socket-transport.md`。

## 配置与兼容性

```java
Config config = new Config(
    "http://localhost:8080",
    new Credentials(4096, 1025, PasswordInput.plain("password")),
    cursorStore,
    listener,
    null,                         // 仅 HTTP/WS 使用的 OkHttpClient
    true,                         // 自动重连
    Duration.ofSeconds(1),
    Duration.ofSeconds(30),
    Duration.ofSeconds(30),        // 协议 Ping，服务端默认读空闲期限为 45 秒
    Duration.ofSeconds(10),        // RPC、建立/登录及 UDS 排队写入期限
    true,                         // 消息及游标保存后自动 ack
    false,                        // LoginRequest.transient_only
    true,                         // realtimeStream：UDS mode 2
    "/run/turntf/client.sock",
    Config.DEFAULT_UNIX_MAX_FRAME_BYTES
);
TurntfClient client = new TurntfClient(config);
client.connect().join();
```

`unixSocketPath == null` 或空串表示继续使用 WebSocket；空白不裁剪，以支持实际包含空白的路径。
相对路径以进程工作目录为准。新增三参数构造器 `Config(baseUrl, credentials, unixSocketPath)`
使用默认参数和 1 MiB 帧上限。

`unixMaxFrameBytes` 不含四字节长度头，启用 UDS 时必须为 `1..8388608`，显式 0 非默认哨兵值。
两端上限独立，应按服务端配置选择，客户端同时检查收发帧。未启用 UDS 时不校验此字段。
构造器同步拒绝非法上限；路径不存在、权限不足、平台不支持等错误通过 `connect()` 异步报告，
并遵循配置的重连策略。

原有 `Config(baseUrl, credentials)` 和 13 参数 record 构造签名都保留，委托到新增的
15 参数构造器，旧源码无需修改。原有 record accessor 均保留；record 的组件数量、反射形态、
`toString` 和相等性会包含两个新字段，依赖完整组件形状的集成需要适配。
不修改版本号或本地 proto。

`baseUrl` 仍必填并执行既有 URL 校验，`http()`、`login(...)`、`loginWithPassword(...)`
继续通过 OkHttp 访问该地址。UDS 实时连接不使用 OkHttp 的代理、TLS、连接池或超时配置，
不执行 HTTP Upgrade，不提供 HTTP-over-UDS；UDS 失败不会尝试 WebSocket。

## 线协议与会话语义

客户端先发送完整八字节握手：`54 4e 54 46 01 <mode> 00 00`。
`realtimeStream=false` 对应 mode 1，true 对应 mode 2。该字段不由 `transientOnly` 推断；
mode 2 的实时限制由服务端实施。服务端没有独立握手确认，第一帧仍是现有 `LoginRequest`。
传输 version 1 与 `LoginRequest.protocol_version=client-v1alpha5` 独立。

后续每帧为四字节大端无符号长度和原始 Protobuf，客户端发送 `ClientEnvelope`，
接收 `ServerEnvelope`。读取先校验 `1 <= length <= unixMaxFrameBytes`，再分配正文，
支持拆开的头/正文以及连续多帧。零长度、超限、半头/半正文 EOF、非法 Protobuf 均终止连接，
不复用已丢失帧边界的流。发送使用独立 `ByteBuffer` 头及只读 payload 的 gathering write，
单连接串行写入，不拼接复制正文；超限发送在写入前失败。

两种传输共用登录选择器、密码登录、`seen_messages` 恢复、请求 ID、pending、应用 Ping/Pong、
持久消息 `saveMessage → saveCursor → ack` 和 transient packet/relay 分发。
本模块当前 proto/API 没有 `reconnect_token` 或 `StreamFrame`。
重连沿用现有密码重新认证及持久游标恢复。登录成功响应版本不匹配、鉴权拒绝及
`unsupported_protocol_version` 会停止重试。

瞬时包的 `packetId` 是协议 uint64；服务端使用最高位区分瞬时 ID 命名空间。
`Packet.packetId()` 和 `RelayAccepted.packetId()` 以 long 保留完整 64 位，可能表现为负数，
这不表示无效 ID。日志和界面展示时使用 `Long.toUnsignedString(packetId)`。

## 期限、取消与线程

每次拨号及登录共用 `requestTimeout` 总预算。每个 UDS 写入从入队起计时，使用同一时长预算；
RPC 自身的更早到期可提前结束该连接的未完成写入。底层写入阻塞时，独立的调度器关闭 channel，
立即打断 reader/writer，避免在半帧后继续发送。取消正在排队或写入的 RPC 也会终止流；
如果请求已完整写入，取消只移除 pending，晚到响应会被忽略。
服务端成功响应可早于本地 write future 的完成通知；这种成功不会被当作取消而断开连接。

取消尚未完成的 `connect()` future 会关闭客户端。`close()` 幂等，停止重连，清除当前登录态，
关闭当前及登录中的 channel，中断空闲读/阻塞写，并异步失败全部 pending。
每次连接独占 pending 和事件队列，旧连接的迟到帧不能发布新登录态、完成新 RPC，
也不能通过旧 ack 路径向新连接写入。

原生 reader 负责解析及响应分发，writer 独立串行；登录和推送监听器在每连接的独立串行虚拟线程
队列上执行。RPC future 的完成使用独立虚拟线程，任意同步 continuation 不占用 reader 或期限
调度器。因此事件回调或 RPC continuation 可以等待新的 RPC。事件回调中仍应避免长时间阻塞，
否则会延迟同连接后续事件。关闭/退役后丢弃尚未执行的旧连接事件；已进入用户代码的回调只能
尽力中断。`onError`/`onDisconnect` 在独立虚拟线程通知，不保证跨连接的全局回调顺序。
游标存储在 reader 路径同步执行，必须及时返回，不能在其中等待需要同一 reader 的 RPC。
存储访问跨连接串行化：旧 reader 的存储尚未返回时，断线状态与 pending 仍会及时清理，
下一代等待它退出后再加载游标。旧代在正文保存期间退役后不再开始保存游标，防止旧游标覆盖新进度。
用户的同步存储调用无法强制撤销；持续阻塞会延迟下一次登录，存储实现应设置自己的 I/O 期限。

## 构建与验证

在模块目录下使用 JDK 21 和现有 Gradle：

```bash
gradle test
gradle build
```

`UnixSocketClientTest` 通过真实 JDK `ServerSocketChannel(UNIX)` 验证两种握手、登录/Ping、
消息与 packet 推送、持久化后 ack、嵌套 RPC 回调、重连 pending 失败及游标恢复、关闭/取消、
登录期限、非法协议版本、拆包/连续帧、零/超限/无符号长度、截断、精确帧上限、并发串行写、
对端不读时的写入超时/取消/关闭，并用 MockWebServer 验证 UDS 配置下 HTTP helper 仍走 HTTP。
回归还覆盖成功响应早于写入 future 发布，以及旧 reader 存储挂起期间由写超时触发的跨代游标隔离。
这些测试需要运行环境支持 UNIX socket。部署验收还应连接实际 turntf 服务，验证两个 mode 的
账号登录、Ping/Pong 与瞬时包推送，以及 mode 1 的持久消息收发。
