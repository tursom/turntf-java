package io.github.tursom.turntf.java;

import java.io.EOFException;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.SocketChannel;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicReference;

/**
 * JDK 21 UNIX SOCK_STREAM：8 字节 TNTF 握手后直接传输 Protobuf，无 HTTP/WS 包装。
 * 每个连接独占 reader 和串行 writer；期限线程只关闭 channel，不执行用户回调。
 */
final class UnixSocketTransport implements RealtimeTransport {
    private final String path;
    private final boolean realtime;
    private final int limit;
    private final Duration timeout;
    private final ScheduledExecutorService scheduler;
    private final ExecutorService writer = Executors.newSingleThreadExecutor(
        Thread.ofVirtual().name("turntf-unix-writer").factory());
    private final Set<CompletableFuture<Void>> writes = ConcurrentHashMap.newKeySet();
    // 用首个终止原因同时表示关闭状态，避免期限关闭后底层 AsynchronousCloseException
    // 抢先完成 writer future，把真实 TimeoutException/CancellationException 掩盖掉。
    private final AtomicReference<Throwable> terminal = new AtomicReference<>();
    private volatile SocketChannel channel;
    private volatile Listener listener;

    UnixSocketTransport(String path, boolean realtime, int limit, Duration timeout,
                        ScheduledExecutorService scheduler) {
        this.path = path;
        this.realtime = realtime;
        this.limit = limit;
        this.timeout = timeout;
        this.scheduler = scheduler;
    }

    @Override
    public void start(Listener listener) {
        this.listener = listener;
        Thread.ofVirtual().name("turntf-unix-reader").start(() -> {
            try {
                // 先发布 channel 再 connect，确保连接期限/close 能打断阻塞拨号。
                SocketChannel socket = SocketChannel.open(StandardProtocolFamily.UNIX);
                channel = socket;
                if (terminal.get() != null) {
                    socket.close();
                    return;
                }
                socket.connect(UnixDomainSocketAddress.of(path));
                ByteBuffer handshake = ByteBuffer.wrap(new byte[]{'T', 'N', 'T', 'F', 1,
                    (byte) (realtime ? 2 : 1), 0, 0});
                while (handshake.hasRemaining()) {
                    socket.write(handshake);
                }
                listener.onOpen();
                while (terminal.get() == null) {
                    ByteBuffer header = ByteBuffer.allocate(4);
                    readFully(socket, header);
                    long length = Integer.toUnsignedLong(header.flip().getInt());
                    // 无符号长度先验；拒绝零、超限和高位置一值后才分配正文。
                    if (length < 1 || length > limit) {
                        throw new ProtocolError("invalid UDS frame length: " + length + ", limit=" + limit);
                    }
                    ByteBuffer payload = ByteBuffer.allocate((int) length);
                    readFully(socket, payload);
                    listener.onMessage(payload.array());
                }
            } catch (Throwable error) {
                fail(error);
            }
        });
    }

    @Override
    public CompletableFuture<Void> send(byte[] payload) {
        Throwable stopped = terminal.get();
        if (stopped != null) {
            return CompletableFuture.failedFuture(stopped);
        }
        if (payload.length < 1 || payload.length > limit) {
            return CompletableFuture.failedFuture(new ProtocolError(
                "invalid outgoing UDS frame length: " + payload.length + ", limit=" + limit));
        }
        CompletableFuture<Void> result = new CompletableFuture<>();
        writes.add(result);
        // 从入队开始计时，排队也消耗请求预算。调度器独立于阻塞 writer，因此即便
        // 对端不读导致 write 卡住，也能 close channel 唤醒 writer；绝不复用半帧流。
        try {
            var deadline = scheduler.schedule(() -> fail(new TimeoutException("UDS write timed out")),
                timeout.toNanos(), TimeUnit.NANOSECONDS);
            result.whenComplete((unused, error) -> {
                deadline.cancel(false);
                writes.remove(result);
                if (result.isCancelled()) {
                    fail(new java.util.concurrent.CancellationException("UDS write cancelled"));
                }
            });
            writer.execute(() -> {
                try {
                    if (terminal.get() != null) {
                        result.completeExceptionally(terminal.get());
                        return;
                    }
                    // gathering write 保留独立头与只读 payload，不拼接/复制正文。
                    ByteBuffer[] buffers = {ByteBuffer.allocate(4).putInt(payload.length).flip(),
                        ByteBuffer.wrap(payload).asReadOnlyBuffer()};
                    while (buffers[1].hasRemaining()) {
                        channel.write(buffers);
                    }
                    Throwable error = terminal.get();
                    if (error == null) {
                        result.complete(null);
                    } else {
                        result.completeExceptionally(error);
                    }
                } catch (Throwable error) {
                    fail(error);
                    result.completeExceptionally(terminal.get());
                }
            });
        } catch (Throwable error) {
            result.completeExceptionally(terminal.get() == null ? error : terminal.get());
        }
        return result;
    }

    private static void readFully(SocketChannel socket, ByteBuffer buffer) throws IOException {
        while (buffer.hasRemaining()) {
            if (socket.read(buffer) < 0) {
                throw new EOFException("UDS EOF with " + buffer.remaining() + " bytes remaining");
            }
        }
    }

    private void fail(Throwable error) {
        if (terminal.compareAndSet(null, error)) {
            dispose();
            // onFailure 仅更新上层状态。future 在独立虚拟线程完成，防止用户的同步
            // continuation 阻塞调度器，或与正在等 RPC 的 reader/事件回调互锁。
            if (listener != null) {
                listener.onFailure(error);
            }
            finishWrites(error);
        }
    }

    @Override
    public void close() {
        IOException error = new IOException("UDS transport closed");
        if (terminal.compareAndSet(null, error)) {
            dispose();
            finishWrites(error);
        }
    }

    private void dispose() {
        SocketChannel socket = channel;
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
                // 关闭只负责释放资源，保留最初的协议/超时原因。
            }
        }
        writer.shutdownNow();
    }

    private void finishWrites(Throwable error) {
        for (CompletableFuture<Void> write : writes) {
            Thread.startVirtualThread(() -> write.completeExceptionally(error));
        }
    }
}
