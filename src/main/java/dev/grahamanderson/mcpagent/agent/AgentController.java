package dev.grahamanderson.mcpagent.agent;

import dev.grahamanderson.mcpagent.tools.ToolResult;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Streaming agent (the MCP consumer). Emits the agent's reasoning as Server-Sent
 * Events so a browser can render tool calls and tokens in real time:
 * {@code status -> tool_call -> tool_result -> token* -> done}.
 */
@RestController
@RequestMapping("/api/agent")
public class AgentController {

    private static final long STREAM_TIMEOUT_MS = 60_000;

    private final AgentRunner runner;
    private final ExecutorService executor = Executors.newCachedThreadPool();

    public AgentController(AgentRunner runner) {
        this.runner = runner;
    }

    @GetMapping(value = "/chat", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter chat(@RequestParam("message") String message) {
        SseEmitter emitter = new SseEmitter(STREAM_TIMEOUT_MS);
        executor.execute(() -> runAgent(message, emitter));
        return emitter;
    }

    private void runAgent(String message, SseEmitter emitter) {
        try {
            emitter.send(SseEmitter.event().name("status").data(Map.of("state", "planning")));

            AgentRunner.Outcome outcome = runner.run(message, new AgentEvents() {
                @Override
                public void toolCall(String tool, Map<String, Object> args) throws IOException {
                    emitter.send(SseEmitter.event().name("tool_call").data(Map.of("tool", tool, "args", args)));
                }

                @Override
                public void toolResult(String tool, ToolResult result) throws IOException {
                    // Build with a null-tolerant map: on success error() is null, on
                    // failure content() is null — Map.of() would throw NPE on either.
                    Map<String, Object> payload = new HashMap<>();
                    payload.put("tool", tool);
                    payload.put("ok", result.ok());
                    payload.put("content", result.content());
                    payload.put("error", result.error());
                    emitter.send(SseEmitter.event().name("tool_result").data(payload));
                }

                @Override
                public void token(String text) throws IOException {
                    emitter.send(SseEmitter.event().name("token").data(text));
                }
            });

            Map<String, Object> done = new HashMap<>();
            done.put("usedTool", outcome.usedTool());
            done.put("engine", outcome.engine().name().toLowerCase());
            done.put("notice", outcome.notice());
            emitter.send(SseEmitter.event().name("done").data(done));
            emitter.complete();
        } catch (Exception e) {
            // Any failure (I/O, interruption, serialization) must complete the
            // emitter — otherwise the SSE connection hangs until it times out.
            if (e instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            emitter.completeWithError(e);
        }
    }
}
