package io.github.tursom.turntf.java;

import io.github.tursom.turntf.java.internal.ProtoAdapters;
import io.github.tursom.turntf.java.internal.Validation;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import notifier.client.v1.Client;
import okhttp3.OkHttpClient;

/**
 * 支持 WebSocket 和 JDK 21 原生 UDS 的 turntf 高层客户端。
 *
 * <p>两种传输共用首帧登录、seen_messages 重连、RPC、ping 与 saveMessage → saveCursor → ack。
 * 登录和传输建立共用 requestTimeout 期限。事件回调按连接串行，RPC future 的完成在独立
 * 虚拟线程执行，因此事件或 RPC continuation 内等待另一个 RPC 不会阻塞 reader。
 * close 会中断拨号、空闲读取及阻塞写入，并使所有 pending 失败。
 */
public class TurntfClient {
    private static final String CLIENT_PROTOCOL_VERSION = "client-v1alpha5";
    private static final String CLOSED_MESSAGE = "turntf client is closed";
    private static final String NOT_CONNECTED_MESSAGE = "turntf client is not connected";
    private static final String DISCONNECTED_MESSAGE = "turntf transport disconnected";

    private final Config config;
    private final CursorStore cursorStore;
    private final ClientListener listener;
    private final OkHttpClient httpClient;
    private final TurntfHttpClient http;
    private final ScheduledExecutorService scheduler;
    private final AtomicLong requestId = new AtomicLong();
    private final AtomicBoolean firstSignal = new AtomicBoolean();
    // stateLock protects lifecycle transitions that must update socket/auth/loginInfo together.
    // Individual reads stay volatile so hot paths such as sendEnvelope avoid coarse locking.
    private final Object stateLock = new Object();
    // reader 可仍在同步存储调用中而写入失败已触发重连；跨代串行化存储访问，避免
    // 新代保存较新游标后，旧 reader 才返回并把游标倒退。该锁不用于网络/生命周期清理。
    private final java.util.concurrent.locks.ReentrantLock cursorLock = new java.util.concurrent.locks.ReentrantLock();

    private volatile Attempt activeAttempt;
    private volatile LoginInfo loginInfo;
    private volatile boolean authenticated;
    private volatile boolean closed;
    private volatile boolean stopReconnect;
    private volatile Thread managerThread;
    private volatile ScheduledFuture<?> pingTask;
    private volatile CompletableFuture<Void> firstConnect = new CompletableFuture<>();
    private volatile Relay relay;
    // 独立于 loginInfo 保存，断线时会话快照清空但短期重连凭据仍可复用。
    // 只在 stateLock 下读写，禁止与 HTTP Bearer 混用。
    private String reconnectToken = "";
    private long reconnectTokenExpiresAtUnix;

    public TurntfClient(Config config) {
        this.config = normalize(config);
        this.cursorStore = this.config.cursorStore();
        this.listener = this.config.listener();
        this.httpClient = this.config.httpClient();
        this.http = new TurntfHttpClient(this.config.baseUrl(), this.httpClient);
        this.scheduler = Executors.newSingleThreadScheduledExecutor(new NamedThreadFactory("turntf-java-scheduler"));
    }

    public TurntfHttpClient http() {
        return http;
    }

    /**
     * 返回当前传输上已认证的会话快照；断线或 close 后立即为空。
     */
    public Optional<LoginInfo> currentLogin() {
        return Optional.ofNullable(loginInfo);
    }

    /**
     * Returns the relay connection manager (lazily initialized).
     */
    public Relay relay() {
        if (relay == null) {
            synchronized (this) {
                if (relay == null) {
                    relay = new Relay(this);
                }
            }
        }
        return relay;
    }

    /**
     * Delegates to {@link TurntfHttpClient#login(long, long, String)}.
     */
    public String login(long nodeId, long userId, String password) {
        return http.login(nodeId, userId, password);
    }

    /**
     * Delegates to {@link TurntfHttpClient#login(String, String)}.
     */
    public String login(String loginName, String password) {
        return http.login(loginName, password);
    }

    /**
     * Delegates to {@link TurntfHttpClient#loginWithPassword(long, long, PasswordInput)}.
     */
    public String loginWithPassword(long nodeId, long userId, PasswordInput password) {
        return http.loginWithPassword(nodeId, userId, password);
    }

    /**
     * Delegates to {@link TurntfHttpClient#loginWithPassword(String, PasswordInput)}.
     */
    public String loginWithPassword(String loginName, PasswordInput password) {
        return http.loginWithPassword(loginName, password);
    }

    /**
     * 启动实时连接生命周期，在首次认证成功后完成；UDS 拨号和登录同样受 requestTimeout 约束。
     *
     * <p>成功认证会轮换 reconnect token，自动重连优先使用未到期 token。unauthorized 会
     * 清缓存并停止自动重连；未 close 时可显式再次调用本方法进行密码认证。
     * 后续重连由管理线程负责。取消返回的首次连接 future 会关闭整个客户端，包括正在
     * 拨号或等待登录的连接；成功完成后取消不影响现有会话。
     */
    public CompletableFuture<Void> connect() {
        synchronized (stateLock) {
            if (closed) {
                return CompletableFuture.failedFuture(closedError());
            }
            if (authenticated) {
                return CompletableFuture.completedFuture(null);
            }
            if (stopReconnect && managerThread != null && managerThread.isAlive()) {
                // unauthorized 的退役通知可能先于 manager 退出。显式 connect 必须等旧循环
                // 结束再重置停止标志，否则旧循环可能把新连接当作自己的重连。
                Thread retiring = managerThread;
                CompletableFuture<Void> retry = new CompletableFuture<>();
                Thread.startVirtualThread(() -> {
                    try {
                        retiring.join();
                        if (!retry.isCancelled()) connect().whenComplete((value, error) -> finish(retry, value, error));
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                        finish(retry, null, error);
                    }
                });
                retry.whenComplete((value, error) -> { if (retry.isCancelled()) close(); });
                return retry;
            }
            if (managerThread == null || !managerThread.isAlive()) {
                stopReconnect = false;
                // 上一代 manager 已经结束时，完成线程可能尚未通知旧 future；新显式连接仍须
                // 无条件建立新的等待对象，避免继承旧代 firstSignal 而永远无法完成。
                firstConnect = new CompletableFuture<>();
                firstSignal.set(false);
                managerThread = Thread.ofPlatform().name("turntf-java-client").start(this::runLoop);
            }
            CompletableFuture<Void> connecting = firstConnect;
            connecting.whenComplete((unused, error) -> {
                if (connecting.isCancelled()) {
                    close();
                }
            });
            return connecting;
        }
    }

    /**
     * 停止重连并中断当前传输的拨号/读取/写入，使首次连接和 pending RPC 异常完成。
     * 此操作幂等，返回后 currentLogin 立即为空；用户 continuation 异步执行。
     */
    public void close() {
        Attempt attempt;
        synchronized (stateLock) {
            if (closed) {
                return;
            }
            closed = true;
            cancelPingTask();
            authenticated = false;
            loginInfo = null;
            clearReconnectToken();
            attempt = activeAttempt;
            if (managerThread != null) {
                managerThread.interrupt();
            }
        }
        if (attempt != null) {
            endAttempt(attempt, closedError());
        }
        signalFirstConnectFailureIfNeeded(closedError());
        scheduler.shutdownNow();
    }

    /**
     * Sends an application-level ping over the websocket RPC channel.
     */
    public CompletableFuture<Void> ping() {
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setPing(Client.Ping.newBuilder().setRequestId(requestId).build())
                .build(),
            ignored -> null
        );
    }

    /**
     * Sends a durable message through the websocket API.
     *
     * <p>The returned future completes only after the echoed persistent message has been converted
     * back into the public model and persisted through {@link CursorStore}.
     */
    public CompletableFuture<Message> sendMessage(SendMessageInput input) {
        return sendMessageRpc(input, SendMessageResult::message);
    }

    /**
     * 发送持久化消息并返回 traceId；开启采集需设置 input.traceRequested。
     * future 在 saveMessage → saveCursor 后完成，取消/超时/断线不自动重放发送。
     * @param input 目标、正文、持久化策略与追踪开关
     * @return 消息与轨迹 ID；未采集时 ID 为空
     */
    public CompletableFuture<SendMessageResult> sendMessageResult(SendMessageInput input) {
        return sendMessageRpc(input, Function.identity());
    }

    private <T> CompletableFuture<T> sendMessageRpc(SendMessageInput input, Function<SendMessageResult, T> mapper) {
        Validation.validateUserRef(input.target(), "target");
        if (input.body() == null || input.body().length == 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("body is required"));
        }
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setSendMessage(Client.SendMessageRequest.newBuilder()
                    .setRequestId(requestId)
                    .setTarget(ProtoAdapters.toProto(input.target()))
                    .setBody(com.google.protobuf.ByteString.copyFrom(input.body()))
                    .setDeliveryKind(Client.ClientDeliveryKind.CLIENT_DELIVERY_KIND_PERSISTENT)
                    .setDeliveryMode(Client.ClientDeliveryMode.CLIENT_DELIVERY_MODE_UNSPECIFIED)
                    .setSyncMode(ProtoAdapters.toProto(input.syncMode()))
                    .setTraceRequested(input.traceRequested())
                    .build())
                .build(),
            value -> mapper.apply(requireType(value, SendMessageResult.class, "missing message in send_message_response"))
        );
    }

    public CompletableFuture<Message> postMessage(SendMessageInput input) {
        return sendMessage(input);
    }

    /**
     * Sends a transient packet through the websocket API.
     *
     * <p>If {@code targetSession} is present, the server will attempt to route the packet to that
     * concrete online session instead of picking any current session for the target user.
     */
    public CompletableFuture<RelayAccepted> sendPacket(SendPacketInput input) {
        return sendPacketRpc(input, SendPacketResult::accepted);
    }

    /**
     * 发送瞬时包并返回受理信息及 traceId。受理不保证送达；请求不会在重连后重放。
     * @param input 含可选会话与追踪开关的包参数
     * @return 本次路由受理结果
     */
    public CompletableFuture<SendPacketResult> sendPacketResult(SendPacketInput input) {
        return sendPacketRpc(input, Function.identity());
    }

    private <T> CompletableFuture<T> sendPacketRpc(SendPacketInput input, Function<SendPacketResult, T> mapper) {
        Validation.validateUserRef(input.target(), "target");
        if (input.body() == null || input.body().length == 0) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("body is required"));
        }
        Validation.validateDeliveryMode(input.deliveryMode());
        if (input.targetSession() != null && !input.targetSession().isZero()) {
            Validation.validateSessionRef(input.targetSession(), "targetSession");
        }
        return rpc(
            requestId -> {
                Client.SendMessageRequest.Builder builder = Client.SendMessageRequest.newBuilder()
                    .setRequestId(requestId)
                    .setTarget(ProtoAdapters.toProto(input.target()))
                    .setBody(com.google.protobuf.ByteString.copyFrom(input.body()))
                    .setDeliveryKind(Client.ClientDeliveryKind.CLIENT_DELIVERY_KIND_TRANSIENT)
                    .setDeliveryMode(ProtoAdapters.toProto(input.deliveryMode()))
                    .setTraceRequested(input.traceRequested())
                    .setSyncMode(Client.ClientMessageSyncMode.CLIENT_MESSAGE_SYNC_MODE_UNSPECIFIED);
                if (input.targetSession() != null && !input.targetSession().isZero()) {
                    builder.setTargetSession(ProtoAdapters.toProto(input.targetSession()));
                }
                return Client.ClientEnvelope.newBuilder().setSendMessage(builder.build()).build();
            },
            value -> mapper.apply(requireType(value, SendPacketResult.class, "missing transient_accepted in send_message_response"))
        );
    }

    /**
     * 发送 request_id=0 的专用 Stream 帧，只等待传输发送完成，不等待服务端结果。
     * 服务端错误以 onError 通知；不参与 pending、游标、packet 或自动重放。
     * @param frame 有效目标会话、16B ID、正式 kind 和最多 128KiB payload
     * @return 本地传输发送完成的 future，不表示远端接收或处理
     */
    public CompletableFuture<Void> sendStreamFrameRaw(StreamFrameRequest frame) {
        Validation.validateStreamFrame(frame);
        try {
            Attempt attempt = activeAttempt;
            return sendEnvelope(attempt, Client.ClientEnvelope.newBuilder()
                .setStreamFrame(ProtoAdapters.toProto(frame, 0)).build());
        } catch (Throwable error) {
            return CompletableFuture.failedFuture(error);
        }
    }

    /**
     * 分配本连接非零 request_id 并等待 StreamFrameResult 或同 ID 的 Error。
     * 与普通 RPC 共用超时、取消、断线清理；旧世代响应不能完成新请求，也不重放。
     * 结果仅为路由受理，OpenAck/字节 Ack 仍通过 onStreamFrame 独立接收。
     * @param frame 专用 Stream 帧
     * @return 服务端受理结果
     */
    public CompletableFuture<StreamFrameResult> sendStreamFrame(StreamFrameRequest frame) {
        Validation.validateStreamFrame(frame);
        return rpc(id -> Client.ClientEnvelope.newBuilder().setStreamFrame(ProtoAdapters.toProto(frame, id)).build(),
            value -> requireType(value, StreamFrameResult.class, "missing stream_frame_result"));
    }

    public CompletableFuture<RelayAccepted> sendPacketToSession(UserRef target, SessionRef session, byte[] body, DeliveryMode mode) {
        return sendPacket(new SendPacketInput(target, body, mode, session));
    }

    public CompletableFuture<User> createUser(CreateUserRequest request) {
        if (request.username() == null || request.username().isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("username is required"));
        }
        if (request.role() == null || request.role().isEmpty()) {
            return CompletableFuture.failedFuture(new IllegalArgumentException("role is required"));
        }
        return rpc(
            requestId -> {
                Client.CreateUserRequest.Builder builder = Client.CreateUserRequest.newBuilder()
                    .setRequestId(requestId)
                    .setUsername(request.username())
                    .setPassword(request.password() == null ? "" : request.password().wireValue())
                    .setProfileJson(com.google.protobuf.ByteString.copyFrom(request.profileJson() == null ? new byte[0] : request.profileJson()))
                    .setRole(request.role());
                if (request.loginName() != null) {
                    builder.setLoginName(request.loginName());
                }
                return Client.ClientEnvelope.newBuilder().setCreateUser(builder.build()).build();
            },
            value -> requireType(value, User.class, "missing user in create_user_response")
        );
    }

    public CompletableFuture<User> createChannel(CreateUserRequest request) {
        return createUser(new CreateUserRequest(
            request.username(),
            request.loginName(),
            request.password(),
            request.profileJson(),
            request.role() == null || request.role().isEmpty() ? "channel" : request.role()
        ));
    }

    /** 查询用户；null/全零 selector 表示当前登录用户并在 wire 上省略，半空坐标拒绝。 */
    public CompletableFuture<User> getUser(UserRef target) {
        Validation.validateOptionalUserRef(target, "target");
        return rpc(
            requestId -> {
                Client.GetUserRequest.Builder builder = Client.GetUserRequest.newBuilder().setRequestId(requestId);
                if (!Validation.isZeroUserRef(target)) builder.setUser(ProtoAdapters.toProto(target));
                return Client.ClientEnvelope.newBuilder().setGetUser(builder).build();
            },
            value -> requireType(value, User.class, "missing user in get_user_response")
        );
    }

    public CompletableFuture<User> updateUser(UserRef target, UpdateUserRequest request) {
        Validation.validateUserRef(target, "target");
        return rpc(
            requestId -> {
                Client.UpdateUserRequest.Builder builder = Client.UpdateUserRequest.newBuilder()
                    .setRequestId(requestId)
                    .setUser(ProtoAdapters.toProto(target));
                if (request.username() != null) {
                    builder.setUsername(Client.StringField.newBuilder().setValue(request.username()).build());
                }
                if (request.password() != null) {
                    builder.setPassword(Client.StringField.newBuilder().setValue(request.password().wireValue()).build());
                }
                if (request.profileJson() != null) {
                    builder.setProfileJson(Client.BytesField.newBuilder().setValue(com.google.protobuf.ByteString.copyFrom(request.profileJson())).build());
                }
                if (request.role() != null) {
                    builder.setRole(Client.StringField.newBuilder().setValue(request.role()).build());
                }
                if (request.loginName() != null) {
                    // UpdateUserRequest is patch-like: omitted login_name means "leave unchanged",
                    // while the empty string means "explicitly unbind the current login name".
                    builder.setLoginName(Client.StringField.newBuilder().setValue(request.loginName()).build());
                }
                return Client.ClientEnvelope.newBuilder().setUpdateUser(builder.build()).build();
            },
            value -> requireType(value, User.class, "missing user in update_user_response")
        );
    }

    public CompletableFuture<DeleteUserResult> deleteUser(UserRef target) {
        Validation.validateUserRef(target, "target");
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setDeleteUser(Client.DeleteUserRequest.newBuilder()
                    .setRequestId(requestId)
                    .setUser(ProtoAdapters.toProto(target))
                    .build())
                .build(),
            value -> requireType(value, DeleteUserResult.class, "missing status in delete_user_response")
        );
    }

    /**
     * 查询当前登录用户可通讯的活跃用户集合。
     * <p>
     * 该 RPC 对应服务端新增的 {@code list_users} 能力，返回“当前可发或可收消息”的用户并集。
     * 普通用户查看他人时，响应里的 {@link User#loginName()} 可能为空字符串；管理员和查看自己
     * 时保持可见。
     */
    public CompletableFuture<List<User>> listUsers() {
        return listUsers(ListUsersFilter.empty());
    }

    /**
     * 查询当前登录用户可通讯的活跃用户集合，并按名称过滤。
     *
     * @param name 可选名称过滤，服务端按大小写不敏感子串匹配
     * @return 过滤后的用户列表
     */
    public CompletableFuture<List<User>> listUsers(String name) {
        return listUsers(new ListUsersFilter(name, null));
    }

    /**
     * 查询当前登录用户可通讯的活跃用户集合，并按 uid 精确过滤。
     * <p>
     * 与 HTTP 路径不同，WebSocket / protobuf 会把 {@code uid} 直接编码成
     * {@code ListUsersRequest.uid = UserRef}。传入 {@code null} 或 {@code new UserRef(0, 0)}
     * 时，SDK 会省略该字段，保持“不过滤 uid”的语义。
     *
     * @param uid 可选 uid 过滤
     * @return 过滤后的用户列表
     */
    public CompletableFuture<List<User>> listUsers(UserRef uid) {
        return listUsers(new ListUsersFilter(null, uid));
    }

    /**
     * 查询当前登录用户可通讯的活跃用户集合，并同时应用名称和 uid 过滤。
     *
     * @param name 可选名称过滤
     * @param uid  可选 uid 过滤
     * @return 过滤后的用户列表
     */
    public CompletableFuture<List<User>> listUsers(String name, UserRef uid) {
        return listUsers(new ListUsersFilter(name, uid));
    }

    /**
     * 查询当前登录用户可通讯的活跃用户集合，并应用统一过滤对象。
     * <p>
     * SDK 会在本地验证 {@code uid}：全零 UserRef 表示“不按 uid 过滤”，半空坐标会抛出
     * {@link IllegalArgumentException}，避免发出服务端必然拒绝的非法 protobuf 请求。
     *
     * @param filter 可选过滤条件；为 {@code null} 时视为无过滤
     * @return 过滤后的用户列表
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<List<User>> listUsers(ListUsersFilter filter) {
        ListUsersFilter normalized = normalizeListUsersFilter(filter);
        Validation.validateOptionalUserRef(normalized.uid(), "filter.uid");
        return rpc(
            requestId -> {
                Client.ListUsersRequest.Builder builder = Client.ListUsersRequest.newBuilder()
                    .setRequestId(requestId);
                String name = normalizeOptionalQueryValue(normalized.name());
                if (name != null) {
                    builder.setName(name);
                }
                if (!Validation.isZeroUserRef(normalized.uid())) {
                    builder.setUid(ProtoAdapters.toProto(normalized.uid()));
                }
                return Client.ClientEnvelope.newBuilder().setListUsers(builder.build()).build();
            },
            value -> (List<User>) requireType(value, List.class, "missing items in list_users_response")
        );
    }

    /**
     * 创建或更新附件，通过正式 attachment RPC 实现订阅、黑名单和频道管理关系。
     * @param owner null/全零仅在订阅和黑名单时表示当前用户；频道 manager/writer 必须显式指定
     * @param subject 必填的关系目标
     * @param attachmentType 关系类型
     * @param configJson 原始 JSON 字节，null 编码为空字节
     * @return 服务端回显的附件
     */
    public CompletableFuture<Attachment> upsertAttachment(UserRef owner, UserRef subject, AttachmentType attachmentType, byte[] configJson) {
        Validation.validateAttachmentOwner(owner, attachmentType, false);
        Validation.validateUserRef(subject, "subject");
        return rpc(
            requestId -> {
                Client.UpsertUserAttachmentRequest.Builder builder = Client.UpsertUserAttachmentRequest.newBuilder()
                    .setRequestId(requestId)
                    .setSubject(ProtoAdapters.toProto(subject))
                    .setAttachmentType(ProtoAdapters.toProto(attachmentType))
                    .setConfigJson(com.google.protobuf.ByteString.copyFrom(configJson == null ? new byte[0] : configJson));
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                return Client.ClientEnvelope.newBuilder().setUpsertUserAttachment(builder).build();
            },
            value -> requireType(value, Attachment.class, "missing attachment in upsert_user_attachment_response")
        );
    }

    /**
     * 删除附件并返回服务端 tombstone。
     * @param owner 订阅/黑名单允许 null 或全零回退当前用户；频道管理关系不允许
     * @param subject 必填的关系目标
     * @param attachmentType 关系类型
     * @return 已删除关系的回显
     */
    public CompletableFuture<Attachment> deleteAttachment(UserRef owner, UserRef subject, AttachmentType attachmentType) {
        Validation.validateAttachmentOwner(owner, attachmentType, false);
        Validation.validateUserRef(subject, "subject");
        return rpc(
            requestId -> {
                Client.DeleteUserAttachmentRequest.Builder builder = Client.DeleteUserAttachmentRequest.newBuilder()
                    .setRequestId(requestId)
                    .setSubject(ProtoAdapters.toProto(subject))
                    .setAttachmentType(ProtoAdapters.toProto(attachmentType));
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                return Client.ClientEnvelope.newBuilder().setDeleteUserAttachment(builder).build();
            },
            value -> requireType(value, Attachment.class, "missing attachment in delete_user_attachment_response")
        );
    }

    /**
     * 列举附件；当前用户回退由省略 owner 表达，不在客户端推断登录坐标。
     * @param owner null/全零表示当前用户，此时类型只允许 null、订阅或黑名单
     * @param attachmentType null 表示服务端默认列表，显式 owner 可查询频道管理关系
     * @return 附件列表
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<List<Attachment>> listAttachments(UserRef owner, AttachmentType attachmentType) {
        Validation.validateAttachmentOwner(owner, attachmentType, true);
        return rpc(
            requestId -> {
                Client.ListUserAttachmentsRequest.Builder builder = Client.ListUserAttachmentsRequest.newBuilder()
                    .setRequestId(requestId)
                    .setAttachmentType(ProtoAdapters.toProto(attachmentType));
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                return Client.ClientEnvelope.newBuilder().setListUserAttachments(builder).build();
            },
            value -> (List<Attachment>) requireType(value, List.class, "missing items in list_user_attachments_response")
        );
    }

    public CompletableFuture<Subscription> subscribeChannel(UserRef subscriber, UserRef channel) {
        return upsertAttachment(subscriber, channel, AttachmentType.CHANNEL_SUBSCRIPTION, "{}".getBytes())
            .thenApply(attachment -> new Subscription(attachment.owner(), attachment.subject(), attachment.attachedAt(), attachment.deletedAt(), attachment.originNodeId()));
    }

    public CompletableFuture<Void> createSubscription(UserRef subscriber, UserRef channel) {
        return subscribeChannel(subscriber, channel).thenApply(ignored -> null);
    }

    public CompletableFuture<Subscription> unsubscribeChannel(UserRef subscriber, UserRef channel) {
        return deleteAttachment(subscriber, channel, AttachmentType.CHANNEL_SUBSCRIPTION)
            .thenApply(attachment -> new Subscription(attachment.owner(), attachment.subject(), attachment.attachedAt(), attachment.deletedAt(), attachment.originNodeId()));
    }

    public CompletableFuture<List<Subscription>> listSubscriptions(UserRef subscriber) {
        return listAttachments(subscriber, AttachmentType.CHANNEL_SUBSCRIPTION)
            .thenApply(items -> items.stream().map(item -> new Subscription(item.owner(), item.subject(), item.attachedAt(), item.deletedAt(), item.originNodeId())).toList());
    }

    public CompletableFuture<BlacklistEntry> blockUser(UserRef owner, UserRef blocked) {
        return upsertAttachment(owner, blocked, AttachmentType.USER_BLACKLIST, "{}".getBytes())
            .thenApply(attachment -> new BlacklistEntry(attachment.owner(), attachment.subject(), attachment.attachedAt(), attachment.deletedAt(), attachment.originNodeId()));
    }

    public CompletableFuture<BlacklistEntry> unblockUser(UserRef owner, UserRef blocked) {
        return deleteAttachment(owner, blocked, AttachmentType.USER_BLACKLIST)
            .thenApply(attachment -> new BlacklistEntry(attachment.owner(), attachment.subject(), attachment.attachedAt(), attachment.deletedAt(), attachment.originNodeId()));
    }

    public CompletableFuture<List<BlacklistEntry>> listBlockedUsers(UserRef owner) {
        return listAttachments(owner, AttachmentType.USER_BLACKLIST)
            .thenApply(items -> items.stream().map(item -> new BlacklistEntry(item.owner(), item.subject(), item.attachedAt(), item.deletedAt(), item.originNodeId())).toList());
    }

    /**
     * Reads a single metadata entry for the given owner through the websocket RPC channel.
     *
     * <p>Realtime protobuf keeps metadata as raw bytes only. The returned
     * {@link UserMetadata#typedValue()} therefore always stays {@code null}; callers that need the
     * HTTP {@code typed_value} view should use {@link #http()} and
     * {@link TurntfHttpClient#getUserMetadata(String, UserRef, String)} instead.
     * @param owner null/全零时省略 selector，服务端按当前用户解释；半空坐标拒绝
     * @param key 合法的元数据键
     * @return 原始字节元数据
     */
    public CompletableFuture<UserMetadata> getUserMetadata(UserRef owner, String key) {
        Validation.validateOptionalUserRef(owner, "owner");
        Validation.validateUserMetadataKey(key, "key");
        return rpc(
            requestId -> {
                Client.GetUserMetadataRequest.Builder builder = Client.GetUserMetadataRequest.newBuilder()
                    .setRequestId(requestId).setKey(key);
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                return Client.ClientEnvelope.newBuilder().setGetUserMetadata(builder).build();
            },
            value -> requireType(value, UserMetadata.class, "missing metadata in get_user_metadata_response")
        );
    }

    /**
     * Creates or replaces a metadata entry for the given owner through websocket/protobuf raw
     * bytes.
     *
     * <p>The protobuf schema carries {@code expires_at} as an optional nested string field so the
     * client can distinguish between "server chooses default" and an explicit timestamp when the
     * protocol evolves. Unlike HTTP JSON, realtime protobuf has no {@code typed_value} field, so
     * callers must provide the final raw bytes directly. This is also why
     * {@code system.visible_to_others} should be sent as the UTF-8 bytes of {@code true} or
     * {@code false}.
     * @param owner null/全零时省略 selector，由服务端使用当前登录用户
     * @param key 合法的元数据键
     * @param value 写入的原始字节，null 编码为空
     * @param expiresAt 可选过期时间，null 不设置 wrapper
     * @return 服务端回显元数据
     */
    public CompletableFuture<UserMetadata> upsertUserMetadata(UserRef owner, String key, byte[] value, String expiresAt) {
        Validation.validateOptionalUserRef(owner, "owner");
        Validation.validateUserMetadataKey(key, "key");
        Validation.validateUpsertUserMetadataRequest(key, new UpsertUserMetadataRequest(value == null ? new byte[0] : value, expiresAt), "request");
        return rpc(
            requestId -> {
                Client.UpsertUserMetadataRequest.Builder builder = Client.UpsertUserMetadataRequest.newBuilder()
                    .setRequestId(requestId)
                    .setKey(key)
                    .setValue(com.google.protobuf.ByteString.copyFrom(value == null ? new byte[0] : value));
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                if (expiresAt != null) {
                    builder.setExpiresAt(Client.StringField.newBuilder().setValue(expiresAt).build());
                }
                return Client.ClientEnvelope.newBuilder().setUpsertUserMetadata(builder.build()).build();
            },
            valueObject -> requireType(valueObject, UserMetadata.class, "missing metadata in upsert_user_metadata_response")
        );
    }

    /**
     * Creates or replaces a private metadata entry with no expiration.
     */
    public CompletableFuture<UserMetadata> upsertUserMetadata(UserRef owner, String key, byte[] value) {
        return upsertUserMetadata(owner, key, value, null);
    }

    /**
     * Deletes a metadata entry and returns the tombstone echoed by the server.
     * @param owner null/全零时省略 selector，由服务端使用当前登录用户
     * @param key 要删除的元数据键
     * @return 元数据 tombstone
     */
    public CompletableFuture<UserMetadata> deleteUserMetadata(UserRef owner, String key) {
        Validation.validateOptionalUserRef(owner, "owner");
        Validation.validateUserMetadataKey(key, "key");
        return rpc(
            requestId -> {
                Client.DeleteUserMetadataRequest.Builder builder = Client.DeleteUserMetadataRequest.newBuilder()
                    .setRequestId(requestId).setKey(key);
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                return Client.ClientEnvelope.newBuilder().setDeleteUserMetadata(builder).build();
            },
            value -> requireType(value, UserMetadata.class, "missing metadata in delete_user_metadata_response")
        );
    }

    /**
     * Scans metadata keys in ascending order through websocket/protobuf.
     *
     * <p>{@code limit == 0} keeps the server-side default page size. Returned items still expose
     * raw bytes only; websocket/protobuf never carries the HTTP {@code typed_value} view.
     * @param owner null/全零时省略 selector，由服务端使用当前登录用户
     * @param prefix 可选前缀
     * @param after 可选分页游标
     * @param limit 0 使用服务端默认，最大 1000
     * @return 当前页和 nextAfter
     */
    public CompletableFuture<UserMetadataScanResult> scanUserMetadata(UserRef owner, String prefix, String after, int limit) {
        Validation.validateOptionalUserRef(owner, "owner");
        Validation.validateUserMetadataScan(prefix, after, limit);
        return rpc(
            requestId -> {
                Client.ScanUserMetadataRequest.Builder builder = Client.ScanUserMetadataRequest.newBuilder()
                    .setRequestId(requestId)
                    .setPrefix(prefix == null ? "" : prefix)
                    .setAfter(after == null ? "" : after)
                    .setLimit(limit);
                if (!Validation.isZeroUserRef(owner)) builder.setOwner(ProtoAdapters.toProto(owner));
                return Client.ClientEnvelope.newBuilder().setScanUserMetadata(builder).build();
            },
            value -> requireType(value, UserMetadataScanResult.class, "missing scan result in scan_user_metadata_response")
        );
    }

    /**
     * 查询持久消息；null/全零目标在 wire 上省略，表示当前用户。
     * @param target 目标收件箱，半空或负坐标拒绝
     * @param limit 服务端查询条数
     * @return 持久消息列表，不自动将查询结果写入 CursorStore
     */
    @SuppressWarnings("unchecked")
    public CompletableFuture<List<Message>> listMessages(UserRef target, int limit) {
        Validation.validateOptionalUserRef(target, "target");
        return rpc(
            requestId -> {
                Client.ListMessagesRequest.Builder builder = Client.ListMessagesRequest.newBuilder()
                    .setRequestId(requestId).setLimit(limit);
                if (!Validation.isZeroUserRef(target)) builder.setUser(ProtoAdapters.toProto(target));
                return Client.ClientEnvelope.newBuilder().setListMessages(builder).build();
            },
            value -> (List<Message>) requireType(value, List.class, "missing items in list_messages_response")
        );
    }

    @SuppressWarnings("unchecked")
    public CompletableFuture<List<Event>> listEvents(long after, int limit) {
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setListEvents(Client.ListEventsRequest.newBuilder()
                    .setRequestId(requestId)
                    .setAfter(after)
                    .setLimit(limit)
                    .build())
                .build(),
            value -> (List<Event>) requireType(value, List.class, "missing items in list_events_response")
        );
    }

    @SuppressWarnings("unchecked")
    public CompletableFuture<List<ClusterNode>> listClusterNodes() {
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setListClusterNodes(Client.ListClusterNodesRequest.newBuilder().setRequestId(requestId).build())
                .build(),
            value -> (List<ClusterNode>) requireType(value, List.class, "missing items in list_cluster_nodes_response")
        );
    }

    @SuppressWarnings("unchecked")
    public CompletableFuture<List<LoggedInUser>> listNodeLoggedInUsers(long nodeId) {
        Validation.requirePositive(nodeId, "nodeId");
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setListNodeLoggedInUsers(Client.ListNodeLoggedInUsersRequest.newBuilder()
                    .setRequestId(requestId)
                    .setNodeId(nodeId)
                    .build())
                .build(),
            value -> (List<LoggedInUser>) requireType(value, List.class, "missing items in list_node_logged_in_users_response")
        );
    }

    public CompletableFuture<ResolvedUserSessions> resolveUserSessions(UserRef user) {
        Validation.validateUserRef(user, "user");
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setResolveUserSessions(Client.ResolveUserSessionsRequest.newBuilder()
                    .setRequestId(requestId)
                    .setUser(ProtoAdapters.toProto(user))
                    .build())
                .build(),
            value -> requireType(value, ResolvedUserSessions.class, "missing sessions in resolve_user_sessions_response")
        );
    }

    public CompletableFuture<OperationsStatus> operationsStatus() {
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setOperationsStatus(Client.OperationsStatusRequest.newBuilder().setRequestId(requestId).build())
                .build(),
            value -> requireType(value, OperationsStatus.class, "missing status in operations_status_response")
        );
    }

    public CompletableFuture<String> metrics() {
        return rpc(
            requestId -> Client.ClientEnvelope.newBuilder()
                .setMetrics(Client.MetricsRequest.newBuilder().setRequestId(requestId).build())
                .build(),
            value -> requireType(value, String.class, "missing text in metrics_response")
        );
    }

    private void runLoop() {
        Duration delay = config.initialReconnectDelay();
        while (!closed) {
            Attempt attempt = new Attempt();
            synchronized (stateLock) {
                if (closed) {
                    break;
                }
                activeAttempt = attempt;
            }
            Throwable err = null;
            try {
                connectAttempt(attempt);
                delay = config.initialReconnectDelay();
                schedulePing();
                err = attempt.closeFuture.join();
                if (err == null) {
                    err = disconnectedError();
                }
            } catch (CompletionException e) {
                err = unwrap(e);
            } catch (Throwable t) {
                err = unwrap(t);
            } finally {
                cancelPingTask();
                endAttempt(attempt, err == null ? disconnectedError() : err);
                synchronized (stateLock) {
                    if (activeAttempt == attempt) {
                        activeAttempt = null;
                        authenticated = false;
                        loginInfo = null;
                    }
                }
                if (err != null) {
                    Throwable failure = err;
                    notifyListener(() -> listener.onDisconnect(failure));
                }
            }

            if (closed) {
                signalFirstConnectFailureIfNeeded(closedError());
                return;
            }
            if (!shouldRetry(err)) {
                signalFirstConnectFailureIfNeeded(err);
                return;
            }
            Throwable failure = err;
            notifyListener(() -> listener.onError(failure));
            // Exponential backoff is applied only after a fully failed attempt; a successful login
            // resets the delay so a later transient blip does not inherit a stale long sleep.
            sleep(delay);
            delay = delay.multipliedBy(2);
            if (delay.compareTo(config.maxReconnectDelay()) > 0) {
                delay = config.maxReconnectDelay();
            }
        }
    }

    private void connectAttempt(Attempt attempt) throws InterruptedException {
        // Seen cursors are snapshotted before dialing so the login frame represents a stable
        // replay watermark even if new messages arrive while the socket is coming up.
        cursorLock.lockInterruptibly();
        try {
            if (closed || attempt.ended.get()) throw closedError();
            attempt.seen = new ArrayList<>(cursorStore.loadSeenMessages());
        } finally {
            cursorLock.unlock();
        }
        RealtimeTransport transport = config.unixSocketPath() == null || config.unixSocketPath().isEmpty()
            ? new WebSocketTransport(httpClient, Validation.websocketUrl(config.baseUrl(), config.realtimeStream()))
            : new UnixSocketTransport(config.unixSocketPath(), config.realtimeStream(),
                config.unixMaxFrameBytes(), config.requestTimeout(), scheduler);
        // 发布与退役在同一把锁内；close 即使发生在创建 transport 前后，也不会漏掉资源。
        synchronized (stateLock) {
            attempt.socket = transport;
            if (closed || attempt.ended.get()) {
                transport.close();
                throw closedError();
            }
        }
        ScheduledFuture<?> deadline = scheduler.schedule(() -> {
            synchronized (stateLock) {
                if (attempt.loginFuture.isDone()) {
                    return;
                }
                // 与登录发布互斥，期限一旦胜出，晚到的 login_response 不得恢复认证状态。
                endAttempt(attempt, new TimeoutException("transport connect/login timed out"));
            }
        },
            config.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
        try {
            transport.start(new AttemptListener(attempt));
            attempt.loginFuture.join();
        } finally {
            deadline.cancel(false);
        }
    }

    private void schedulePing() {
        cancelPingTask();
        pingTask = scheduler.scheduleAtFixedRate(() -> ping().whenComplete((ignored, err) -> {
            Throwable actual = unwrap(err);
            if (actual != null && !isClosedLike(actual) && !isDisconnectedLike(actual)) {
                notifyListener(() -> listener.onError(actual));
            }
        }), config.pingInterval().toMillis(), config.pingInterval().toMillis(), TimeUnit.MILLISECONDS);
    }

    private void cancelPingTask() {
        ScheduledFuture<?> task = pingTask;
        pingTask = null;
        if (task != null) {
            task.cancel(false);
        }
    }

    private boolean shouldRetry(Throwable err) {
        if (closed || stopReconnect || !config.reconnect()) {
            return false;
        }
        // Authentication and wire-epoch failures are terminal for the current client instance;
        // retrying cannot change either the credentials or the SDK's compiled protocol schema.
        return !(err instanceof ServerError serverError && serverError.unauthorized()) && !isClosedLike(err);
    }

    private <T> CompletableFuture<T> rpc(Function<Long, Client.ClientEnvelope> build, Function<Object, T> mapper) {
        Attempt attempt = activeAttempt;
        if (closed || attempt == null || !authenticated || attempt.ended.get()) {
            return CompletableFuture.failedFuture(closed ? closedError() : notConnectedError());
        }
        long id = nextRequestId();
        CompletableFuture<Object> raw = new CompletableFuture<>();
        CompletableFuture<T> result = raw.thenApply(mapper);
        // 注册与退役原子化，不能在断线清空 map 后漏进一个永远无人响应的请求。
        synchronized (stateLock) {
            if (closed || activeAttempt != attempt || attempt.ended.get() || !authenticated) {
                return CompletableFuture.failedFuture(closed ? closedError() : notConnectedError());
            }
            attempt.pending.put(id, raw);
        }
        java.util.concurrent.atomic.AtomicReference<CompletableFuture<Void>> sending =
            new java.util.concurrent.atomic.AtomicReference<>();
        // pending 也会因成功响应而移除。只能用显式取消/超时标记决定是否中断尚未
        // 完成的物理写入，否则快速响应会被误认为取消并关闭正常连接。
        AtomicBoolean abortWrite = new AtomicBoolean();
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) {
                abortWrite.set(true);
                attempt.pending.remove(id, raw);
                finish(raw, null, new java.util.concurrent.CancellationException("request cancelled"));
                CompletableFuture<Void> write = sending.get();
                if (write != null) {
                    write.cancel(true);
                }
            }
        });
        ScheduledFuture<?> timeout;
        try {
            timeout = scheduler.schedule(() -> {
                CompletableFuture<Object> removed = attempt.pending.remove(id);
                if (removed != null) {
                    abortWrite.set(true);
                    CompletableFuture<Void> write = sending.get();
                    if (write != null && !write.isDone()) {
                        endAttempt(attempt, new TimeoutException("transport write/request timed out"));
                    }
                    finish(removed, null, new TimeoutException("request timed out"));
                }
            }, config.requestTimeout().toNanos(), TimeUnit.NANOSECONDS);
        } catch (java.util.concurrent.RejectedExecutionException error) {
            attempt.pending.remove(id, raw);
            finish(raw, null, closed ? closedError() : error);
            return result;
        }

        raw.whenComplete((ignored, err) -> timeout.cancel(false));
        // Register before sending so a very fast server response cannot win the race and be
        // dropped as "unknown request". If sendEnvelope fails, we remove the future immediately.
        try {
            CompletableFuture<Void> write = sendEnvelope(attempt, build.apply(id));
            sending.set(write);
            write.whenComplete((ignored, error) -> {
                if (error != null) {
                    failPending(attempt, id, unwrap(error));
                }
            });
            if (abortWrite.get()) {
                write.cancel(true);
            }
        } catch (Throwable error) {
            attempt.pending.remove(id);
            finish(raw, null, error);
        }
        return result;
    }

    private CompletableFuture<Void> sendEnvelope(Attempt attempt, Client.ClientEnvelope envelope) {
        if (closed) {
            throw closedError();
        }
        if (!authenticated || attempt == null || activeAttempt != attempt || attempt.ended.get()) {
            throw notConnectedError();
        }
        byte[] payload = envelope.toByteArray();
        return attempt.socket.send(payload);
    }

    private void completePending(Attempt attempt, long requestId, Object value) {
        CompletableFuture<Object> future = attempt.pending.remove(requestId);
        if (future != null) {
            finish(future, value, null);
        }
    }

    private void failPending(Attempt attempt, long requestId, Throwable error) {
        CompletableFuture<Object> future = attempt.pending.remove(requestId);
        if (future != null) {
            finish(future, null, error);
        }
    }

    private void endAttempt(Attempt attempt, Throwable error) {
        synchronized (stateLock) {
            if (!attempt.ended.compareAndSet(false, true)) {
                return;
            }
            if (activeAttempt == attempt) {
                authenticated = false;
                loginInfo = null;
            }
        }
        // 先移除本代 pending 并确定其终止原因，再关闭传输。服务端可能已收到完整请求并
        // 返回 unauthorized，而本地 writer future 尚未完成；close 会使它以 IOException
        // 失败，其回调不得抢先移除 pending、覆盖已知的服务端 code/request_id。
        // finish 仍异步执行用户 continuation；退役标记已阻止新请求注册到本代。
        attempt.pending.forEach((id, future) -> {
            if (attempt.pending.remove(id, future)) {
                finish(future, null, error);
            }
        });
        if (attempt.socket != null) {
            attempt.socket.close();
        }
        // 关闭传输后才唤醒 manager，确保 RPC continuation 中的显式 connect 等待旧代
        // 完成资源退役；这里不等待任何用户 continuation，也不新增跨线程锁依赖。
        attempt.loginFuture.completeExceptionally(error);
        attempt.closeFuture.complete(error);
        attempt.events.shutdownNow();
    }

    private static <T> void finish(CompletableFuture<T> future, T value, Throwable error) {
        // CompletableFuture 的同步 continuation 可执行任意用户代码，不能占住 reader、
        // 生命周期锁或唯一的超时调度线程。每次完成独立执行，支持 continuation 内嵌套 RPC。
        Thread.startVirtualThread(() -> {
            if (error == null) {
                future.complete(value);
            } else {
                future.completeExceptionally(error);
            }
        });
    }

    private void notifyListener(Runnable callback) {
        Thread.startVirtualThread(() -> {
            try {
                callback.run();
            } catch (Throwable ignored) {
                // 用户异常不能打断传输和资源释放。
            }
        });
    }

    private long nextRequestId() {
        while (true) {
            long next = requestId.incrementAndGet();
            if (next != 0) {
                return next;
            }
            // uint64 全位模式合法；只跳过无结果 raw 帧使用的 0。
        }
    }

    private void clearReconnectToken() {
        reconnectToken = "";
        reconnectTokenExpiresAtUnix = 0;
    }

    private boolean persistMessage(Attempt attempt, Message message) {
        cursorLock.lock();
        try {
            if (closed || attempt.ended.get() || activeAttempt != attempt) return false;
            // 先正文后游标。同步用户存储不能被 SDK 强制撤销；若期间退役，跳过尚未开始
            // 的游标更新。下一代必须等本次访问退出后才重新加载 seen_messages。
            cursorStore.saveMessage(message);
            if (closed || attempt.ended.get() || activeAttempt != attempt) return false;
            cursorStore.saveCursor(message.cursor());
            return true;
        } finally {
            cursorLock.unlock();
        }
    }

    private void signalFirstConnectSuccess() {
        if (firstSignal.compareAndSet(false, true)) {
            finish(firstConnect, null, null);
        }
    }

    private void signalFirstConnectFailureIfNeeded(Throwable error) {
        if (firstSignal.compareAndSet(false, true)) {
            finish(firstConnect, null, error);
        }
    }

    private void sleep(Duration delay) {
        try {
            Thread.sleep(delay.toMillis());
        } catch (InterruptedException ignored) {
            Thread.currentThread().interrupt();
        }
    }

    private static Config normalize(Config config) {
        if (config == null) {
            throw new IllegalArgumentException("config is required");
        }
        Validation.validateBaseUrl(config.baseUrl());
        if (config.credentials() == null) {
            throw new IllegalArgumentException("credentials are required");
        }
        config.credentials().password().validate();
        return new Config(
            config.baseUrl(),
            config.credentials(),
            config.cursorStore() == null ? new MemoryCursorStore() : config.cursorStore(),
            config.listener() == null ? new NopClientListener() : config.listener(),
            config.httpClient() == null ? new OkHttpClient() : config.httpClient(),
            config.reconnect(),
            safeDuration(config.initialReconnectDelay(), Duration.ofSeconds(1)),
            safeDuration(config.maxReconnectDelay(), Duration.ofSeconds(30)),
            safeDuration(config.pingInterval(), Duration.ofSeconds(30)),
            safeDuration(config.requestTimeout(), Duration.ofSeconds(10)),
            config.ackMessages(),
            config.transientOnly(),
            config.realtimeStream(),
            config.unixSocketPath(),
            config.unixMaxFrameBytes()
        );
    }

    private static Duration safeDuration(Duration input, Duration fallback) {
        return input == null || input.isZero() || input.isNegative() ? fallback : input;
    }

    private static ListUsersFilter normalizeListUsersFilter(ListUsersFilter filter) {
        return filter == null ? ListUsersFilter.empty() : filter;
    }

    private static String normalizeOptionalQueryValue(String value) {
        if (value == null) {
            return null;
        }
        String normalized = value.trim();
        return normalized.isEmpty() ? null : normalized;
    }

    private static <T> T requireType(Object value, Class<T> type, String message) {
        if (!type.isInstance(value)) {
            throw new ProtocolError(message);
        }
        return type.cast(value);
    }

    private static IllegalStateException closedError() {
        return new IllegalStateException(CLOSED_MESSAGE);
    }

    private static IllegalStateException notConnectedError() {
        return new IllegalStateException(NOT_CONNECTED_MESSAGE);
    }

    private static IllegalStateException disconnectedError() {
        return new IllegalStateException(DISCONNECTED_MESSAGE);
    }

    private static boolean isClosedLike(Throwable error) {
        return error instanceof IllegalStateException state && CLOSED_MESSAGE.equals(state.getMessage());
    }

    private static boolean isDisconnectedLike(Throwable error) {
        if (error instanceof IllegalStateException state) {
            return NOT_CONNECTED_MESSAGE.equals(state.getMessage()) || DISCONNECTED_MESSAGE.equals(state.getMessage());
        }
        return false;
    }

    private static Throwable unwrap(Throwable error) {
        if (error == null) {
            return null;
        }
        if (error instanceof CompletionException completion && completion.getCause() != null) {
            return unwrap(completion.getCause());
        }
        return error;
    }

    private final class AttemptListener implements RealtimeTransport.Listener {
        private final Attempt attempt;

        private AttemptListener(Attempt attempt) {
            this.attempt = attempt;
        }

        @Override
        public void onOpen() {
            if (closed || activeAttempt != attempt || attempt.ended.get()) {
                return;
            }
            Client.ClientEnvelope.Builder envelope = Client.ClientEnvelope.newBuilder();
            Client.LoginRequest.Builder login = Client.LoginRequest.newBuilder()
                .setTransientOnly(config.transientOnly())
                .setProtocolVersion(CLIENT_PROTOCOL_VERSION);
            synchronized (stateLock) {
                if (!reconnectToken.isEmpty() && reconnectTokenExpiresAtUnix > java.time.Instant.now().getEpochSecond()) {
                    login.setReconnectToken(reconnectToken);
                } else {
                    // 到期时清缓存并仅发送密码；不同时发送两种凭据，也不在 unauthorized 后自动降级。
                    clearReconnectToken();
                    login.setPassword(config.credentials().password().wireValue());
                }
            }
            if (config.credentials().hasUserSelector()) {
                login.setUser(ProtoAdapters.toProto(config.credentials().user()));
            } else {
                login.setLoginName(config.credentials().loginName());
            }
            for (MessageCursor cursor : attempt.seen) {
                // Re-advertise the locally persisted replay watermark so the server can resume
                // after the latest durable cursor instead of replaying the whole mailbox.
                login.addSeenMessages(ProtoAdapters.toProto(cursor));
            }
            envelope.setLogin(login.build());
            byte[] payload = envelope.build().toByteArray();
            attempt.socket.send(payload).whenComplete((ignored, error) -> {
                if (error != null) {
                    endAttempt(attempt, unwrap(error));
                }
            });
        }

        @Override
        public void onMessage(byte[] bytes) {
            if (closed || activeAttempt != attempt || attempt.ended.get()) {
                return;
            }
            Client.ServerEnvelope env;
            try {
                env = Client.ServerEnvelope.parseFrom(bytes);
            } catch (Exception e) {
                endAttempt(attempt, new ProtocolError("invalid protobuf frame"));
                return;
            }
            if (!attempt.loginFuture.isDone()) {
                // The first successful server frame must complete the login handshake; only after
                // that point is it safe to route request/response traffic through pending RPCs.
                handleLoginEnvelope(env);
                return;
            }
            handleAuthedEnvelope(env);
        }

        @Override
        public void onFailure(Throwable error) {
            endAttempt(attempt, error);
        }

        private void handleLoginEnvelope(Client.ServerEnvelope env) {
            synchronized (stateLock) {
                if (closed || activeAttempt != attempt || attempt.ended.get()) {
                    return;
                }
                // 解析之后再次校验世代；旧帧既不能恢复登录态，也不能修改 stopReconnect。
                handleCurrentLoginEnvelope(env);
            }
        }

        private void handleCurrentLoginEnvelope(Client.ServerEnvelope env) {
            switch (env.getBodyCase()) {
                case LOGIN_RESPONSE -> {
                    String got = env.getLoginResponse().getProtocolVersion();
                    if (!CLIENT_PROTOCOL_VERSION.equals(got)) {
                        // Historical ClientEnvelope/ServerEnvelope tags were reused for different
                        // RPCs. A mismatched successful response therefore identifies a different
                        // wire epoch, not a transient server condition. Stop reconnecting and fail
                        // before publishing socket/auth/loginInfo or invoking onLogin; otherwise
                        // later frames could be decoded as unrelated operations.
                        ProtocolError error = new ProtocolError(
                            "unsupported login response protocol version: got=\"" + got
                                + "\" want=\"" + CLIENT_PROTOCOL_VERSION + "\""
                        );
                        stopReconnect = true;
                        endAttempt(attempt, error);
                        return;
                    }
                    LoginInfo info = ProtoAdapters.loginInfo(env.getLoginResponse());
                    synchronized (stateLock) {
                        if (closed || activeAttempt != attempt || attempt.ended.get()) {
                            return;
                        }
                        TurntfClient.this.authenticated = true;
                        TurntfClient.this.loginInfo = info;
                        reconnectToken = info.reconnectToken();
                        reconnectTokenExpiresAtUnix = info.reconnectTokenExpiresAtUnix();
                        attempt.loginFuture.complete(info);
                    }
                    // Publish authenticated state before completing loginFuture so any caller that
                    // resumes from connect() can send RPCs immediately on the winning socket.
                    signalFirstConnectSuccess();
                    event(() -> listener.onLogin(info));
                }
                case ERROR -> {
                    ServerError error = new ServerError(env.getError().getCode(), env.getError().getMessage(), env.getError().getRequestId());
                    // The version constant is compiled into the SDK, so neither an explicit server
                    // rejection nor a credential rejection can be repaired by automatic reconnect.
                    if (error.unauthorized() || "unsupported_protocol_version".equals(error.code())) {
                        stopReconnect = true;
                        clearReconnectToken();
                    }
                    endAttempt(attempt, error);
                }
                default -> {
                    ProtocolError error = new ProtocolError("expected login_response or error");
                    endAttempt(attempt, error);
                }
            }
        }

        private void event(Runnable callback) {
            try {
                attempt.events.execute(() -> {
                    if (!closed && activeAttempt == attempt && !attempt.ended.get()) {
                        try {
                            callback.run();
                        } catch (Throwable error) {
                            notifyListener(() -> listener.onError(error));
                        }
                    }
                });
            } catch (java.util.concurrent.RejectedExecutionException ignored) {
                // 连接退役后不再接纳旧世代通知。
            }
        }

        // 本类响应路由始终带上所属 attempt，旧 reader 无法完成新连接的 pending。
        private void completePending(long id, Object value) {
            TurntfClient.this.completePending(attempt, id, value);
        }

        private void failPending(long id, Throwable error) {
            TurntfClient.this.failPending(attempt, id, error);
        }

        private void handleAuthedEnvelope(Client.ServerEnvelope env) {
            try {
                switch (env.getBodyCase()) {
                    case MESSAGE_PUSHED -> {
                        Message message = ProtoAdapters.fromProto(env.getMessagePushed().getMessage());
                        if (!persistMessage(attempt, message)) return;
                        if (config.ackMessages()) {
                            try {
                                // Ack only after local persistence. Otherwise a crash between ack
                                // and saveCursor would tell the server not to replay a message the
                                // client no longer has.
                                sendEnvelope(attempt, Client.ClientEnvelope.newBuilder()
                                    .setAckMessage(Client.AckMessage.newBuilder().setCursor(ProtoAdapters.toProto(message.cursor())).build())
                                    .build()).whenComplete((unused, error) -> {
                                        if (error != null) {
                                            event(() -> listener.onError(unwrap(error)));
                                        }
                                    });
                            } catch (Throwable error) {
                                Throwable actual = unwrap(error);
                                if (actual != null && !isDisconnectedLike(actual) && !isClosedLike(actual)) {
                                    event(() -> listener.onError(actual));
                                }
                            }
                        }
                        event(() -> listener.onMessage(message));
                    }
                    case PACKET_PUSHED -> {
                        Packet packet = ProtoAdapters.fromProto(env.getPacketPushed().getPacket());
                        event(() -> {
                            if (relay == null || !relay.handlePacket(packet)) {
                                listener.onPacket(packet);
                            }
                        });
                    }
                    case STREAM_FRAME -> {
                        StreamFramePushed frame = ProtoAdapters.fromProto(env.getStreamFrame());
                        event(() -> listener.onStreamFrame(frame));
                    }
                    case STREAM_FRAME_RESULT -> completePending(env.getStreamFrameResult().getRequestId(),
                        new StreamFrameResult(env.getStreamFrameResult().getRequestId()));
                    case SEND_MESSAGE_RESPONSE -> {
                        long requestId = env.getSendMessageResponse().getRequestId();
                        switch (env.getSendMessageResponse().getBodyCase()) {
                            case MESSAGE -> {
                                Message message = ProtoAdapters.fromProto(env.getSendMessageResponse().getMessage());
                                // Persistent sends echo back the stored message, so record it with
                                // the same durability guarantees as push delivery. This keeps the
                                // local cursor store coherent for reconnect suppression.
                                if (!persistMessage(attempt, message)) return;
                                completePending(requestId, new SendMessageResult(message, env.getSendMessageResponse().getTraceId()));
                            }
                            case TRANSIENT_ACCEPTED -> completePending(requestId, new SendPacketResult(
                                ProtoAdapters.fromProto(env.getSendMessageResponse().getTransientAccepted()), env.getSendMessageResponse().getTraceId()));
                            default -> failPending(requestId, new ProtocolError("empty send_message_response"));
                        }
                    }
                    case PONG -> completePending(env.getPong().getRequestId(), Boolean.TRUE);
                    case CREATE_USER_RESPONSE -> completePending(env.getCreateUserResponse().getRequestId(), ProtoAdapters.fromProto(env.getCreateUserResponse().getUser()));
                    case GET_USER_RESPONSE -> completePending(env.getGetUserResponse().getRequestId(), ProtoAdapters.fromProto(env.getGetUserResponse().getUser()));
                    case UPDATE_USER_RESPONSE -> completePending(env.getUpdateUserResponse().getRequestId(), ProtoAdapters.fromProto(env.getUpdateUserResponse().getUser()));
                    case DELETE_USER_RESPONSE -> completePending(env.getDeleteUserResponse().getRequestId(), ProtoAdapters.deleteUserResult(env.getDeleteUserResponse()));
                    case LIST_USERS_RESPONSE -> completePending(env.getListUsersResponse().getRequestId(), ProtoAdapters.users(env.getListUsersResponse().getItemsList()));
                    case GET_USER_METADATA_RESPONSE -> completePending(env.getGetUserMetadataResponse().getRequestId(), ProtoAdapters.fromProto(env.getGetUserMetadataResponse().getMetadata()));
                    case UPSERT_USER_METADATA_RESPONSE -> completePending(env.getUpsertUserMetadataResponse().getRequestId(), ProtoAdapters.fromProto(env.getUpsertUserMetadataResponse().getMetadata()));
                    case DELETE_USER_METADATA_RESPONSE -> completePending(env.getDeleteUserMetadataResponse().getRequestId(), ProtoAdapters.fromProto(env.getDeleteUserMetadataResponse().getMetadata()));
                    case SCAN_USER_METADATA_RESPONSE -> completePending(env.getScanUserMetadataResponse().getRequestId(), ProtoAdapters.fromProto(env.getScanUserMetadataResponse()));
                    case LIST_MESSAGES_RESPONSE -> completePending(env.getListMessagesResponse().getRequestId(), ProtoAdapters.messages(env.getListMessagesResponse().getItemsList()));
                    case UPSERT_USER_ATTACHMENT_RESPONSE -> completePending(env.getUpsertUserAttachmentResponse().getRequestId(), ProtoAdapters.fromProto(env.getUpsertUserAttachmentResponse().getAttachment()));
                    case DELETE_USER_ATTACHMENT_RESPONSE -> completePending(env.getDeleteUserAttachmentResponse().getRequestId(), ProtoAdapters.fromProto(env.getDeleteUserAttachmentResponse().getAttachment()));
                    case LIST_USER_ATTACHMENTS_RESPONSE -> completePending(env.getListUserAttachmentsResponse().getRequestId(), ProtoAdapters.attachments(env.getListUserAttachmentsResponse().getItemsList()));
                    case LIST_EVENTS_RESPONSE -> completePending(env.getListEventsResponse().getRequestId(), ProtoAdapters.events(env.getListEventsResponse().getItemsList()));
                    case LIST_CLUSTER_NODES_RESPONSE -> completePending(env.getListClusterNodesResponse().getRequestId(), ProtoAdapters.clusterNodes(env.getListClusterNodesResponse().getItemsList()));
                    case LIST_NODE_LOGGED_IN_USERS_RESPONSE -> completePending(env.getListNodeLoggedInUsersResponse().getRequestId(), ProtoAdapters.loggedInUsers(env.getListNodeLoggedInUsersResponse().getItemsList()));
                    case RESOLVE_USER_SESSIONS_RESPONSE -> completePending(env.getResolveUserSessionsResponse().getRequestId(), ProtoAdapters.fromProto(env.getResolveUserSessionsResponse()));
                    case OPERATIONS_STATUS_RESPONSE -> completePending(env.getOperationsStatusResponse().getRequestId(), ProtoAdapters.fromProto(env.getOperationsStatusResponse().getStatus()));
                    case METRICS_RESPONSE -> completePending(env.getMetricsResponse().getRequestId(), env.getMetricsResponse().getText());
                    case ERROR -> {
                        ServerError error = new ServerError(env.getError().getCode(), env.getError().getMessage(), env.getError().getRequestId());
                        if (error.unauthorized()) {
                            synchronized (stateLock) {
                                if (activeAttempt != attempt || attempt.ended.get()) return;
                                stopReconnect = true;
                                clearReconnectToken();
                            }
                            endAttempt(attempt, error);
                            // 先退役再通知，onError 内显式 connect 也必须看到未认证状态。
                            notifyListener(() -> listener.onError(error));
                            return;
                        }
                        if (env.getError().getRequestId() != 0) {
                            failPending(env.getError().getRequestId(), error);
                        } else {
                            event(() -> listener.onError(error));
                        }
                    }
                    case LOGIN_RESPONSE -> event(() -> listener.onError(new ProtocolError("unexpected login_response after authentication")));
                    case BODY_NOT_SET -> event(() -> listener.onError(new ProtocolError("unsupported server envelope")));
                }
            } catch (Throwable error) {
                event(() -> listener.onError(unwrap(error)));
            }
        }
    }

    private static final class Attempt {
        private final CompletableFuture<LoginInfo> loginFuture = new CompletableFuture<>();
        private final CompletableFuture<Throwable> closeFuture = new CompletableFuture<>();
        private final AtomicBoolean ended = new AtomicBoolean();
        private final ConcurrentMap<Long, CompletableFuture<Object>> pending = new ConcurrentHashMap<>();
        private final ExecutorService events = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().name("turntf-events").factory());
        private List<MessageCursor> seen = List.of();
        private volatile RealtimeTransport socket;
    }

    private static final class NamedThreadFactory implements ThreadFactory {
        private final String name;

        private NamedThreadFactory(String name) {
            this.name = name;
        }

        @Override
        public Thread newThread(Runnable r) {
            Thread thread = Executors.defaultThreadFactory().newThread(r);
            thread.setName(name);
            thread.setDaemon(true);
            return thread;
        }
    }
}
