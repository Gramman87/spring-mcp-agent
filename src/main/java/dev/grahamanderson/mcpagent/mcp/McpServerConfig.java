package dev.grahamanderson.mcpagent.mcp;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.grahamanderson.mcpagent.tools.Tool;
import dev.grahamanderson.mcpagent.tools.ToolRegistry;
import dev.grahamanderson.mcpagent.tools.ToolResult;
import io.modelcontextprotocol.server.McpServer;
import io.modelcontextprotocol.server.McpStatelessServerFeatures.SyncToolSpecification;
import io.modelcontextprotocol.server.McpStatelessSyncServer;
import io.modelcontextprotocol.server.transport.DefaultServerTransportSecurityValidator;
import io.modelcontextprotocol.server.transport.HttpServletStatelessServerTransport;
import io.modelcontextprotocol.spec.McpSchema;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.servlet.ServletRegistrationBean;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.List;
import java.util.Map;

/**
 * Publishes {@link ToolRegistry} as a real MCP server over stateless Streamable HTTP at
 * {@code /mcp}, using the official SDK. Stateless fits a free-tier host: a restart or cold start
 * can't strand a client on a session that no longer exists.
 */
@Configuration
public class McpServerConfig {

    private static final String ENDPOINT = "/mcp";
    private static final int MAX_REQUEST_BYTES = 1024 * 1024;

    private final ObjectMapper json = new ObjectMapper();

    @Bean
    public HttpServletStatelessServerTransport mcpTransport(@Value("${mcp.allowed-origins}") List<String> allowedOrigins) {
        return HttpServletStatelessServerTransport.builder()
                .messageEndpoint(ENDPOINT)
                .maxRequestSize(MAX_REQUEST_BYTES)
                // The MCP spec requires checking Origin, and the SDK's default is to skip it.
                .securityValidator(DefaultServerTransportSecurityValidator.builder()
                        .allowedOrigins(allowedOrigins)
                        .build())
                .build();
    }

    @Bean(destroyMethod = "close")
    public McpStatelessSyncServer mcpServer(HttpServletStatelessServerTransport transport, ToolRegistry registry) {
        return McpServer.sync(transport)
                .serverInfo("spring-mcp-agent", "0.1.0")
                .capabilities(McpSchema.ServerCapabilities.builder().tools(false).build())
                .tools(registry.all().stream().map(tool -> toSpecification(tool, registry)).toList())
                .build();
    }

    @Bean
    public ServletRegistrationBean<HttpServletStatelessServerTransport> mcpServlet(
            HttpServletStatelessServerTransport transport) {
        return new ServletRegistrationBean<>(transport, ENDPOINT);
    }

    private SyncToolSpecification toSpecification(Tool tool, ToolRegistry registry) {
        McpSchema.Tool published = McpSchema.Tool.builder()
                .name(tool.name())
                .description(tool.description())
                // Round-trip through Jackson: the tools declare schema arrays as String[], and
                // the SDK's schema validation expects plain JSON types.
                .inputSchema(json.convertValue(tool.inputSchema(), new TypeReference<Map<String, Object>>() {}))
                .build();
        return SyncToolSpecification.builder()
                .tool(published)
                .callHandler((context, request) -> toCallResult(registry.invokeSafely(tool.name(), request.arguments())))
                .build();
    }

    private McpSchema.CallToolResult toCallResult(ToolResult result) {
        return McpSchema.CallToolResult.builder()
                .addTextContent(result.ok() ? toJson(result.content()) : result.error())
                .isError(!result.ok())
                .build();
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Tool result is not serializable", e);
        }
    }
}
