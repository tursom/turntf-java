package io.github.tursom.turntf.java;

import io.github.tursom.turntf.java.internal.JsonCodec;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static org.junit.jupiter.api.Assertions.*;

/** 检查真实 HTTP 请求 JSON 和响应 uint64，不使用自造的 WS/HTTP 共用契约。 */
@Timeout(10)
class FeatureHttpTest {
    private static final UserRef TARGET = new UserRef(4096, 1025);

    @Test
    void messageSyncAndTraceOptionsKeepLegacyReturnShape() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            TurntfHttpClient http = new TurntfHttpClient(server.url("/").toString());
            for (MessageSyncMode mode : MessageSyncMode.values()) {
                server.enqueue(new MockResponse().setResponseCode(201).setBody(message("message-trace")));
                SendMessageResult result = http.postMessageResult("http-bearer", new SendMessageInput(TARGET, new byte[]{0, -1}, mode, true));
                assertEquals("message-trace", result.traceId());
                assertEquals(7, result.message().seq());
                assertArrayEquals(new byte[]{0, -1}, result.message().body());
                var request = server.takeRequest();
                assertEquals("Bearer http-bearer", request.getHeader("Authorization"));
                assertEquals("/nodes/4096/users/1025/messages", request.getPath());
                var json = JsonCodec.MAPPER.readTree(request.getBody().readUtf8());
                assertTrue(json.path("trace_requested").asBoolean());
                if (mode == MessageSyncMode.UNSPECIFIED) assertFalse(json.has("sync_mode"));
                else assertEquals(mode.wireValue(), json.path("sync_mode").asText());
                assertFalse(json.has("delivery_mode"));
            }
            server.enqueue(new MockResponse().setResponseCode(201).setBody(message("")));
            assertEquals(7, http.postMessage("http-bearer", TARGET, new byte[]{1}).seq());
            var old = JsonCodec.MAPPER.readTree(server.takeRequest().getBody().readUtf8());
            assertFalse(old.has("trace_requested"));
            assertFalse(old.has("sync_mode"));
        }
    }

    @Test
    void packetTraceParsesFullUint64AndLegacyVoidStillIgnoresBody() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            TurntfHttpClient http = new TurntfHttpClient(server.url("/").toString());
            for (String id : new String[]{"0", "9223372036854775807", "9223372036854775808", "18446744073709551615"}) {
                server.enqueue(new MockResponse().setResponseCode(202).setBody("""
                    {"packet_id":%s,"source_node_id":4096,"target_node_id":4096,
                     "recipient":{"node_id":4096,"user_id":1025},"delivery_mode":"route_retry","trace_id":"packet-trace"}
                    """.formatted(id)));
                SendPacketResult result = http.postPacketResult("bearer", new SendPacketInput(TARGET, new byte[]{1}, DeliveryMode.ROUTE_RETRY, null, true));
                assertEquals(id, Long.toUnsignedString(result.accepted().packetId()));
                assertEquals("packet-trace", result.traceId());
                assertEquals(DeliveryMode.ROUTE_RETRY, result.accepted().deliveryMode());
                var json = JsonCodec.MAPPER.readTree(server.takeRequest().getBody().readUtf8());
                assertTrue(json.path("trace_requested").asBoolean());
                assertEquals("transient", json.path("delivery_kind").asText());
                assertEquals("route_retry", json.path("delivery_mode").asText());
                assertFalse(json.has("sync_mode"));
                assertFalse(json.has("target_session"));
            }
            assertThrows(IllegalArgumentException.class, () -> http.postPacketResult("bearer", new SendPacketInput(
                TARGET, new byte[]{1}, DeliveryMode.BEST_EFFORT, new SessionRef(1, "s"), true)));
            server.enqueue(new MockResponse().setResponseCode(202).setBody("{}"));
            http.postPacket("bearer", 4096, TARGET, new byte[]{1}, DeliveryMode.BEST_EFFORT);
            assertFalse(JsonCodec.MAPPER.readTree(server.takeRequest().getBody().readUtf8()).has("trace_requested"));
            for (String invalid : new String[]{"-1", "18446744073709551616", "\"bad\""}) {
                server.enqueue(new MockResponse().setResponseCode(202).setBody("{\"packet_id\":" + invalid + "}"));
                ProtocolError error = assertThrows(ProtocolError.class, () -> http.postPacketResult("bearer",
                    new SendPacketInput(TARGET, new byte[]{1}, DeliveryMode.BEST_EFFORT, null)));
                assertTrue(error.getMessage().contains("packet_id"));
                server.takeRequest();
            }
        }
    }

    private static String message(String traceId) {
        return """
            {"recipient":{"node_id":4096,"user_id":1025},"node_id":4096,"seq":7,
             "sender":{"node_id":4096,"user_id":1},"body":"AP8=","created_at":"hlc","trace_id":"%s"}
            """.formatted(traceId);
    }
}
