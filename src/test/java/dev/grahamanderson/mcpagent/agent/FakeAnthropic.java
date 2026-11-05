package dev.grahamanderson.mcpagent.agent;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * A local stand-in for the Messages API. Tests run the real SDK against it, so request
 * serialization, stream parsing, and message accumulation are all exercised without a key.
 */
final class FakeAnthropic implements AutoCloseable {

    private record Reply(int status, String body, String contentType) {
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    private final HttpServer server;
    private final Deque<Reply> replies = new ArrayDeque<>();
    private final List<JsonNode> requests = new ArrayList<>();

    FakeAnthropic() throws IOException {
        server = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        server.createContext("/v1/messages", exchange -> {
            JsonNode request = JSON.readTree(exchange.getRequestBody().readAllBytes());
            Reply reply;
            synchronized (this) {
                requests.add(request);
                reply = replies.isEmpty() ? null : replies.size() == 1 ? replies.peek() : replies.poll();
            }
            if (reply == null) {
                reply = new Reply(500, "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"no reply\"}}", "application/json");
            }
            byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", reply.contentType());
            exchange.sendResponseHeaders(reply.status(), body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        server.start();
    }

    AnthropicClient client() {
        return AnthropicOkHttpClient.builder()
                .baseUrl("http://localhost:" + server.getAddress().getPort())
                .apiKey("test-key")
                .maxRetries(0)
                .build();
    }

    /** Queues a streamed reply. The last queued reply repeats for any further requests. */
    synchronized FakeAnthropic stream(String stopReason, String... blocks) {
        replies.add(new Reply(200, streamBody(stopReason, blocks), "text/event-stream"));
        return this;
    }

    synchronized FakeAnthropic rawStream(String body) {
        replies.add(new Reply(200, body, "text/event-stream"));
        return this;
    }

    synchronized FakeAnthropic fail(int status) {
        replies.add(new Reply(status, "{\"type\":\"error\",\"error\":{\"type\":\"api_error\",\"message\":\"boom\"}}", "application/json"));
        return this;
    }

    synchronized List<JsonNode> requests() {
        return List.copyOf(requests);
    }

    // Each helper returns a content block as: start JSON, then delta JSON (separated by \n).
    static String text(String value) {
        return "{\"type\":\"text\",\"text\":\"\"}\n" + "{\"type\":\"text_delta\",\"text\":" + quote(value) + "}";
    }

    static String thinking(String value, String signature) {
        return "{\"type\":\"thinking\",\"thinking\":\"\",\"signature\":\"\"}\n"
                + "{\"type\":\"thinking_delta\",\"thinking\":" + quote(value) + "}\n"
                + "{\"type\":\"signature_delta\",\"signature\":" + quote(signature) + "}";
    }

    static String tool(String id, String name, String inputJson) {
        return "{\"type\":\"tool_use\",\"id\":" + quote(id) + ",\"name\":" + quote(name) + ",\"input\":{}}\n"
                + "{\"type\":\"input_json_delta\",\"partial_json\":" + quote(inputJson) + "}";
    }

    static String streamBody(String stopReason, String... blocks) {
        StringBuilder out = new StringBuilder(open());
        for (int i = 0; i < blocks.length; i++) {
            out.append(blockEvents(i, blocks[i]));
        }
        out.append(event("message_delta", "{\"type\":\"message_delta\",\"delta\":{\"stop_reason\":" + quote(stopReason)
                + ",\"stop_sequence\":null},\"usage\":{\"output_tokens\":12}}"));
        out.append(event("message_stop", "{\"type\":\"message_stop\"}"));
        return out.toString();
    }

    static String open() {
        return event("message_start", "{\"type\":\"message_start\",\"message\":{\"id\":\"msg_1\",\"type\":\"message\","
                + "\"role\":\"assistant\",\"model\":\"test-model\",\"content\":[],\"stop_reason\":null,"
                + "\"stop_sequence\":null,\"usage\":{\"input_tokens\":10,\"output_tokens\":1}}}");
    }

    static String blockEvents(int index, String block) {
        String[] parts = block.split("\n");
        StringBuilder out = new StringBuilder(event("content_block_start",
                "{\"type\":\"content_block_start\",\"index\":" + index + ",\"content_block\":" + parts[0] + "}"));
        for (int i = 1; i < parts.length; i++) {
            out.append(event("content_block_delta",
                    "{\"type\":\"content_block_delta\",\"index\":" + index + ",\"delta\":" + parts[i] + "}"));
        }
        return out + event("content_block_stop", "{\"type\":\"content_block_stop\",\"index\":" + index + "}");
    }

    static String event(String name, String data) {
        return "event: " + name + "\ndata: " + data + "\n\n";
    }

    private static String quote(String value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
