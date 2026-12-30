package io.github.tursom.turntf.java;

import com.google.protobuf.ByteString;
import java.io.EOFException;
import java.io.IOException;
import java.net.Socket;
import java.net.SocketAddress;
import java.net.SocketOption;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import notifier.client.v1.Client;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** 使用真实 JDK UNIX socket，所有服务端断言通过 future 回传，避免后台异常被吞掉。 */
@Timeout(20)
class UnixSocketClientTest {
    private static final Credentials CREDS = new Credentials(4096, 1025,
        PasswordInput.plain("unix-password"));

    @Test
    void udsReconnectTokenAndExplicitPasswordRecovery() throws Exception {
        try (Peer peer = new Peer()) {
            CountDownLatch rejected = new CountDownLatch(1);
            CompletableFuture<Void> first = peer.serve(socket -> {
                handshake(socket, 1);
                Client.LoginRequest login = readEnvelope(socket).getLogin();
                assertFalse(login.getPassword().isEmpty());
                assertTrue(login.getReconnectToken().isEmpty());
                write(socket, loginResponse().toBuilder().setLoginResponse(loginResponse().getLoginResponse().toBuilder()
                    .setReconnectToken("uds-token").setReconnectTokenExpiresAtUnix(java.time.Instant.now().getEpochSecond() + 300)).build());
                write(socket, pong(readEnvelope(socket).getPing().getRequestId()));
            });
            CompletableFuture<Void> second = peer.serve(socket -> {
                handshake(socket, 1);
                Client.LoginRequest login = readEnvelope(socket).getLogin();
                assertEquals("uds-token", login.getReconnectToken());
                assertEquals("", login.getPassword());
                write(socket, Client.ServerEnvelope.newBuilder().setError(Client.Error.newBuilder()
                    .setCode("unauthorized").setMessage("revoked")).build());
            });
            TurntfClient client = new TurntfClient(config(peer, null, new NopClientListener() {
                @Override public void onDisconnect(Throwable error) {
                    if (error instanceof ServerError serverError && serverError.unauthorized()) rejected.countDown();
                }
            }, false, true, Duration.ofSeconds(3), 1024 * 1024, "http://localhost:1"));
            try {
                client.connect().get(3, TimeUnit.SECONDS);
                client.ping().get(3, TimeUnit.SECONDS);
                first.get(3, TimeUnit.SECONDS);
                second.get(3, TimeUnit.SECONDS);
                assertTrue(rejected.await(3, TimeUnit.SECONDS));
                CompletableFuture<Void> third = peer.serve(socket -> {
                    handshake(socket, 1);
                    Client.LoginRequest login = readEnvelope(socket).getLogin();
                    assertEquals("", login.getReconnectToken());
                    assertFalse(login.getPassword().isEmpty());
                    write(socket, loginResponse());
                    write(socket, pong(readEnvelope(socket).getPing().getRequestId()));
                    try { readEnvelope(socket); } catch (EOFException expected) { }
                });
                client.connect().get(3, TimeUnit.SECONDS);
                client.ping().get(3, TimeUnit.SECONDS);
                client.close();
                third.get(3, TimeUnit.SECONDS);
            } finally { client.close(); }
        }
    }

    @Test
    void udsCarriesDedicatedRawTrackedStreamAndIndependentPush() throws Exception {
        try (Peer peer = new Peer()) {
            var pushed = new java.util.concurrent.LinkedBlockingQueue<StreamFramePushed>();
            var packets = new java.util.concurrent.LinkedBlockingQueue<Packet>();
            MemoryCursorStore store = new MemoryCursorStore();
            CompletableFuture<Void> serving = peer.serve(socket -> {
                handshake(socket, 2);
                readEnvelope(socket);
                write(socket, loginResponse());
                Client.StreamFrameRequest tracked = readEnvelope(socket).getStreamFrame();
                assertNotEquals(0, tracked.getRequestId());
                assertEquals(4, tracked.getKind());
                assertEquals(-1, tracked.getEpoch());
                assertEquals(Long.MIN_VALUE, tracked.getOffset());
                assertEquals(-2, tracked.getWindow());
                assertEquals(16, tracked.getStreamId().size());
                assertEquals("target", tracked.getTargetSession().getSessionId());
                write(socket, Client.ServerEnvelope.newBuilder().setStreamFrameResult(Client.StreamFrameResult.newBuilder()
                    .setRequestId(tracked.getRequestId())).build());
                write(socket, Client.ServerEnvelope.newBuilder().setStreamFrame(Client.StreamFramePushed.newBuilder()
                    .setSourceSession(tracked.getTargetSession()).setStreamId(tracked.getStreamId())
                    .setKind(5).setEpoch(-1).setOffset(Long.MIN_VALUE).setWindow(-2)).build());
                Client.ClientEnvelope raw = readEnvelope(socket);
                assertEquals(Client.ClientEnvelope.BodyCase.STREAM_FRAME, raw.getBodyCase());
                assertEquals(0, raw.getStreamFrame().getRequestId());
                Client.ClientEnvelope ping = readEnvelope(socket);
                assertEquals(Client.ClientEnvelope.BodyCase.PING, ping.getBodyCase());
                write(socket, pong(ping.getPing().getRequestId()));
                try { readEnvelope(socket); } catch (EOFException expected) { }
            });
            TurntfClient client = new TurntfClient(config(peer, store, new NopClientListener() {
                @Override public void onStreamFrame(StreamFramePushed frame) { pushed.add(frame); }
                @Override public void onPacket(Packet packet) { packets.add(packet); }
            }, true, false, Duration.ofSeconds(3), 1024 * 1024, "http://localhost:1"));
            try {
                client.connect().get(3, TimeUnit.SECONDS);
                StreamFrameRequest frame = new StreamFrameRequest(new UserRef(4096, 1025), new SessionRef(4096, "target"),
                    new byte[16], StreamFrameKind.DATA, -1, Long.MIN_VALUE, -2, new byte[]{1});
                assertNotEquals(0, client.sendStreamFrame(frame).get(3, TimeUnit.SECONDS).requestId());
                StreamFramePushed ack = pushed.poll(3, TimeUnit.SECONDS);
                assertNotNull(ack);
                assertEquals(StreamFrameKind.ACK, ack.kind());
                assertEquals(-1, ack.epoch());
                assertEquals(Long.MIN_VALUE, ack.offset());
                assertTrue(packets.isEmpty());
                assertTrue(store.loadSeenMessages().isEmpty());
                client.sendStreamFrameRaw(frame).get(3, TimeUnit.SECONDS);
                client.ping().get(3, TimeUnit.SECONDS);
            } finally { client.close(); }
            serving.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void responseBeforeWriteFuturePublicationDoesNotCancelSuccessfulWrite() throws Exception {
        try (Peer peer = new Peer()) {
            CompletableFuture<Void> serving = peer.serve(socket -> {
                handshake(socket, 1);
                readEnvelope(socket);
                write(socket, loginResponse());
                while (true) {
                    try {
                        Client.ClientEnvelope env = readEnvelope(socket);
                        write(socket, pong(env.getPing().getRequestId()));
                    } catch (EOFException done) { return; }
                }
            });
            TurntfClient client = new TurntfClient(config(peer, null, null, false, false,
                Duration.ofSeconds(3), 1024, "http://localhost:1"));
            CompletableFuture<Void> delayedWrite = new CompletableFuture<>();
            try {
                client.connect().get(3, TimeUnit.SECONDS);
                // 控制的是本地完成通知时序，线上字节仍通过真实 UNIX socket。
                // reader 收到完整响应后，writer 可能还没来得及完成/发布 write future。
                Object attempt = field(client, "activeAttempt");
                var socketField = attempt.getClass().getDeclaredField("socket");
                socketField.setAccessible(true);
                RealtimeTransport delegate = (RealtimeTransport) socketField.get(attempt);
                socketField.set(attempt, new RealtimeTransport() {
                    private boolean first = true;
                    @Override public void start(Listener listener) { throw new AssertionError(); }
                    @Override public CompletableFuture<Void> send(byte[] payload) {
                        if (!first) return delegate.send(payload);
                        first = false;
                        try {
                            long id = Client.ClientEnvelope.parseFrom(payload).getPing().getRequestId();
                            @SuppressWarnings("unchecked")
                            var pending = (java.util.Map<Long, CompletableFuture<Object>>) field(attempt, "pending");
                            CompletableFuture<Object> response = pending.get(id);
                            delegate.send(payload).get(2, TimeUnit.SECONDS);
                            response.get(2, TimeUnit.SECONDS);
                            return delayedWrite;
                        } catch (Exception error) { return CompletableFuture.failedFuture(error); }
                    }
                    @Override public void close() { delegate.close(); }
                });
                delayedWrite.whenComplete((ignored, error) -> {
                    if (delayedWrite.isCancelled()) delegate.close();
                });
                client.ping().get(3, TimeUnit.SECONDS);
                assertFalse(delayedWrite.isCancelled(), "成功响应不能被当作请求取消");
                assertTrue(client.currentLogin().isPresent());
                client.ping().get(3, TimeUnit.SECONDS);
                delayedWrite.complete(null);
            } finally { client.close(); }
            serving.get(3, TimeUnit.SECONDS);
        }
    }

    private static Object field(Object target, String name) throws ReflectiveOperationException {
        var field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }

    @Test
    void unauthorizedSurvivesNativeWriterFailureBeforeCloseReturns() throws Exception {
        List<org.junit.jupiter.api.function.Executable> scenarios = new ArrayList<>();
        for (boolean realtime : new boolean[]{false, true}) {
            for (int round = 0; round < 3; round++) {
                scenarios.add(() -> nativeWriteUnauthorizedAndExplicitRecovery(realtime));
            }
        }
        assertAll("真实 UDS mode 1/2 各三次：保留服务端终止原因及连接世代隔离", scenarios);
    }

    private static void nativeWriteUnauthorizedAndExplicitRecovery(boolean realtime) throws Exception {
        try (Peer peer = new Peer()) {
            CompletableFuture<Long> siblingId = new CompletableFuture<>();
            CompletableFuture<Long> rejectedId = new CompletableFuture<>();
            CompletableFuture<Client.LoginRequest> recoveryLogin = new CompletableFuture<>();
            CountDownLatch reject = new CountDownLatch(1);
            CountDownLatch authenticate = new CountDownLatch(1);
            CompletableFuture<Void> first = peer.serve(socket -> {
                handshake(socket, realtime ? 2 : 1);
                readEnvelope(socket);
                write(socket, loginResponse().toBuilder().setLoginResponse(loginResponse().getLoginResponse().toBuilder()
                    .setReconnectToken("retired-token")
                    .setReconnectTokenExpiresAtUnix(java.time.Instant.now().getEpochSecond() + 300)).build());
                siblingId.complete(readEnvelope(socket).getPing().getRequestId());
                long id = readEnvelope(socket).getStreamFrame().getRequestId();
                rejectedId.complete(id);
                assertTrue(reject.await(3, TimeUnit.SECONDS));
                write(socket, Client.ServerEnvelope.newBuilder().setError(Client.Error.newBuilder()
                    .setRequestId(id).setCode("unauthorized").setMessage("tracked-frame-rejected")).build());
                assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
            });
            CompletableFuture<Void> second = peer.serve(socket -> {
                handshake(socket, realtime ? 2 : 1);
                recoveryLogin.complete(readEnvelope(socket).getLogin());
                assertTrue(authenticate.await(3, TimeUnit.SECONDS));
                write(socket, loginResponse());
                // 迟到的旧 ID 不能完成新代 tracked Stream；ping 作为 reader 已处理旧响应的屏障。
                long freshId = readEnvelope(socket).getStreamFrame().getRequestId();
                assertNotEquals(rejectedId.get(), freshId);
                write(socket, Client.ServerEnvelope.newBuilder().setStreamFrameResult(Client.StreamFrameResult.newBuilder()
                    .setRequestId(rejectedId.get())).build());
                write(socket, pong(readEnvelope(socket).getPing().getRequestId()));
                write(socket, Client.ServerEnvelope.newBuilder().setStreamFrameResult(Client.StreamFrameResult.newBuilder()
                    .setRequestId(freshId)).build());
                assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
            });
            var errors = new LinkedBlockingQueue<Throwable>();
            TurntfClient client = new TurntfClient(config(peer, null, new NopClientListener() {
                @Override public void onError(Throwable error) { errors.add(error); }
            }, realtime, true, Duration.ofSeconds(5), 1024, "http://localhost:1"));
            GatedWriteChannel gate = null;
            try {
                client.connect().get(3, TimeUnit.SECONDS);
                CompletableFuture<Void> sibling = client.ping();
                assertNotEquals(0, siblingId.get(3, TimeUnit.SECONDS));
                Object oldAttempt = field(client, "activeAttempt");
                UnixSocketTransport transport = (UnixSocketTransport) field(oldAttempt, "socket");
                var channelField = UnixSocketTransport.class.getDeclaredField("channel");
                channelField.setAccessible(true);
                gate = new GatedWriteChannel((SocketChannel) channelField.get(transport));
                channelField.set(transport, gate);
                StreamFrameRequest frame = new StreamFrameRequest(new UserRef(4096, 1025), new SessionRef(4096, "target"),
                    new byte[16], StreamFrameKind.DATA, 1, 0, 1024, new byte[]{1});
                CompletableFuture<StreamFrameResult> request = client.sendStreamFrame(frame);
                // RPC continuation 在关闭尚未返回时显式重连，并等待新认证；不能阻塞 reader 清理。
                CountDownLatch recoveryStarted = new CountDownLatch(1);
                CompletableFuture<Void> recovery = request.handle((value, error) -> {
                    CompletableFuture<Void> connecting = client.connect();
                    recoveryStarted.countDown();
                    return connecting;
                }).thenCompose(value -> value);
                assertTrue(gate.bytesWritten.await(3, TimeUnit.SECONDS));
                long id = rejectedId.get(3, TimeUnit.SECONDS);
                assertNotEquals(0, id);
                @SuppressWarnings("unchecked")
                Set<CompletableFuture<Void>> writes = (Set<CompletableFuture<Void>>) field(transport, "writes");
                assertEquals(1, writes.size());
                CompletableFuture<Void> writing = writes.iterator().next();
                assertFalse(writing.isDone(), "服务端已读完 tracked 帧，本地原生 writer 仍被闩锁挂起");
                CountDownLatch writerSettled = gate.writerSettled;
                writing.whenComplete((value, error) -> writerSettled.countDown());
                reject.countDown();
                assertTrue(gate.closing.await(3, TimeUnit.SECONDS));
                assertTrue(gate.writerFailedBeforeCloseReturned, "必须由原生 writer future 产生关闭错误");
                assertTrue(writing.isCompletedExceptionally());
                ServerError failure = assertInstanceOf(ServerError.class, assertThrows(ExecutionException.class,
                    () -> request.get(3, TimeUnit.SECONDS)).getCause());
                assertEquals("unauthorized", failure.code());
                assertEquals(id, failure.requestId());
                assertTrue(failure.getMessage().contains("tracked-frame-rejected"));
                assertSame(failure, assertThrows(ExecutionException.class,
                    () -> sibling.get(3, TimeUnit.SECONDS)).getCause(), "其他 pending 也须使用本代终止原因");
                assertTrue(((java.util.Map<?, ?>) field(oldAttempt, "pending")).isEmpty());
                assertTrue(client.currentLogin().isEmpty());
                assertTrue(recoveryStarted.await(3, TimeUnit.SECONDS));
                assertFalse(recovery.isDone(), "旧代 close 尚未返回时，显式 connect 必须等待旧 manager 退役");
                assertSame(oldAttempt, field(client, "activeAttempt"));
                gate.releaseClose.countDown();
                Client.LoginRequest login = recoveryLogin.get(3, TimeUnit.SECONDS);
                assertEquals("", login.getReconnectToken());
                assertEquals(CREDS.password().wireValue(), login.getPassword());
                assertFalse(recovery.isDone(), "显式 connect 仍须等待新代登录响应");
                assertSame(failure, errors.poll(3, TimeUnit.SECONDS));
                authenticate.countDown();
                recovery.get(3, TimeUnit.SECONDS);
                assertNotSame(oldAttempt, field(client, "activeAttempt"));
                RealtimeTransport.Listener oldListener = (RealtimeTransport.Listener) field(transport, "listener");
                oldListener.onFailure(new IOException("late retired writer failure"));
                CompletableFuture<StreamFrameResult> fresh = client.sendStreamFrame(frame);
                client.ping().get(3, TimeUnit.SECONDS);
                assertNotEquals(id, fresh.get(3, TimeUnit.SECONDS).requestId());
                assertTrue(client.currentLogin().isPresent());
                client.close();
                first.get(3, TimeUnit.SECONDS);
                second.get(3, TimeUnit.SECONDS);
            } finally {
                if (gate != null) {
                    gate.resumeWriter.countDown();
                    gate.releaseClose.countDown();
                }
                reject.countDown();
                authenticate.countDown();
                client.close();
            }
        }
    }

    /** 保留生产 transport/future；只用 channel 装饰器固定完整写入与 close 的调度窗口。 */
    private static final class GatedWriteChannel extends SocketChannel {
        private final SocketChannel delegate;
        private final AtomicBoolean once = new AtomicBoolean();
        private final CountDownLatch bytesWritten = new CountDownLatch(1);
        private final CountDownLatch resumeWriter = new CountDownLatch(1);
        private final CountDownLatch writerSettled = new CountDownLatch(1);
        private final CountDownLatch closing = new CountDownLatch(1);
        private final CountDownLatch releaseClose = new CountDownLatch(1);
        private volatile boolean writerFailedBeforeCloseReturned;

        private GatedWriteChannel(SocketChannel delegate) { super(delegate.provider()); this.delegate = delegate; }

        @Override public long write(ByteBuffer[] buffers, int offset, int length) throws IOException {
            long written = delegate.write(buffers, offset, length);
            if (!buffers[offset + length - 1].hasRemaining() && once.compareAndSet(false, true)) {
                bytesWritten.countDown();
                await(resumeWriter);
            }
            return written;
        }

        @Override protected void implCloseSelectableChannel() throws IOException {
            delegate.close();
            // 物理 channel 关闭后恢复生产 writer，让它读取 transport.terminal 并完成原生 future。
            // close 暂停只模拟线程抢占，不注入异常，也不替换/手动完成任何生产 future。
            resumeWriter.countDown();
            await(writerSettled);
            writerFailedBeforeCloseReturned = true;
            closing.countDown();
            await(releaseClose);
        }

        private static void await(CountDownLatch latch) throws IOException {
            try {
                if (!latch.await(3, TimeUnit.SECONDS)) throw new IOException("test channel gate timed out");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new IOException(error);
            }
        }

        @Override protected void implConfigureBlocking(boolean block) throws IOException { delegate.configureBlocking(block); }
        @Override public int write(ByteBuffer buffer) throws IOException { return delegate.write(buffer); }
        @Override public int read(ByteBuffer buffer) throws IOException { return delegate.read(buffer); }
        @Override public long read(ByteBuffer[] buffers, int offset, int length) throws IOException { return delegate.read(buffers, offset, length); }
        @Override public SocketChannel bind(SocketAddress address) throws IOException { delegate.bind(address); return this; }
        @Override public <T> SocketChannel setOption(SocketOption<T> option, T value) throws IOException { delegate.setOption(option, value); return this; }
        @Override public <T> T getOption(SocketOption<T> option) throws IOException { return delegate.getOption(option); }
        @Override public Set<SocketOption<?>> supportedOptions() { return delegate.supportedOptions(); }
        @Override public SocketChannel shutdownInput() throws IOException { delegate.shutdownInput(); return this; }
        @Override public SocketChannel shutdownOutput() throws IOException { delegate.shutdownOutput(); return this; }
        @Override public Socket socket() { return delegate.socket(); }
        @Override public boolean isConnected() { return delegate.isConnected(); }
        @Override public boolean isConnectionPending() { return delegate.isConnectionPending(); }
        @Override public boolean connect(SocketAddress address) throws IOException { return delegate.connect(address); }
        @Override public boolean finishConnect() throws IOException { return delegate.finishConnect(); }
        @Override public SocketAddress getRemoteAddress() throws IOException { return delegate.getRemoteAddress(); }
        @Override public SocketAddress getLocalAddress() throws IOException { return delegate.getLocalAddress(); }
    }

    @Test
    void retiredReaderCannotWriteCursorAfterReconnectLoadsStore() throws Exception {
        try (Peer peer = new Peer()) {
            CountDownLatch storing = new CountDownLatch(1);
            CountDownLatch releaseStore = new CountDownLatch(1);
            CountDownLatch secondLoad = new CountDownLatch(1);
            CountDownLatch newCursor = new CountDownLatch(1);
            List<Long> cursors = new CopyOnWriteArrayList<>();
            java.util.concurrent.atomic.AtomicInteger loads = new java.util.concurrent.atomic.AtomicInteger();
            java.util.concurrent.atomic.AtomicBoolean overlapped = new java.util.concurrent.atomic.AtomicBoolean();
            CursorStore store = new CursorStore() {
                @Override public List<MessageCursor> loadSeenMessages() {
                    if (loads.incrementAndGet() > 1) {
                        overlapped.set(releaseStore.getCount() > 0);
                        secondLoad.countDown();
                    }
                    return List.of();
                }
                @Override public void saveMessage(Message message) {
                    if (message.seq() == 7) {
                        storing.countDown();
                        try { releaseStore.await(); }
                        catch (InterruptedException error) { throw new RuntimeException(error); }
                    }
                }
                @Override public void saveCursor(MessageCursor cursor) {
                    cursors.add(cursor.seq());
                    if (cursor.seq() == 8) newCursor.countDown();
                }
            };
            CompletableFuture<Void> retirePeer = new CompletableFuture<>();
            CompletableFuture<Void> first = peer.serve(socket -> {
                handshake(socket, 1);
                readEnvelope(socket);
                write(socket, loginResponse());
                write(socket, messagePush());
                // 保持 fd 打开而不读，独立 writer 将触发写超时；reader 正在同步存储。
                retirePeer.get(5, TimeUnit.SECONDS);
            });
            CompletableFuture<Void> second = peer.serve(socket -> {
                handshake(socket, 1);
                readEnvelope(socket);
                write(socket, loginResponse());
                write(socket, messagePush().toBuilder().setMessagePushed(Client.MessagePushed.newBuilder()
                    .setMessage(messagePush().getMessagePushed().getMessage().toBuilder().setSeq(8))).build());
                while (true) {
                    try { readEnvelope(socket); } catch (EOFException done) { return; }
                }
            });
            TurntfClient client = new TurntfClient(config(peer, store, null, false, true,
                Duration.ofMillis(300), 8 * 1024 * 1024, "http://localhost:1"));
            try {
                client.connect().get(3, TimeUnit.SECONDS);
                assertTrue(storing.await(3, TimeUnit.SECONDS));
                CompletableFuture<RelayAccepted> blocked = client.sendPacket(new SendPacketInput(
                    new UserRef(4096, 1025), new byte[7 * 1024 * 1024], DeliveryMode.BEST_EFFORT, null));
                assertThrows(java.util.concurrent.ExecutionException.class, () -> blocked.get(3, TimeUnit.SECONDS));
                assertTrue(client.currentLogin().isEmpty(), "存储挂起不能延迟连接退役");
                retirePeer.complete(null);
                assertFalse(secondLoad.await(200, TimeUnit.MILLISECONDS), "下一代不能并发进入旧 reader 的存储");
                releaseStore.countDown();
                assertTrue(newCursor.await(3, TimeUnit.SECONDS));
                assertFalse(overlapped.get());
                assertEquals(List.of(8L), cursors, "退役 reader 不能在新代之前或之后写入旧游标");
            } finally {
                releaseStore.countDown();
                retirePeer.complete(null);
                client.close();
            }
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void bothModesLoginPushAckPingAndNestedCallbacks() throws Exception {
        for (boolean realtime : new boolean[]{false, true}) {
            try (Peer peer = new Peer(); MockWebServer http = new MockWebServer()) {
                http.enqueue(new MockResponse().setBody("http-helper"));
                http.start();
                List<String> persisted = new CopyOnWriteArrayList<>();
                CountDownLatch pushed = new CountDownLatch(2);
                AtomicReference<TurntfClient> clientRef = new AtomicReference<>();
                CompletableFuture<Void> callbackRpc = new CompletableFuture<>();
                MemoryCursorStore memory = new MemoryCursorStore();
                CursorStore store = new CursorStore() {
                    @Override public List<MessageCursor> loadSeenMessages() { return memory.loadSeenMessages(); }
                    @Override public void saveMessage(Message message) {
                        persisted.add("message");
                        memory.saveMessage(message);
                    }
                    @Override public void saveCursor(MessageCursor cursor) {
                        persisted.add("cursor");
                        memory.saveCursor(cursor);
                    }
                };
                ClientListener listener = new NopClientListener() {
                    @Override public void onLogin(LoginInfo info) {
                        try {
                            // 事件回调等待 RPC、RPC continuation 再等待 RPC，reader 均须继续读。
                            clientRef.get().ping().thenRun(() -> clientRef.get().ping().join()).join();
                            callbackRpc.complete(null);
                        } catch (Throwable error) {
                            callbackRpc.completeExceptionally(error);
                        }
                    }
                    @Override public void onMessage(Message message) { pushed.countDown(); }
                    @Override public void onPacket(Packet packet) { pushed.countDown(); }
                };
                CountDownLatch ack = new CountDownLatch(1);
                CompletableFuture<Void> serving = peer.serve(socket -> {
                    handshake(socket, realtime ? 2 : 1);
                    Client.LoginRequest login = readEnvelope(socket).getLogin();
                    assertEquals("client-v1alpha5", login.getProtocolVersion());
                    assertFalse(login.getPassword().isEmpty());
                    assertFalse(login.getTransientOnly());
                    assertEquals(1025, login.getUser().getUserId());
                    // 拆开每个头/正文，随后连续帧一起到达，不依赖 read 的边界。
                    writeFragmented(socket, loginResponse());
                    write(socket, messagePush());
                    write(socket, Client.ServerEnvelope.newBuilder().setPacketPushed(
                        Client.PacketPushed.newBuilder().setPacket(Client.Packet.newBuilder()
                            .setSender(Client.UserRef.newBuilder().setNodeId(4096).setUserId(1))
                            .setBody(ByteString.copyFromUtf8("packet")))).build());
                    while (true) {
                        Client.ClientEnvelope envelope;
                        try { envelope = readEnvelope(socket); } catch (EOFException done) { return; }
                        if (envelope.hasAckMessage()) {
                            assertEquals(List.of("message", "cursor"), persisted);
                            assertEquals(7, envelope.getAckMessage().getCursor().getSeq());
                            ack.countDown();
                        } else if (envelope.hasPing()) {
                            write(socket, pong(envelope.getPing().getRequestId()));
                        } else {
                            fail("unexpected envelope: " + envelope.getBodyCase());
                        }
                    }
                });
                TurntfClient client = new TurntfClient(config(peer, store, listener, realtime, false,
                    Duration.ofSeconds(3), 1024, http.url("/").toString()));
                clientRef.set(client);
                try {
                    client.connect().get(3, TimeUnit.SECONDS);
                    callbackRpc.get(3, TimeUnit.SECONDS);
                    assertTrue(pushed.await(3, TimeUnit.SECONDS));
                    assertTrue(ack.await(3, TimeUnit.SECONDS));
                    assertEquals("http-helper", client.http().metrics("token"));
                    assertEquals("/metrics", http.takeRequest().getPath());
                } finally { client.close(); }
                serving.get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void reconnectFailsOldPendingAndAdvertisesDurableCursor() throws Exception {
        try (Peer peer = new Peer()) {
            CountDownLatch loginTwice = new CountDownLatch(2);
            CountDownLatch ack = new CountDownLatch(1);
            CompletableFuture<Long> oldId = new CompletableFuture<>();
            CompletableFuture<Void> disconnect = new CompletableFuture<>();
            CompletableFuture<Void> first = peer.serve(socket -> {
                handshake(socket, 1);
                readEnvelope(socket);
                write(socket, loginResponse());
                write(socket, messagePush());
                while (true) {
                    Client.ClientEnvelope env = readEnvelope(socket);
                    if (env.hasAckMessage()) { ack.countDown(); }
                    if (env.hasPing()) {
                        oldId.complete(env.getPing().getRequestId());
                        disconnect.get(3, TimeUnit.SECONDS);
                        return;
                    }
                }
            });
            CompletableFuture<Void> second = peer.serve(socket -> {
                handshake(socket, 1);
                Client.LoginRequest login = readEnvelope(socket).getLogin();
                assertEquals(1, login.getSeenMessagesCount());
                assertEquals(7, login.getSeenMessages(0).getSeq());
                write(socket, loginResponse());
                write(socket, pong(oldId.get(3, TimeUnit.SECONDS)));
                while (true) {
                    try {
                        Client.ClientEnvelope env = readEnvelope(socket);
                        if (env.hasPing()) { write(socket, pong(env.getPing().getRequestId())); }
                    } catch (EOFException done) { return; }
                }
            });
            TurntfClient client = new TurntfClient(config(peer, new MemoryCursorStore(), new NopClientListener() {
                @Override public void onLogin(LoginInfo info) { loginTwice.countDown(); }
            }, false, true, Duration.ofSeconds(3), 1024, "http://localhost:1"));
            try {
                client.connect().get(3, TimeUnit.SECONDS);
                assertTrue(ack.await(3, TimeUnit.SECONDS));
                CompletableFuture<Void> pending = client.ping();
                oldId.get(3, TimeUnit.SECONDS);
                disconnect.complete(null);
                assertThrows(java.util.concurrent.ExecutionException.class, () -> pending.get(2, TimeUnit.SECONDS));
                assertTrue(loginTwice.await(3, TimeUnit.SECONDS));
                client.ping().get(3, TimeUnit.SECONDS);
            } finally { client.close(); }
            first.get(3, TimeUnit.SECONDS);
            second.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void closeAndCancelInterruptLoginAndIdleRead() throws Exception {
        for (boolean cancel : new boolean[]{false, true}) {
            try (Peer peer = new Peer()) {
                CountDownLatch receivedLogin = new CountDownLatch(1);
                CompletableFuture<Void> serving = peer.serve(socket -> {
                    handshake(socket, 1);
                    readEnvelope(socket);
                    receivedLogin.countDown();
                    assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
                });
                TurntfClient client = new TurntfClient(config(peer, null, null, false, false,
                    Duration.ofSeconds(10), 1024, "http://localhost:1"));
                CompletableFuture<Void> connecting = client.connect();
                try {
                    assertTrue(receivedLogin.await(3, TimeUnit.SECONDS));
                    if (cancel) { assertTrue(connecting.cancel(true)); } else { client.close(); }
                    assertThrows(Exception.class, () -> connecting.get(1, TimeUnit.SECONDS));
                    assertTrue(client.currentLogin().isEmpty());
                    serving.get(2, TimeUnit.SECONDS);
                } finally { client.close(); }
            }
        }
        try (Peer peer = new Peer()) {
            CompletableFuture<Void> serving = peer.serve(socket -> {
                handshake(socket, 1);
                readEnvelope(socket);
                write(socket, loginResponse());
                assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
            });
            TurntfClient client = new TurntfClient(config(peer, null, null, false, false,
                Duration.ofSeconds(3), 1024, "http://localhost:1"));
            client.connect().get(3, TimeUnit.SECONDS);
            client.close();
            assertTrue(client.currentLogin().isEmpty());
            serving.get(2, TimeUnit.SECONDS);
        }
    }

    @Test
    void loginDeadlineClosesPeerAndNeverPublishesSession() throws Exception {
        try (Peer peer = new Peer()) {
            CompletableFuture<Void> serving = peer.serve(socket -> {
                handshake(socket, 1);
                readEnvelope(socket);
                assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
            });
            TurntfClient client = new TurntfClient(config(peer, null, null, false, false,
                Duration.ofMillis(200), 1024, "http://localhost:1"));
            try {
                var failure = assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> client.connect().get(2, TimeUnit.SECONDS));
                assertInstanceOf(TimeoutException.class, failure.getCause());
                assertTrue(client.currentLogin().isEmpty());
                serving.get(2, TimeUnit.SECONDS);
            } finally { client.close(); }
        }
    }

    @Test
    void invalidProtobufAndLoginVersionAreTerminalFrames() throws Exception {
        for (byte[] payload : new byte[][]{new byte[]{(byte) 0xff},
                Client.ServerEnvelope.newBuilder().setLoginResponse(
                    Client.LoginResponse.newBuilder().setProtocolVersion("old")).build().toByteArray()}) {
            try (Peer peer = new Peer()) {
                CompletableFuture<Void> serving = peer.serve(socket -> {
                    handshake(socket, 1);
                    readEnvelope(socket);
                    writeRaw(socket, payload);
                    assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
                });
                TurntfClient client = new TurntfClient(config(peer, null, null, false, false,
                    Duration.ofSeconds(2), 1024, "http://localhost:1"));
                try {
                    var error = assertThrows(java.util.concurrent.ExecutionException.class,
                        () -> client.connect().get(3, TimeUnit.SECONDS));
                    assertInstanceOf(ProtocolError.class, error.getCause());
                    serving.get(3, TimeUnit.SECONDS);
                } finally { client.close(); }
            }
        }
    }

    @Test
    void framingRejectsZeroOversizeUnsignedAndTruncatedBeforeDispatch() throws Exception {
        // 超限仅发长度头即可触发失败，证明客户端未等待/分配正文。
        for (byte[] wire : new byte[][]{
            {0, 0, 0, 0}, {0, 0, 4, 1}, {(byte) 0xff, (byte) 0xff, (byte) 0xff, (byte) 0xff},
            {0, 0}, {0, 0, 0, 3, 1}
        }) {
            try (Peer peer = new Peer(); var scheduler = Executors.newSingleThreadScheduledExecutor()) {
                CompletableFuture<Void> serving = peer.serve(socket -> {
                    handshake(socket, 1);
                    writeFully(socket, ByteBuffer.wrap(wire));
                    if (wire.length == 4) {
                        assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
                    }
                });
                CompletableFuture<Throwable> failure = new CompletableFuture<>();
                UnixSocketTransport transport = new UnixSocketTransport(peer.path.toString(), false, 1024,
                    Duration.ofSeconds(2), scheduler);
                transport.start(new RealtimeTransport.Listener() {
                    @Override public void onOpen() { }
                    @Override public void onMessage(byte[] payload) { failure.complete(new AssertionError("unexpected frame")); }
                    @Override public void onFailure(Throwable error) { failure.complete(error); }
                });
                try {
                    Throwable error = failure.get(3, TimeUnit.SECONDS);
                    if (wire.length == 4) { assertInstanceOf(ProtocolError.class, error); }
                    else { assertInstanceOf(EOFException.class, error); }
                    serving.get(3, TimeUnit.SECONDS);
                } finally { transport.close(); }
            }
        }
    }

    @Test
    void exactFrameLimitAndConcurrentGatheringWritesStayWhole() throws Exception {
        try (Peer peer = new Peer(); var scheduler = Executors.newSingleThreadScheduledExecutor()) {
            CompletableFuture<Void> serving = peer.serve(socket -> {
                handshake(socket, 2);
                for (int i = 0; i < 32; i++) {
                    byte[] payload = readRaw(socket);
                    assertEquals(1024, payload.length);
                    for (byte value : payload) { assertEquals(payload[0], value); }
                }
                writeRaw(socket, new byte[]{42});
                writeRaw(socket, new byte[1024]);
                assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
            });
            CompletableFuture<Void> opened = new CompletableFuture<>();
            List<Integer> received = new CopyOnWriteArrayList<>();
            CountDownLatch frames = new CountDownLatch(2);
            UnixSocketTransport transport = new UnixSocketTransport(peer.path.toString(), true, 1024,
                Duration.ofSeconds(3), scheduler);
            transport.start(new RealtimeTransport.Listener() {
                @Override public void onOpen() { opened.complete(null); }
                @Override public void onMessage(byte[] payload) { received.add(payload.length); frames.countDown(); }
                @Override public void onFailure(Throwable error) { opened.completeExceptionally(error); }
            });
            try {
                opened.get(3, TimeUnit.SECONDS);
                List<CompletableFuture<Void>> writes = new ArrayList<>();
                for (int i = 0; i < 32; i++) {
                    byte[] bytes = new byte[1024];
                    java.util.Arrays.fill(bytes, (byte) i);
                    writes.add(CompletableFuture.runAsync(() -> transport.send(bytes).join()));
                }
                CompletableFuture.allOf(writes.toArray(CompletableFuture[]::new)).get(3, TimeUnit.SECONDS);
                assertTrue(frames.await(3, TimeUnit.SECONDS));
                assertEquals(List.of(1, 1024), received);
                assertThrows(java.util.concurrent.CompletionException.class, () -> transport.send(new byte[0]).join());
                assertThrows(java.util.concurrent.CompletionException.class, () -> transport.send(new byte[1025]).join());
            } finally { transport.close(); }
            serving.get(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void blockedWriterTimeoutCancellationAndCloseInterruptWithoutStarvingScheduler() throws Exception {
        for (String action : List.of("timeout", "cancel", "close")) {
            try (Peer peer = new Peer(); var scheduler = Executors.newSingleThreadScheduledExecutor()) {
                CountDownLatch accepted = new CountDownLatch(1);
                CompletableFuture<Void> release = new CompletableFuture<>();
                CompletableFuture<Void> serving = peer.serve(socket -> {
                    handshake(socket, 1);
                    accepted.countDown();
                    release.get(3, TimeUnit.SECONDS); // 故意不读，8 MiB 必须形成背压。
                });
                CompletableFuture<Void> opened = new CompletableFuture<>();
                CompletableFuture<Throwable> failed = new CompletableFuture<>();
                UnixSocketTransport transport = new UnixSocketTransport(peer.path.toString(), false, 8 * 1024 * 1024,
                    Duration.ofMillis(250), scheduler);
                transport.start(new RealtimeTransport.Listener() {
                    @Override public void onOpen() { opened.complete(null); }
                    @Override public void onMessage(byte[] payload) { }
                    @Override public void onFailure(Throwable error) { failed.complete(error); }
                });
                try {
                    opened.get(3, TimeUnit.SECONDS);
                    assertTrue(accepted.await(3, TimeUnit.SECONDS));
                    CompletableFuture<Void> writing = transport.send(new byte[8 * 1024 * 1024]);
                    CompletableFuture<Void> tick = new CompletableFuture<>();
                    scheduler.schedule(() -> tick.complete(null), 30, TimeUnit.MILLISECONDS);
                    tick.get(1, TimeUnit.SECONDS);
                    assertFalse(writing.isDone(), "write should still be blocked");
                    if (action.equals("cancel")) { assertTrue(writing.cancel(true)); }
                    if (action.equals("close")) { transport.close(); }
                    Exception writeError = assertThrows(Exception.class, () -> writing.get(2, TimeUnit.SECONDS));
                    if (action.equals("timeout")) {
                        assertInstanceOf(TimeoutException.class, writeError.getCause());
                        assertInstanceOf(TimeoutException.class, failed.get(2, TimeUnit.SECONDS));
                    }
                } finally {
                    transport.close();
                    release.complete(null);
                }
                serving.get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void rpcTimeoutCancelAndCloseFailPendingWithoutReusingIds() throws Exception {
        for (String action : List.of("timeout", "cancel", "close")) {
            try (Peer peer = new Peer()) {
                CompletableFuture<Long> received = new CompletableFuture<>();
                CompletableFuture<Void> serving = peer.serve(socket -> {
                    handshake(socket, 1);
                    readEnvelope(socket);
                    write(socket, loginResponse());
                    long id = readEnvelope(socket).getPing().getRequestId();
                    received.complete(id);
                    if (action.equals("close")) {
                        assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
                    } else {
                        long next = readEnvelope(socket).getPing().getRequestId();
                        assertNotEquals(id, next);
                        write(socket, pong(id)); // 已超时/取消请求的迟到响应不得串到下一个请求。
                        write(socket, pong(next));
                        assertEquals(-1, socket.read(ByteBuffer.allocate(1)));
                    }
                });
                TurntfClient client = new TurntfClient(config(peer, null, null, false, false,
                    Duration.ofMillis(250), 1024, "http://localhost:1"));
                try {
                    client.connect().get(3, TimeUnit.SECONDS);
                    CompletableFuture<Void> pending = client.ping();
                    received.get(2, TimeUnit.SECONDS);
                    if (action.equals("cancel")) { assertTrue(pending.cancel(true)); }
                    if (action.equals("close")) { client.close(); }
                    Exception error = assertThrows(Exception.class, () -> pending.get(2, TimeUnit.SECONDS));
                    if (action.equals("timeout")) { assertInstanceOf(TimeoutException.class, error.getCause()); }
                    if (!action.equals("close")) { client.ping().get(2, TimeUnit.SECONDS); }
                } finally { client.close(); }
                serving.get(3, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void missingSocketFailsWithoutWebsocketFallbackAndStillValidatesBaseUrl() throws Exception {
        try (Peer peer = new Peer(); MockWebServer http = new MockWebServer()) {
            http.start();
            Config config = new Config(http.url("/").toString(), CREDS, null, null, null,
                false, null, null, null, Duration.ofSeconds(1), true, false, false,
                peer.directory.resolve("missing").toString(), 1024);
            TurntfClient client = new TurntfClient(config);
            try {
                assertThrows(java.util.concurrent.ExecutionException.class,
                    () -> client.connect().get(2, TimeUnit.SECONDS));
                assertEquals(0, http.getRequestCount());
            } finally { client.close(); }
            assertThrows(IllegalArgumentException.class, () -> new TurntfClient(
                new Config("", CREDS, peer.path.toString())));
        }
    }

    @Test
    void configKeepsOldConstructorsAndValidatesLimitOnlyForUds() {
        Config simple = new Config("http://localhost:1", CREDS);
        assertNull(simple.unixSocketPath());
        assertEquals(1024 * 1024, simple.unixMaxFrameBytes());
        Config legacy = new Config(simple.baseUrl(), CREDS, null, null, null, false,
            null, null, null, null, true, false, false);
        assertEquals(1024 * 1024, legacy.unixMaxFrameBytes());
        assertEquals(1024 * 1024, new Config(simple.baseUrl(), CREDS, "/tmp/test.sock").unixMaxFrameBytes());
        for (int invalid : new int[]{0, -1, 8388609}) {
            assertThrows(IllegalArgumentException.class, () -> config(null, null, null, false, false,
                Duration.ofSeconds(1), invalid, simple.baseUrl()));
            Config disabled = new Config(simple.baseUrl(), CREDS, null, null, null, false,
                null, null, null, null, true, false, false, null, invalid);
            TurntfClient client = new TurntfClient(disabled);
            client.close();
        }
        assertEquals(1, config(null, null, null, false, false, Duration.ofSeconds(1), 1,
            simple.baseUrl()).unixMaxFrameBytes());
        assertEquals(8388608, config(null, null, null, false, false, Duration.ofSeconds(1), 8388608,
            simple.baseUrl()).unixMaxFrameBytes());
    }

    private static Config config(Peer peer, CursorStore store, ClientListener listener, boolean realtime,
                                 boolean reconnect, Duration timeout, int limit, String baseUrl) {
        return new Config(baseUrl, CREDS, store, listener, null, reconnect,
            Duration.ofMillis(30), Duration.ofMillis(100), Duration.ofHours(1), timeout,
            true, false, realtime, peer == null ? "/tmp/test.sock" : peer.path.toString(), limit);
    }

    private static Client.ServerEnvelope loginResponse() {
        return Client.ServerEnvelope.newBuilder().setLoginResponse(Client.LoginResponse.newBuilder()
            .setProtocolVersion("client-v1alpha5")
            .setUser(Client.User.newBuilder().setNodeId(4096).setUserId(1025).setUsername("unix").setRole("user"))
            .setSessionRef(Client.SessionRef.newBuilder().setServingNodeId(4096).setSessionId("unix-session"))).build();
    }

    private static Client.ServerEnvelope messagePush() {
        return Client.ServerEnvelope.newBuilder().setMessagePushed(Client.MessagePushed.newBuilder()
            .setMessage(Client.Message.newBuilder().setNodeId(4096).setSeq(7)
                .setRecipient(Client.UserRef.newBuilder().setNodeId(4096).setUserId(1025))
                .setSender(Client.UserRef.newBuilder().setNodeId(4096).setUserId(1))
                .setBody(ByteString.copyFromUtf8("body")).setCreatedAtHlc("hlc1"))).build();
    }

    private static Client.ServerEnvelope pong(long id) {
        return Client.ServerEnvelope.newBuilder().setPong(Client.Pong.newBuilder().setRequestId(id)).build();
    }

    private static void handshake(SocketChannel socket, int mode) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(8);
        readFully(socket, header);
        assertArrayEquals(new byte[]{'T', 'N', 'T', 'F', 1, (byte) mode, 0, 0}, header.array());
    }

    private static Client.ClientEnvelope readEnvelope(SocketChannel socket) throws IOException {
        return Client.ClientEnvelope.parseFrom(readRaw(socket));
    }

    private static byte[] readRaw(SocketChannel socket) throws IOException {
        ByteBuffer header = ByteBuffer.allocate(4);
        readFully(socket, header);
        int length = header.flip().getInt();
        assertTrue(length > 0 && length <= 8 * 1024 * 1024);
        ByteBuffer payload = ByteBuffer.allocate(length);
        readFully(socket, payload);
        return payload.array();
    }

    private static void readFully(SocketChannel socket, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (socket.read(buffer) < 0) { throw new EOFException(); }
        }
    }

    private static void write(SocketChannel socket, Client.ServerEnvelope env) throws IOException {
        writeRaw(socket, env.toByteArray());
    }

    private static void writeRaw(SocketChannel socket, byte[] bytes) throws IOException {
        writeFully(socket, ByteBuffer.allocate(4).putInt(bytes.length).flip());
        writeFully(socket, ByteBuffer.wrap(bytes));
    }

    private static void writeFragmented(SocketChannel socket, Client.ServerEnvelope env) throws IOException {
        byte[] payload = env.toByteArray();
        byte[] frame = ByteBuffer.allocate(4 + payload.length).putInt(payload.length).put(payload).array();
        for (byte value : frame) { writeFully(socket, ByteBuffer.wrap(new byte[]{value})); }
    }

    private static void writeFully(SocketChannel socket, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) { socket.write(buffer); }
    }

    @FunctionalInterface
    private interface Conversation { void run(SocketChannel socket) throws Exception; }

    private static final class Peer implements AutoCloseable {
        private final Path directory = Files.createTempDirectory(Path.of("/tmp"), "ttj-");
        private final Path path = directory.resolve("s");
        private final ServerSocketChannel server = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
        private final List<SocketChannel> connections = new CopyOnWriteArrayList<>();
        // 单线程 accept 保证重连脚本严格顺序，不让两个 accept 抢错连接。
        private final java.util.concurrent.ExecutorService worker = Executors.newSingleThreadExecutor(
            Thread.ofVirtual().factory());

        private Peer() throws IOException { server.bind(UnixDomainSocketAddress.of(path)); }

        private CompletableFuture<Void> serve(Conversation conversation) {
            return CompletableFuture.runAsync(() -> {
                try (SocketChannel socket = server.accept()) {
                    connections.add(socket);
                    conversation.run(socket);
                } catch (Exception error) { throw new java.util.concurrent.CompletionException(error); }
            }, worker);
        }

        @Override public void close() throws IOException {
            server.close();
            for (SocketChannel socket : connections) { socket.close(); }
            worker.shutdownNow();
            Files.deleteIfExists(path);
            Files.deleteIfExists(directory);
        }
    }
}
