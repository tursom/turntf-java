package io.github.tursom.turntf.java;

import com.google.protobuf.ByteString;
import io.github.tursom.turntf.java.internal.ProtoAdapters;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import notifier.client.v1.Client;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.Dispatcher;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** 所有 wire 断言在测试线程执行；后台仅记录帧，避免 listener 异常被吞掉后误报通过。 */
@Timeout(20)
class FeatureSyncTest {
    private static final UserRef USER = new UserRef(4096, 1025);
    private static final SessionRef SESSION = new SessionRef(4096, "opaque-session");
    private static final Credentials CREDS = new Credentials("alice.login", PasswordInput.hashed("$2a$10$abcdefghijklmnopqrstuu0123456789012345678901234567890"));

    @Test
    void reconnectRotatesExpiresAndUnauthorizedRequiresExplicitPasswordConnect() throws Exception {
        try (Fixture f = new Fixture(true, Duration.ofSeconds(2))) {
            CompletableFuture<Void> connected = f.client.connect();
            Wire first = f.next();
            assertEquals(Client.ClientEnvelope.BodyCase.LOGIN, first.env.getBodyCase());
            assertEquals(CREDS.password().wireValue(), first.env.getLogin().getPassword());
            assertEquals("alice.login", first.env.getLogin().getLoginName());
            assertEquals("", first.env.getLogin().getReconnectToken());
            first.send(login("token-1", Instant.now().getEpochSecond() + 300));
            connected.get(2, TimeUnit.SECONDS);
            assertEquals("token-1", f.client.currentLogin().orElseThrow().reconnectToken());
            assertFalse(f.client.currentLogin().orElseThrow().toString().contains("token-1"));
            first.socket.close(1000, "reconnect");
            Wire second = f.next();
            assertEquals("token-1", second.env.getLogin().getReconnectToken());
            assertEquals("", second.env.getLogin().getPassword());
            second.send(login("token-2", Instant.now().getEpochSecond() + 300));
            // 用 RPC 屏障确认新登录已发布，再断开，避免把握手中的关闭误当成功轮换。
            f.pingRoundTrip();
            assertEquals("token-2", f.client.currentLogin().orElseThrow().reconnectToken());
            second.socket.close(1000, "reconnect");
            Wire third = f.next();
            assertEquals("token-2", third.env.getLogin().getReconnectToken());
            third.send(error(0, "unauthorized"));
            assertNull(f.messages.poll(250, TimeUnit.MILLISECONDS), "unauthorized 后不能自动发密码登录");
            CompletableFuture<Void> explicit = f.client.connect();
            Wire fourth = f.next();
            assertEquals("", fourth.env.getLogin().getReconnectToken());
            assertEquals(CREDS.password().wireValue(), fourth.env.getLogin().getPassword());
            fourth.send(login("already-expired", Instant.now().getEpochSecond() - 1));
            explicit.get(2, TimeUnit.SECONDS);
            fourth.socket.close(1000, "reconnect");
            Wire fifth = f.next();
            assertEquals("", fifth.env.getLogin().getReconnectToken());
            assertEquals(CREDS.password().wireValue(), fifth.env.getLogin().getPassword());
            fifth.send(login("token-5", Instant.now().getEpochSecond() + 300));
            f.pingRoundTrip();
            assertEquals("http-bearer", f.client.http().loginWithPassword("alice.login", CREDS.password()));
            assertEquals("token-5", f.client.currentLogin().orElseThrow().reconnectToken());
        }
    }

    @Test
    void authenticatedUnauthorizedClearsCacheAndFailsPending() throws Exception {
        try (Fixture f = new Fixture(true, Duration.ofSeconds(2))) {
            f.connect();
            CompletableFuture<StreamFrameResult> pending = f.client.sendStreamFrame(frame(StreamFrameKind.DATA));
            Wire request = f.next();
            request.send(error(request.env.getStreamFrame().getRequestId(), "unauthorized"));
            assertInstanceOf(ServerError.class, assertThrows(ExecutionException.class,
                () -> pending.get(2, TimeUnit.SECONDS)).getCause());
            assertTrue(f.client.currentLogin().isEmpty());
            assertNull(f.messages.poll(150, TimeUnit.MILLISECONDS));
            CompletableFuture<Void> explicit = f.client.connect();
            Wire login = f.next();
            assertEquals("", login.env.getLogin().getReconnectToken());
            assertFalse(login.env.getLogin().getPassword().isEmpty());
            login.send(login("new-token", Instant.now().getEpochSecond() + 300));
            explicit.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void streamUsesDedicatedFramesAllKindsAndFullUint64WithoutPacketOrCursor() throws Exception {
        try (Fixture f = new Fixture(false, Duration.ofSeconds(2))) {
            f.connect();
            var field = TurntfClient.class.getDeclaredField("requestId");
            field.setAccessible(true);
            ((AtomicLong) field.get(f.client)).set(Long.MAX_VALUE);
            for (StreamFrameKind kind : StreamFrameKind.values()) {
                CompletableFuture<StreamFrameResult> tracked = f.client.sendStreamFrame(frame(kind));
                Wire sent = f.next();
                assertEquals(Client.ClientEnvelope.BodyCase.STREAM_FRAME, sent.env.getBodyCase());
                Client.StreamFrameRequest wire = sent.env.getStreamFrame();
                assertNotEquals(0, wire.getRequestId());
                assertTrue(wire.getRequestId() < 0, "uint64 高半区 ID 应保留");
                assertEquals(kind.ordinal() + 1, wire.getKind());
                assertEquals(-1L, wire.getEpoch());
                assertEquals(Long.MIN_VALUE, wire.getOffset());
                assertEquals(-2L, wire.getWindow());
                assertEquals(16, wire.getStreamId().size());
                assertEquals("opaque-session", wire.getTargetSession().getSessionId());
                sent.send(Client.ServerEnvelope.newBuilder().setStreamFrameResult(
                    Client.StreamFrameResult.newBuilder().setRequestId(wire.getRequestId())).build());
                assertEquals(wire.getRequestId(), tracked.get(2, TimeUnit.SECONDS).requestId());
            }
            ((AtomicLong) field.get(f.client)).set(-1);
            CompletableFuture<StreamFrameResult> wraps = f.client.sendStreamFrame(frame(StreamFrameKind.ACK));
            Wire afterWrap = f.next();
            assertEquals(1, afterWrap.env.getStreamFrame().getRequestId());
            afterWrap.send(error(1, "not_found"));
            assertEquals("not_found", ((ServerError) assertThrows(ExecutionException.class,
                () -> wraps.get(2, TimeUnit.SECONDS)).getCause()).code());

            f.client.sendStreamFrameRaw(frame(StreamFrameKind.OPEN)).get(2, TimeUnit.SECONDS);
            Wire raw = f.next();
            assertEquals(0, raw.env.getStreamFrame().getRequestId());
            assertTrue(pending(f.client).isEmpty());
            raw.send(Client.ServerEnvelope.newBuilder().setStreamFrame(Client.StreamFramePushed.newBuilder()
                .setSender(ProtoAdapters.toProto(USER)).setRecipient(ProtoAdapters.toProto(USER))
                .setSourceSession(ProtoAdapters.toProto(SESSION)).setStreamId(ByteString.copyFrom(new byte[16]))
                .setKind(4).setEpoch(-1).setOffset(Long.MIN_VALUE).setWindow(-2)
                .setPayload(ByteString.copyFromUtf8("stream"))).build());
            StreamFramePushed pushed = f.streams.poll(2, TimeUnit.SECONDS);
            assertNotNull(pushed);
            assertEquals(-1, pushed.epoch());
            assertEquals(Long.MIN_VALUE, pushed.offset());
            assertEquals(-2, pushed.window());
            assertEquals(StreamFrameKind.DATA, pushed.kind());
            assertEquals(SESSION, pushed.sourceSession());
            assertNull(f.packets.poll());
            assertTrue(f.store.loadSeenMessages().isEmpty());
            assertNull(f.messages.poll(100, TimeUnit.MILLISECONDS), "Stream 不发送 AckMessage");
            raw.send(error(0, "invalid_request"));
            assertInstanceOf(ServerError.class, f.errors.poll(2, TimeUnit.SECONDS));
            f.pingRoundTrip();
        }
    }

    @Test
    void streamTimeoutCancellationAndDisconnectRemovePendingAndNeverReplay() throws Exception {
        for (String action : List.of("timeout", "cancel", "disconnect")) {
            try (Fixture f = new Fixture(true, Duration.ofMillis(500))) {
                f.connect();
                CompletableFuture<StreamFrameResult> future = f.client.sendStreamFrame(frame(StreamFrameKind.DATA));
                Wire sent = f.next();
                long id = sent.env.getStreamFrame().getRequestId();
                if (action.equals("cancel")) assertTrue(future.cancel(true));
                if (action.equals("disconnect")) sent.socket.close(1000, "reconnect");
                if (action.equals("timeout")) {
                    assertInstanceOf(TimeoutException.class, assertThrows(ExecutionException.class,
                        () -> future.get(2, TimeUnit.SECONDS)).getCause());
                } else if (action.equals("disconnect")) {
                    assertThrows(ExecutionException.class, () -> future.get(2, TimeUnit.SECONDS));
                }
                if (action.equals("disconnect")) {
                    Wire reconnect = f.next();
                    assertEquals(Client.ClientEnvelope.BodyCase.LOGIN, reconnect.env.getBodyCase());
                    reconnect.send(login("rotated", Instant.now().getEpochSecond() + 300));
                } else {
                    assertTrue(pending(f.client).isEmpty());
                    sent.send(Client.ServerEnvelope.newBuilder().setStreamFrameResult(
                        Client.StreamFrameResult.newBuilder().setRequestId(id)).build());
                }
                f.pingRoundTrip();
                assertTrue(pending(f.client).isEmpty());
                assertNull(f.messages.poll(100, TimeUnit.MILLISECONDS));
                if (action.equals("cancel")) assertTrue(future.isCancelled());
            }
        }
    }

    @Test
    void streamValidationRunsAtSendBoundaryAndCopiesArrays() throws Exception {
        try (Fixture f = new Fixture(false, Duration.ofSeconds(2))) {
            f.connect();
            for (SessionRef invalid : new SessionRef[]{null, new SessionRef(0, ""), new SessionRef(-1, "s"),
                new SessionRef(1, "  \t"), new SessionRef(0, "s")}) {
                StreamFrameRequest frame = new StreamFrameRequest(USER, invalid, new byte[16], StreamFrameKind.OPEN, 0, 0, 0, null);
                assertThrows(IllegalArgumentException.class, () -> f.client.sendStreamFrame(frame));
                assertThrows(IllegalArgumentException.class, () -> f.client.sendStreamFrameRaw(frame));
            }
            for (int length : new int[]{0, 15, 17}) {
                assertThrows(IllegalArgumentException.class, () -> f.client.sendStreamFrame(new StreamFrameRequest(
                    USER, SESSION, new byte[length], StreamFrameKind.OPEN, 0, 0, 0, null)));
            }
            assertThrows(IllegalArgumentException.class, () -> f.client.sendStreamFrame(new StreamFrameRequest(
                USER, SESSION, new byte[16], null, 0, 0, 0, null)));
            assertThrows(IllegalArgumentException.class, () -> f.client.sendStreamFrame(new StreamFrameRequest(
                new UserRef(1, 0), SESSION, new byte[16], StreamFrameKind.OPEN, 0, 0, 0, null)));
            assertThrows(IllegalArgumentException.class, () -> f.client.sendStreamFrame(new StreamFrameRequest(
                USER, SESSION, new byte[16], StreamFrameKind.DATA, 0, 0, 0, new byte[128 * 1024 + 1])));
            byte[] id = new byte[16];
            byte[] payload = new byte[128 * 1024];
            StreamFrameRequest immutable = new StreamFrameRequest(USER, SESSION, id, StreamFrameKind.DATA, 0, 0, 0, payload);
            id[0] = 1;
            payload[0] = 1;
            immutable.streamId()[0] = 2;
            immutable.payload()[0] = 2;
            f.client.sendStreamFrameRaw(immutable).get(2, TimeUnit.SECONDS);
            Wire max = f.next();
            assertEquals(0, max.env.getStreamFrame().getStreamId().byteAt(0));
            assertEquals(0, max.env.getStreamFrame().getPayload().byteAt(0));
            assertEquals(128 * 1024, max.env.getStreamFrame().getPayload().size());
        }
    }

    @Test
    void traceAndSyncKeepLegacyResultsAndPersistBeforeCompletion() throws Exception {
        try (Fixture f = new Fixture(false, Duration.ofSeconds(2))) {
            f.connect();
            for (MessageSyncMode mode : MessageSyncMode.values()) {
                CompletableFuture<SendMessageResult> future = f.client.sendMessageResult(new SendMessageInput(USER, new byte[]{1}, mode, true));
                Wire sent = f.next();
                assertTrue(sent.env.getSendMessage().getTraceRequested());
                assertEquals(mode.ordinal(), sent.env.getSendMessage().getSyncModeValue());
                sent.send(Client.ServerEnvelope.newBuilder().setSendMessageResponse(Client.SendMessageResponse.newBuilder()
                    .setRequestId(sent.env.getSendMessage().getRequestId()).setMessage(message(USER, mode.ordinal()))
                    .setTraceId("message-trace")).build());
                SendMessageResult result = future.get(2, TimeUnit.SECONDS);
                assertEquals("message-trace", result.traceId());
                assertTrue(f.store.loadSeenMessages().contains(result.message().cursor()));
            }
            CompletableFuture<Message> oldMessage = f.client.sendMessage(new SendMessageInput(USER, new byte[]{1}));
            Wire old = f.next();
            assertFalse(old.env.getSendMessage().getTraceRequested());
            old.send(Client.ServerEnvelope.newBuilder().setSendMessageResponse(Client.SendMessageResponse.newBuilder()
                .setRequestId(old.env.getSendMessage().getRequestId()).setMessage(message(USER, 9))).build());
            assertEquals(9, oldMessage.get(2, TimeUnit.SECONDS).seq());
            CompletableFuture<SendPacketResult> packet = f.client.sendPacketResult(new SendPacketInput(USER, new byte[]{1}, DeliveryMode.ROUTE_RETRY, SESSION, true));
            Wire transientWire = f.next();
            assertTrue(transientWire.env.getSendMessage().getTraceRequested());
            assertEquals(0, transientWire.env.getSendMessage().getSyncModeValue());
            transientWire.send(Client.ServerEnvelope.newBuilder().setSendMessageResponse(Client.SendMessageResponse.newBuilder()
                .setRequestId(transientWire.env.getSendMessage().getRequestId()).setTraceId("packet-trace")
                .setTransientAccepted(Client.TransientAccepted.newBuilder().setPacketId(-1))).build());
            SendPacketResult result = packet.get(2, TimeUnit.SECONDS);
            assertEquals(-1, result.accepted().packetId());
            assertEquals("packet-trace", result.traceId());
        }
    }

    @Test
    void sendResultCancellationPropagatesToOriginalPendingRequest() throws Exception {
        try (Fixture f = new Fixture(false, Duration.ofSeconds(2))) {
            f.connect();
            for (boolean packet : new boolean[]{false, true}) {
                CompletableFuture<?> future = packet
                    ? f.client.sendPacketResult(new SendPacketInput(USER, new byte[]{1}, DeliveryMode.BEST_EFFORT, null, true))
                    : f.client.sendMessageResult(new SendMessageInput(USER, new byte[]{1}, MessageSyncMode.NO_SYNC, true));
                Wire sent = f.next();
                assertTrue(future.cancel(true));
                assertTrue(pending(f.client).isEmpty());
                sent.send(error(sent.env.getSendMessage().getRequestId(), "not_found"));
                f.pingRoundTrip();
                assertTrue(future.isCancelled());
                assertTrue(pending(f.client).isEmpty());
            }
        }
    }

    @Test
    void uint64StatusAndErrorDiagnosticsKeepHighBits() {
        OperationsStatus status = ProtoAdapters.fromProto(Client.OperationsStatus.newBuilder()
            .addPeers(Client.PeerStatus.newBuilder().setSnapshotDigestsSentTotal(-1)
                .setSnapshotChunksReceivedTotal(Long.MIN_VALUE)
                .addOrigins(Client.PeerOriginStatus.newBuilder().setRemoteLastEventId(-2))).build());
        assertEquals(-1, status.peers().getFirst().snapshotDigestsSentTotal());
        assertEquals(Long.MIN_VALUE, status.peers().getFirst().snapshotChunksReceivedTotal());
        assertEquals(-2, status.peers().getFirst().origins().getFirst().remoteLastEventId());
        ServerError error = new ServerError("not_found", "missing", -1);
        assertEquals(-1, error.requestId());
        assertTrue(error.getMessage().contains("18446744073709551615"));
    }

    @Test
    void recipientCursorSeparatesSameNodeAndSequenceInStoreAckAndReconnect() throws Exception {
        try (Fixture f = new Fixture(true, Duration.ofSeconds(2))) {
            Wire connection = f.connect();
            UserRef channel = new UserRef(4096, 2048);
            for (UserRef recipient : List.of(USER, channel)) {
                connection.send(Client.ServerEnvelope.newBuilder().setMessagePushed(Client.MessagePushed.newBuilder()
                    .setMessage(message(recipient, 7))).build());
                Client.MessageCursor cursor = f.next().env.getAckMessage().getCursor();
                assertTrue(cursor.hasRecipient());
                assertEquals(recipient, ProtoAdapters.fromProto(cursor.getRecipient()));
            }
            List<MessageCursor> cursors = f.store.loadSeenMessages();
            assertEquals(2, cursors.size());
            assertNotEquals(cursors.get(0), cursors.get(1));
            assertEquals(USER, f.store.message(cursors.get(0)).recipient());
            assertEquals(channel, f.store.message(cursors.get(1)).recipient());
            f.store.saveCursor(new MessageCursor(4096, 6));
            connection.socket.close(1000, "reconnect");
            Wire reconnect = f.next();
            assertEquals(3, reconnect.env.getLogin().getSeenMessagesCount());
            assertEquals(USER, ProtoAdapters.fromProto(reconnect.env.getLogin().getSeenMessages(0).getRecipient()));
            assertEquals(channel, ProtoAdapters.fromProto(reconnect.env.getLogin().getSeenMessages(1).getRecipient()));
            assertFalse(reconnect.env.getLogin().getSeenMessages(2).hasRecipient());
            assertNull(ProtoAdapters.fromProto(reconnect.env.getLogin().getSeenMessages(2)).recipient());
        }
    }

    @Test
    void currentUserSelectorsAreOmittedAndInvalidPartialSelectorsFailLocally() throws Exception {
        try (Fixture f = new Fixture(false, Duration.ofSeconds(2))) {
            f.connect();
            List<java.util.function.Supplier<CompletableFuture<?>>> calls = List.of(
                () -> f.client.getUser(null), () -> f.client.getUser(new UserRef(0, 0)),
                () -> f.client.listMessages(null, 5), () -> f.client.getUserMetadata(null, "key"),
                () -> f.client.upsertUserMetadata(null, "key", new byte[]{1}),
                () -> f.client.deleteUserMetadata(null, "key"),
                () -> f.client.scanUserMetadata(null, "", "", 0),
                () -> f.client.upsertAttachment(null, USER, AttachmentType.CHANNEL_SUBSCRIPTION, null),
                () -> f.client.deleteAttachment(new UserRef(0, 0), USER, AttachmentType.USER_BLACKLIST),
                () -> f.client.listAttachments(null, null));
            for (var call : calls) {
                CompletableFuture<?> future = call.get();
                Wire sent = f.next();
                com.google.protobuf.Message request = (com.google.protobuf.Message) sent.env.getField(
                    sent.env.getDescriptorForType().findFieldByName(sent.env.getBodyCase().name().toLowerCase()));
                for (String name : List.of("owner", "user")) {
                    var selector = request.getDescriptorForType().findFieldByName(name);
                    if (selector != null) assertFalse(request.hasField(selector), "必须实际省略 " + name);
                }
                long id = (Long) request.getField(request.getDescriptorForType().findFieldByName("request_id"));
                sent.send(error(id, "forbidden"));
                assertInstanceOf(ServerError.class, assertThrows(ExecutionException.class,
                    () -> future.get(2, TimeUnit.SECONDS)).getCause());
            }
            assertThrows(IllegalArgumentException.class, () -> f.client.getUser(new UserRef(1, 0)));
            assertThrows(IllegalArgumentException.class, () -> f.client.listMessages(new UserRef(-1, 0), 1));
            assertThrows(IllegalArgumentException.class, () -> f.client.getUserMetadata(new UserRef(0, 1), "key"));
            assertThrows(IllegalArgumentException.class, () -> f.client.upsertAttachment(null, USER, AttachmentType.CHANNEL_MANAGER, null));
            assertThrows(IllegalArgumentException.class, () -> f.client.deleteAttachment(null, USER, AttachmentType.CHANNEL_WRITER));
            assertThrows(IllegalArgumentException.class, () -> f.client.listAttachments(null, AttachmentType.CHANNEL_MANAGER));
            f.pingRoundTrip();
        }
    }

    @Test
    void allManagementRpcRequestsAndSuccessfulResponseRoutesMatchCurrentSchema() throws Exception {
        try (Fixture f = new Fixture(false, Duration.ofSeconds(2))) {
            f.connect();
            record Rpc(String name, java.util.function.Supplier<CompletableFuture<?>> call) { }
            List<Rpc> rpcs = List.of(
                new Rpc("create_user", () -> f.client.createUser(new CreateUserRequest("test", null, null, "user"))),
                new Rpc("get_user", () -> f.client.getUser(USER)),
                new Rpc("update_user", () -> f.client.updateUser(USER, new UpdateUserRequest("new", null, null, null))),
                new Rpc("delete_user", () -> f.client.deleteUser(USER)),
                new Rpc("list_users", () -> f.client.listUsers()),
                new Rpc("list_messages", () -> f.client.listMessages(USER, 10)),
                new Rpc("upsert_user_attachment", () -> f.client.upsertAttachment(USER, USER, AttachmentType.USER_BLACKLIST, null)),
                new Rpc("delete_user_attachment", () -> f.client.deleteAttachment(USER, USER, AttachmentType.USER_BLACKLIST)),
                new Rpc("list_user_attachments", () -> f.client.listAttachments(USER, null)),
                new Rpc("list_events", () -> f.client.listEvents(0, 10)),
                new Rpc("operations_status", () -> f.client.operationsStatus()),
                new Rpc("metrics", () -> f.client.metrics()),
                new Rpc("list_cluster_nodes", () -> f.client.listClusterNodes()),
                new Rpc("list_node_logged_in_users", () -> f.client.listNodeLoggedInUsers(4096)),
                new Rpc("resolve_user_sessions", () -> f.client.resolveUserSessions(USER)),
                new Rpc("get_user_metadata", () -> f.client.getUserMetadata(USER, "key")),
                new Rpc("upsert_user_metadata", () -> f.client.upsertUserMetadata(USER, "key", new byte[]{1})),
                new Rpc("delete_user_metadata", () -> f.client.deleteUserMetadata(USER, "key")),
                new Rpc("scan_user_metadata", () -> f.client.scanUserMetadata(USER, "", "", 0)));
            var covered = new java.util.HashSet<>(List.of("login", "ack_message", "ping", "send_message", "stream_frame"));
            for (Rpc rpc : rpcs) {
                CompletableFuture<?> future = rpc.call().get();
                Wire sent = f.next();
                var requestField = sent.env.getDescriptorForType().findFieldByName(rpc.name());
                assertNotNull(requestField);
                assertTrue(sent.env.hasField(requestField), rpc.name());
                com.google.protobuf.Message request = (com.google.protobuf.Message) sent.env.getField(requestField);
                long id = (Long) request.getField(request.getDescriptorForType().findFieldByName("request_id"));
                assertNotEquals(0, id);
                // 使用正式 descriptor 组装合法空结果，验证请求 ID 路由、空列表及公共结果转换。
                var responseField = Client.ServerEnvelope.getDescriptor().findFieldByName(rpc.name() + "_response");
                var response = com.google.protobuf.DynamicMessage.newBuilder(responseField.getMessageType())
                    .setField(responseField.getMessageType().findFieldByName("request_id"), id).build();
                var envelope = com.google.protobuf.DynamicMessage.newBuilder(Client.ServerEnvelope.getDescriptor())
                    .setField(responseField, response).build();
                sent.send(Client.ServerEnvelope.parseFrom(envelope.toByteArray()));
                future.get(2, TimeUnit.SECONDS);
                covered.add(rpc.name());
            }
            assertEquals(24, covered.size());
            assertEquals(covered, Client.ClientEnvelope.getDescriptor().getFields().stream()
                .map(com.google.protobuf.Descriptors.FieldDescriptor::getName).collect(java.util.stream.Collectors.toSet()));
        }
    }

    private static java.util.Map<?, ?> pending(TurntfClient client) throws Exception {
        var attemptField = TurntfClient.class.getDeclaredField("activeAttempt");
        attemptField.setAccessible(true);
        Object attempt = attemptField.get(client);
        var pending = attempt.getClass().getDeclaredField("pending");
        pending.setAccessible(true);
        return (java.util.Map<?, ?>) pending.get(attempt);
    }

    private static StreamFrameRequest frame(StreamFrameKind kind) {
        return new StreamFrameRequest(USER, SESSION, new byte[16], kind, -1, Long.MIN_VALUE, -2, new byte[]{1, 2});
    }

    private static Client.Message message(UserRef recipient, long seq) {
        return Client.Message.newBuilder().setRecipient(ProtoAdapters.toProto(recipient)).setNodeId(4096).setSeq(seq)
            .setSender(ProtoAdapters.toProto(USER)).setBody(ByteString.copyFromUtf8("body")).build();
    }

    private static Client.ServerEnvelope login(String token, long expires) {
        return Client.ServerEnvelope.newBuilder().setLoginResponse(Client.LoginResponse.newBuilder()
            .setUser(Client.User.newBuilder().setNodeId(4096).setUserId(1025).setRole("user"))
            .setProtocolVersion("client-v1alpha5").setSessionRef(ProtoAdapters.toProto(SESSION))
            .setReconnectToken(token).setReconnectTokenExpiresAtUnix(expires)).build();
    }

    private static Client.ServerEnvelope error(long id, String code) {
        return Client.ServerEnvelope.newBuilder().setError(Client.Error.newBuilder().setRequestId(id).setCode(code).setMessage(code)).build();
    }

    private record Wire(WebSocket socket, Client.ClientEnvelope env) {
        void send(Client.ServerEnvelope response) { assertTrue(socket.send(okio.ByteString.of(response.toByteArray()))); }
    }

    private static final class Fixture implements AutoCloseable {
        final MockWebServer server = new MockWebServer();
        final BlockingQueue<Wire> messages = new LinkedBlockingQueue<>();
        final BlockingQueue<StreamFramePushed> streams = new LinkedBlockingQueue<>();
        final BlockingQueue<Packet> packets = new LinkedBlockingQueue<>();
        final BlockingQueue<Throwable> errors = new LinkedBlockingQueue<>();
        final MemoryCursorStore store = new MemoryCursorStore();
        final TurntfClient client;
        Fixture(boolean reconnect, Duration timeout) throws Exception {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    if (request.getPath().equals("/auth/login")) return new MockResponse().setBody("{\"token\":\"http-bearer\"}");
                    return new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                        @Override public void onMessage(WebSocket socket, okio.ByteString bytes) {
                            try { messages.add(new Wire(socket, Client.ClientEnvelope.parseFrom(bytes.toByteArray()))); }
                            catch (Exception error) { errors.add(error); }
                        }
                    });
                }
            });
            server.start();
            client = new TurntfClient(new Config(server.url("/").toString(), CREDS, store, new NopClientListener() {
                @Override public void onStreamFrame(StreamFramePushed frame) { streams.add(frame); }
                @Override public void onPacket(Packet packet) { packets.add(packet); }
                @Override public void onError(Throwable error) { errors.add(error); }
            }, null, reconnect, Duration.ofMillis(10), Duration.ofMillis(30), Duration.ofHours(1), timeout,
                true, false, false));
        }
        Wire next() throws InterruptedException {
            Wire wire = messages.poll(3, TimeUnit.SECONDS);
            assertNotNull(wire, "未收到预期客户端帧");
            return wire;
        }
        Wire connect() throws Exception {
            CompletableFuture<Void> future = client.connect();
            Wire wire = next();
            wire.send(login("initial", Instant.now().getEpochSecond() + 300));
            future.get(2, TimeUnit.SECONDS);
            return wire;
        }
        void pingRoundTrip() throws Exception {
            // 重连登录的发布是异步的；收到后续 onLogin 后调用 RPC 才有连接可用。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (client.currentLogin().isEmpty() && System.nanoTime() < deadline) Thread.yield();
            CompletableFuture<Void> ping = client.ping();
            Wire wire = next();
            assertEquals(Client.ClientEnvelope.BodyCase.PING, wire.env.getBodyCase());
            wire.send(Client.ServerEnvelope.newBuilder().setPong(Client.Pong.newBuilder().setRequestId(wire.env.getPing().getRequestId())).build());
            ping.get(2, TimeUnit.SECONDS);
        }
        @Override public void close() throws Exception { client.close(); server.close(); }
    }
}
