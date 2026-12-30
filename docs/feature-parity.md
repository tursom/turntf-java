# Java SDK 功能同步矩阵

基准是本工作区服务端 `turntf/proto/client.proto`、`turntf/proto/relay.proto` 与 `turntf/docs/client-websocket.md`、`point-to-point-stream.md`、`unix-socket-transport.md`。本地两个 proto 与服务端逐字节一致；Gradle 同时生成 Client 和 Relay，产物位于被 Git 忽略的 `build/generated/sources/proto/main/java/`。客户端 wire epoch 保持 `client-v1alpha5`。

## 传输与认证

| 能力 | WebSocket | JDK 21 UDS | HTTP JSON |
|---|---|---|---|
| 标准业务流 | `/ws/client` | TNTF v1 mode 1 | 独立路由 |
| 受限实时流 | `/ws/realtime` | TNTF v1 mode 2 | 不适用 |
| 首次登录 | 首帧 password + 用户坐标或 login_name | 同一 LoginRequest | `/auth/login`，返回 Bearer |
| 重连凭据 | 正式 reconnect_token 字段 | 同一字段 | 不接受实时重连 token |
| token 轮换、过期 | 每次成功登录覆盖 token/Unix 秒期限；到期改用 password | 相同 | Bearer 由调用方独立管理 |
| unauthorized | 清空 token、终止本连接和自动重连、失败 pending | 相同 | 保留既有 HTTP 错误行为 |
| 显式恢复 | 未 close 时再次 connect，重新使用 password | 相同 | 重新调用 HTTP login |
| 版本门禁 | 登录前声明并验证服务端版本，失败停止自动重连 | 相同 | 不适用 |
| 传输期限 | 连接与认证共用 requestTimeout | 另覆盖排队/物理写入 | 由注入的 OkHttpClient 配置 |

短期 token 只保存在该实时客户端进程内，断线时保留，close 或 unauthorized 时清空。`LoginInfo` 公开 `reconnectToken()` 与 `reconnectTokenExpiresAtUnix()`，`toString()` 隐藏 token；旧三参数构造保留。token 登录不同时发送 password；服务端拒绝 token 后不会在后台自动回退密码。`http()` 只复用 HTTP 地址与 OkHttpClient，不共享凭据缓存。

## 24 种客户端请求逐项核对

表中“受限流”同时适用于 WebSocket realtime 和 UDS mode 2。“支持”表示存在正式请求/响应及公开入口，具体权限和资源状态由服务端判断。标准流支持全部 24 种 envelope；其中 login、ack_message 没有请求级 future，stream_frame 既有 raw 也有 tracked。

| # | ClientEnvelope 字段 | Java 入口 | 对应响应 | 受限流 |
|---|---|---|---|---|
| 1 | login | connect | login_response / error | 支持 |
| 2 | send_message | sendMessage / sendMessageResult / sendPacket / sendPacketResult | send_message_response | 仅 transient |
| 3 | ack_message | 持久化后自动发送，受 ackMessages 控制 | 无成功响应 | 接受，不产生持久化推送 |
| 4 | ping | ping | pong | 支持 |
| 5 | create_user | createUser / createChannel | create_user_response | 不支持 |
| 6 | get_user | getUser | get_user_response | 不支持 |
| 7 | update_user | updateUser | update_user_response | 不支持 |
| 8 | delete_user | deleteUser | delete_user_response | 不支持 |
| 9 | list_messages | listMessages | list_messages_response | 不支持 |
| 10 | upsert_user_attachment | upsertAttachment / subscribeChannel / blockUser | upsert_user_attachment_response | 不支持 |
| 11 | delete_user_attachment | deleteAttachment / unsubscribeChannel / unblockUser | delete_user_attachment_response | 不支持 |
| 12 | list_user_attachments | listAttachments / listSubscriptions / listBlockedUsers | list_user_attachments_response | 不支持 |
| 13 | list_events | listEvents | list_events_response | 不支持 |
| 14 | operations_status | operationsStatus | operations_status_response | 不支持 |
| 15 | metrics | metrics | metrics_response | 不支持 |
| 16 | list_cluster_nodes | listClusterNodes | list_cluster_nodes_response | 支持 |
| 17 | list_node_logged_in_users | listNodeLoggedInUsers | list_node_logged_in_users_response | 支持 |
| 18 | resolve_user_sessions | resolveUserSessions | resolve_user_sessions_response | 支持 |
| 19 | get_user_metadata | getUserMetadata | get_user_metadata_response | 不支持 |
| 20 | upsert_user_metadata | upsertUserMetadata | upsert_user_metadata_response | 不支持 |
| 21 | delete_user_metadata | deleteUserMetadata | delete_user_metadata_response | 不支持 |
| 22 | scan_user_metadata | scanUserMetadata | scan_user_metadata_response | 不支持 |
| 23 | list_users | listUsers | list_users_response | 不支持 |
| 24 | stream_frame | sendStreamFrameRaw / sendStreamFrame | 无成功响应 / stream_frame_result | 支持 |

订阅与黑名单仍通过 attachment RPC 映射；不重新引入历史上已移除的专用 RPC。

## 当前用户 selector

以下 WS/UDS 方法接受 `null` 或 `new UserRef(0, 0)`，实际不设置 protobuf 嵌套 selector，由服务端解释为当前登录用户：

- `getUser`、`listMessages`。
- `getUserMetadata`、`upsertUserMetadata`、`deleteUserMetadata`、`scanUserMetadata` 的 owner。
- `upsertAttachment`、`deleteAttachment` 的 owner，仅限 `CHANNEL_SUBSCRIPTION` 与 `USER_BLACKLIST`。
- `listAttachments` 的 owner，仅限未指定类型、`CHANNEL_SUBSCRIPTION` 与 `USER_BLACKLIST`。

半空或负数坐标在发送前同步抛 `IllegalArgumentException`；频道 manager/writer 始终要求显式 owner。`listUsers` 的 uid 空值继续表示“不过滤”。该规则不把需要明确目标的 update/delete/send/resolve 变成当前用户请求，也不把 HTTP 路径参数改为 protobuf selector。

## 专用 Stream

公开 `StreamFrameRequest`、`StreamFramePushed`、`StreamFrameResult` 与 `StreamFrameKind`。收发直接使用 `ClientEnvelope.stream_frame` / `ServerEnvelope.stream_frame`，不通过 SendMessage、TransientAccepted 或 Packet；已有 `relay()` 保留原有 relay.proto-over-packet 协议，两者编号不同。

| kind | 正式编号 | 含义 |
|---|---|---|
| OPEN | 1 | 建立流 |
| OPEN_ACK | 2 | 对端接受流 |
| RESUME | 3 | 切换新 epoch 并恢复 |
| DATA | 4 | 指定 offset 的字节数据 |
| ACK | 5 | 累计 offset 确认与绝对 window 上限 |
| CLOSE | 6 | 关闭流 |

两个公开发送入口均检查：目标两个坐标为正，`targetSession` 必填且满足服务端 `Valid`（节点为正、session ID 去空白后非空），stream ID 恰好 16 字节，payload 不超过 128 KiB，kind 必须是正式六种。session ID 按原字符串回传。null payload 规范化为空；ID 与 payload 防御性复制。

`epoch`、`offset`、`window`、请求 ID 和 packet ID 都保留 Java `long` 的完整 uint64 位模式。负 long 可表示合法高半区值；格式化用 `Long.toUnsignedString`，比较用 `Long.compareUnsigned`，不以有符号正数校验拒绝。请求 ID 分配越过 `Long.MAX_VALUE` 后继续使用高半区，只跳过 0。

```java
var frame = new StreamFrameRequest(target, session, new byte[16],
    StreamFrameKind.OPEN, 1, 0, 65536, new byte[0]);

// raw：request_id=0，只等本地传输发送完成；服务端错误由 onError 接收。
client.sendStreamFrameRaw(frame).join();

// tracked：SDK 分配非零 ID，等待 StreamFrameResult 或同 ID Error。
StreamFrameResult accepted = client.sendStreamFrame(frame).join();
```

`StreamFrameResult` 只说明本次服务端路由受理，不是对端 OpenAck 或字节 Ack。推送仅进入 `ClientListener.onStreamFrame(StreamFramePushed)`；新增方法为默认空实现，旧 listener 无需新增方法即可继续使用。推送不进入 packet listener、CursorStore、AckMessage 或重连补发。

SDK 本层负责帧承载和请求关联；应用负责流的 Open/OpenAck、窗口、连续 offset、累计 Ack、旧 epoch 丢弃及 Resume 状态机，不自动提供 InputStream/OutputStream 或重传管理器。

## trace 与持久化策略

| 能力 | WS / UDS | HTTP |
|---|---|---|
| 持久消息追踪 | SendMessageInput.traceRequested → trace_requested | 同一输入，由 postMessageResult 编码 |
| 瞬时包追踪 | SendPacketInput.traceRequested → trace_requested | postPacketResult 编码 |
| 保留轨迹 ID | SendMessageResult.traceId / SendPacketResult.traceId | 同名结果读取响应 trace_id |
| 旧返回值 | sendMessage/postMessage 返回 Message；sendPacket 返回 RelayAccepted | postMessage 返回 Message；旧 postPacket 返回 void |
| 同步策略 | SendMessageInput.syncMode → 正式 proto enum | sync_mode: force_sync / no_sync，默认省略 |
| 定向瞬时会话 | 支持 target_session | 服务端 HTTP 请求未定义；非零 targetSession 明确拒绝 |

```java
var input = new SendMessageInput(target, body, MessageSyncMode.FORCE_SYNC, true);
SendMessageResult realtime = client.sendMessageResult(input).join();
SendMessageResult rest = client.http().postMessageResult(httpBearer, input);

var packet = new SendPacketInput(target, body, DeliveryMode.ROUTE_RETRY, null, true);
SendPacketResult packetResult = client.http().postPacketResult(httpBearer, packet);
```

未请求轨迹或服务端未返回时 traceId 为空；诊断轨迹由服务端短期保存，普通发送不强制采集。`MessageSyncMode.UNSPECIFIED` 或 null 保持默认；FORCE_SYNC / NO_SYNC 只对持久消息开放。SQLite 接受该参数但不提供额外同步语义，Pebble 按服务端策略执行。HTTP 受理结果的 packet_id 用无损 uint64 解析。

原 `SendMessageInput(target, body)`、`SendPacketInput(target, body, mode, session)` 构造保留，默认不采集轨迹。新增结果方法与旧方法都直接使用原 RPC future 管理，不额外包一层会丢失取消传播的 future。

## 游标与 pending 生命周期

`Message.cursor()` 返回 `(recipient, nodeId, seq)`，MemoryCursorStore 用完整 record 作为正文与游标去重键。两个不同收件箱即使 nodeId、seq 相同也分别保存。proto 编解码、自动 ACK 和重连 seen_messages 全部携带 recipient。

旧 `new MessageCursor(nodeId, seq)` 构造仍有效，recipient 为 null，上报时省略该字段，由服务端按当前登录用户解释。自定义 CursorStore 应迁移到三元组键，不要把旧键扩展规则误用于频道和广播。消息处理顺序仍为 `saveMessage → saveCursor → AckMessage → onMessage`；发送响应先保存消息与游标再完成 future。

tracked Stream 与其他 RPC 共用每连接独立 pending：超时和取消移除条目，断线/close 失败并清空旧连接全部条目，迟到结果无法完成新请求，重连不重放。业务若需重试持久写入，须自行判断是否已经提交，避免重复写入。取消 future 也不代表服务端必然撤销已经收到的请求。

## 本地验证与边界

使用系统 JDK 21 与系统 Gradle：

```bash
gradle --offline test build
```

测试包括原有 UDS、uint64 packet 与 RPC future 回归，以及新增 WS token 轮换/到期/显式恢复、UDS token 恢复、两种传输的专用 Stream、六种 kind、128 KiB/16B/会话校验、uint64 高位、pending 超时/取消/断线、trace/sync 的 WS 与 HTTP 形状、recipient 游标和当前用户 selector。24 种 envelope 名称与正式 descriptor 全集比对，管理 RPC 成功响应逐项完成。

本轮使用 MockWebServer 和真实本机 JDK UNIX socket 对端验证 SDK；真实 turntf 服务端互通由父会话统一执行，本模块不将 mock 或协议对端测试表述为真实服务端验收。
