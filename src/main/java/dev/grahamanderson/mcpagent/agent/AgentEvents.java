package dev.grahamanderson.mcpagent.agent;

import dev.grahamanderson.mcpagent.tools.ToolResult;

import java.io.IOException;
import java.util.Map;

/** What happens during an agent turn, in order. Each transport decides how to deliver it. */
public interface AgentEvents {

    void toolCall(String tool, Map<String, Object> args) throws IOException;

    void toolResult(String tool, ToolResult result) throws IOException;

    void token(String text) throws IOException;
}
