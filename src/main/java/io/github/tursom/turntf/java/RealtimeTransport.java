package io.github.tursom.turntf.java;

import java.util.concurrent.CompletableFuture;

/**
 * 单次连接的最小二进制传输契约，不参与登录、RPC、持久化或重连。
 * 实现必须按调用顺序串行发送，close 可从任意线程立即中断 I/O。
 */
interface RealtimeTransport {
    interface Listener {
        void onOpen();
        void onMessage(byte[] payload);
        void onFailure(Throwable error);
    }

    void start(Listener listener);
    CompletableFuture<Void> send(byte[] payload);
    void close();
}
