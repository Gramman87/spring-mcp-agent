package dev.grahamanderson.mcpagent.agent;

import com.anthropic.client.AnthropicClient;
import com.anthropic.core.JsonValue;
import com.anthropic.core.http.StreamResponse;
import com.anthropic.helpers.MessageAccumulator;
import com.anthropic.models.messages.ContentBlockParam;
import com.anthropic.models.messages.Message;
import com.anthropic.models.messages.MessageCreateParams;
import com.anthropic.models.messages.MessageParam;
import com.anthropic.models.messages.OutputConfig;
import com.anthropic.models.messages.RawMessageStreamEvent;
import com.anthropic.models.messages.StopReason;
import com.anthropic.models.messages.Tool;
import com.anthropic.models.messages.ToolResultBlockParam;
import com.anthropic.models.messages.ToolUseBlock;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.grahamanderson.mcpagent.tools.ToolRegistry;
import dev.grahamanderson.mcpagent.tools.ToolResult;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * The real agent loop: Claude picks tools from the same {@link ToolRegistry} the MCP surface
 * publishes, this class runs them, and Claude answers from the results as tokens stream back.
 */
public class ClaudeAgent {

    /** Thrown when Claude declines the request, so the caller can fall back. */
    public static class Declined extends RuntimeException {
        public Declined() {
            super("Claude declined the request");
        }
    }

    // Spending limits for a public demo. A single question never needs more than this.
    private static final long MAX_TOKENS = 4096;
    private static final int MAX_TURNS = 5;

    private static final String SYSTEM_PROMPT = """
            You are the agent in a demo of a Spring Boot tool server. Use the tools to answer \
            questions about arithmetic, customer accounts, and weather. Answer only from what the \
            tools return, and say so plainly when they can't answer something. All the data is \
            fictional demo data. Keep answers to a sentence or two.""";

    private final AnthropicClient client;
    private final ToolRegistry registry;
    private final String model;
    private final ObjectMapper json = new ObjectMapper();

    public ClaudeAgent(AnthropicClient client, ToolRegistry registry, String model) {
        this.client = client;
        this.registry = registry;
        this.model = model;
    }

    /** Runs one turn and reports whether a tool was used. */
    public boolean run(String userMessage, AgentEvents events) throws IOException {
        MessageCreateParams.Builder request = MessageCreateParams.builder()
                .model(model)
                .maxTokens(MAX_TOKENS)
                .system(SYSTEM_PROMPT)
                .outputConfig(OutputConfig.builder().effort(OutputConfig.Effort.LOW).build())
                .addUserMessage(userMessage);
        registry.all().forEach(tool -> request.addTool(toClaudeTool(tool)));

        boolean usedTool = false;
        try {
            for (int turn = 0; turn < MAX_TURNS; turn++) {
                Message reply = streamReply(request.build(), events);
                StopReason stop = reply.stopReason().orElse(StopReason.END_TURN);
                if (stop.equals(StopReason.REFUSAL)) {
                    throw new Declined();
                }
                if (!stop.equals(StopReason.TOOL_USE)) {
                    return usedTool;
                }
                usedTool = true;
                request.addMessage(reply);
                request.addMessage(runTools(reply, events));
            }
        } catch (UncheckedIOException e) {
            throw e.getCause();
        }
        events.token("\n\nI stopped here because this question took too many tool calls.");
        return usedTool;
    }

    private Message streamReply(MessageCreateParams params, AgentEvents events) {
        MessageAccumulator accumulator = MessageAccumulator.create();
        try (StreamResponse<RawMessageStreamEvent> stream = client.messages().createStreaming(params)) {
            stream.stream().peek(accumulator::accumulate)
                    .flatMap(event -> event.contentBlockDelta().stream())
                    .flatMap(delta -> delta.delta().text().stream())
                    .forEach(text -> {
                        try {
                            events.token(text.text());
                        } catch (IOException e) {
                            // The browser went away. Unwinding closes the stream and stops the spend.
                            throw new UncheckedIOException(e);
                        }
                    });
        }
        return accumulator.message();
    }

    // Every result goes back in one user message, which is how Claude expects parallel calls answered.
    private MessageParam runTools(Message reply, AgentEvents events) {
        List<ContentBlockParam> results = new ArrayList<>();
        reply.content().forEach(block -> block.toolUse().ifPresent(use -> {
            try {
                results.add(ContentBlockParam.ofToolResult(runTool(use, events)));
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
        }));
        return MessageParam.ofUserOfContentBlockParams(results);
    }

    private ToolResultBlockParam runTool(ToolUseBlock use, AgentEvents events) throws IOException {
        Map<String, Object> args = use._input().convert(new TypeReference<Map<String, Object>>() {});
        if (args == null) {
            args = Map.of();
        }
        events.toolCall(use.name(), args);
        ToolResult result = invokeSafely(use.name(), args);
        events.toolResult(use.name(), result);
        return ToolResultBlockParam.builder()
                .toolUseId(use.id())
                .content(result.ok() ? toJson(result.content()) : result.error())
                .isError(!result.ok())
                .build();
    }

    // A wrong tool name or argument goes back to Claude as an error it can read and correct.
    private ToolResult invokeSafely(String name, Map<String, Object> args) {
        if (!registry.has(name)) {
            return ToolResult.error("Unknown tool: " + name);
        }
        try {
            return registry.invoke(name, args);
        } catch (RuntimeException e) {
            return ToolResult.error("Invalid arguments: " + e.getMessage());
        }
    }

    private String toJson(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Tool result is not serializable", e);
        }
    }

    private static Tool toClaudeTool(dev.grahamanderson.mcpagent.tools.Tool tool) {
        Map<String, Object> schema = tool.inputSchema();
        Tool.InputSchema.Properties.Builder properties = Tool.InputSchema.Properties.builder();
        if (schema.get("properties") instanceof Map<?, ?> declared) {
            declared.forEach((name, spec) -> properties.putAdditionalProperty(String.valueOf(name), JsonValue.from(spec)));
        }
        Tool.InputSchema.Builder input = Tool.InputSchema.builder().properties(properties.build());
        if (schema.get("required") instanceof String[] required) {
            input.required(Arrays.asList(required));
        } else if (schema.get("required") instanceof List<?> required) {
            input.required(required.stream().map(String::valueOf).toList());
        }
        return Tool.builder().name(tool.name()).description(tool.description()).inputSchema(input.build()).build();
    }
}
