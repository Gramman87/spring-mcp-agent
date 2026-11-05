package dev.grahamanderson.mcpagent.mcp;

import io.modelcontextprotocol.client.McpClient;
import io.modelcontextprotocol.client.McpSyncClient;
import io.modelcontextprotocol.client.transport.HttpClientStreamableHttpTransport;
import io.modelcontextprotocol.spec.McpError;
import io.modelcontextprotocol.spec.McpSchema;
import org.assertj.core.api.InstanceOfAssertFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Connects over real HTTP with the official MCP client, the way an outside client would. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class McpEndpointTest {

    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18",\
            "capabilities":{},"clientInfo":{"name":"raw","version":"1"}}}""";

    @LocalServerPort
    private int port;

    private McpSyncClient client;

    @BeforeEach
    void connect() {
        client = McpClient.sync(HttpClientStreamableHttpTransport.builder("http://localhost:" + port).build()).build();
        client.initialize();
    }

    @AfterEach
    void disconnect() {
        client.closeGracefully();
    }

    private String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private HttpResponse<String> post(String body, String origin) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (origin != null) {
            request.header("Origin", origin);
        }
        return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void identifiesItselfDuringInitialize() {
        assertThat(client.getServerInfo().name()).isEqualTo("spring-mcp-agent");
        assertThat(client.getServerCapabilities().tools()).isNotNull();
    }

    @Test
    void listsEveryRegisteredToolWithItsSchema() {
        List<McpSchema.Tool> tools = client.listTools().tools();

        assertThat(tools).extracting(McpSchema.Tool::name)
                .containsExactlyInAnyOrder("calculate", "lookup_customer", "get_weather");
        McpSchema.Tool calculate = tools.stream().filter(t -> t.name().equals("calculate")).findFirst().orElseThrow();
        assertThat(calculate.description()).isNotBlank();
        assertThat(calculate.inputSchema()).containsKey("properties");
        assertThat(calculate.inputSchema().get("required")).asInstanceOf(InstanceOfAssertFactories.LIST)
                .containsExactlyInAnyOrder("a", "b", "op");
    }

    @Test
    void callsATool() {
        McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(
                "calculate", Map.of("a", 12, "b", 8, "op", "multiply")));

        assertThat(result.isError()).isFalse();
        assertThat(text(result)).contains("96");
    }

    @Test
    void toolFailureIsAToolErrorNotAProtocolError() {
        McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(
                "calculate", Map.of("a", 1, "b", 0, "op", "divide")));

        assertThat(result.isError()).isTrue();
        assertThat(text(result)).contains("divide by zero");
    }

    @Test
    void argumentsThatBreakTheSchemaComeBackAsAToolError() {
        McpSchema.CallToolResult result = client.callTool(new McpSchema.CallToolRequest(
                "calculate", Map.of("a", "not a number", "b", 1, "op", "cube")));

        assertThat(result.isError()).isTrue();
    }

    @Test
    void unknownToolIsAProtocolError() {
        assertThatThrownBy(() -> client.callTool(new McpSchema.CallToolRequest("delete_everything", Map.of())))
                .isInstanceOf(McpError.class);
    }

    @Test
    void getIsNotAllowedBecauseTheServerIsStateless() throws Exception {
        HttpResponse<String> response = HttpClient.newHttpClient().send(
                HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/mcp")).GET().build(),
                HttpResponse.BodyHandlers.ofString());

        assertThat(response.statusCode()).isEqualTo(405);
    }

    @Test
    void rejectsAnOriginThatIsNotAllowed() throws Exception {
        assertThat(post(INITIALIZE, "https://evil.example").statusCode()).isEqualTo(403);
    }

    @Test
    void acceptsAnAllowedOriginAndNoOrigin() throws Exception {
        assertThat(post(INITIALIZE, "http://localhost:6274").statusCode()).isEqualTo(200);
        assertThat(post(INITIALIZE, null).statusCode()).isEqualTo(200);
    }

    @Test
    void rejectsMalformedJson() throws Exception {
        assertThat(post("{nope", null).statusCode()).isEqualTo(400);
    }

    @Test
    void rejectsOversizedRequests() throws Exception {
        assertThat(post("x".repeat(1024 * 1024 + 1), null).statusCode()).isEqualTo(413);
    }
}
