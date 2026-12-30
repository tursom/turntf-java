package io.github.tursom.turntf.java;

import java.util.concurrent.CompletableFuture;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;

/** 保留 OkHttp 的二进制帧与 HTTP Upgrade 行为，生命周期由上层单次连接持有。 */
final class WebSocketTransport implements RealtimeTransport {
    private final OkHttpClient client;
    private final Request request;
    private WebSocket socket;
    private boolean closed;

    WebSocketTransport(OkHttpClient client, String url) {
        this.client = client;
        request = new Request.Builder().url(url).build();
    }

    @Override
    public synchronized void start(Listener listener) {
        if (closed) {
            return;
        }
        socket = client.newWebSocket(request, new WebSocketListener() {
            @Override public void onOpen(WebSocket ws, Response response) {
                listener.onOpen();
            }
            @Override public void onMessage(WebSocket ws, okio.ByteString bytes) {
                listener.onMessage(bytes.toByteArray());
            }
            @Override public void onClosing(WebSocket ws, int code, String reason) {
                ws.close(code, reason);
            }
            @Override public void onClosed(WebSocket ws, int code, String reason) {
                listener.onFailure(new ConnectionError("websocket",
                    new java.io.EOFException("closed: " + code + " " + reason)));
            }
            @Override public void onFailure(WebSocket ws, Throwable error, Response response) {
                listener.onFailure(new ConnectionError("websocket", error));
            }
        });
    }

    @Override
    public synchronized CompletableFuture<Void> send(byte[] payload) {
        if (closed || socket == null || !socket.send(okio.ByteString.of(payload, 0, payload.length))) {
            return CompletableFuture.failedFuture(new ConnectionError("websocket",
                new java.io.IOException("not connected")));
        }
        return CompletableFuture.completedFuture(null);
    }

    @Override
    public synchronized void close() {
        closed = true;
        if (socket != null) {
            socket.cancel();
        }
    }
}
