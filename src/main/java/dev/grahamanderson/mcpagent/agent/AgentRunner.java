package dev.grahamanderson.mcpagent.agent;

import com.anthropic.errors.AnthropicException;
import dev.grahamanderson.mcpagent.tools.ToolResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.util.Map;

/**
 * Runs a turn on Claude when it's available and on the deterministic planner when it isn't: no
 * key, daily budget spent, message too long, or an API failure. The result says which one ran, so
 * the UI never presents the planner's canned answers as model output.
 */
@Service
public class AgentRunner {

    public enum Engine { CLAUDE, DEMO }

    public record Outcome(Engine engine, boolean usedTool, String notice) {
    }

    static final int MAX_MESSAGE_LENGTH = 1000;

    private static final Logger log = LoggerFactory.getLogger(AgentRunner.class);

    private final AgentService planner;
    private final ClaudeAgent claude;
    private final DailyBudget budget;

    @Autowired
    public AgentRunner(AgentService planner, ObjectProvider<ClaudeAgent> claude, DailyBudget budget) {
        this(planner, claude.getIfAvailable(), budget);
    }

    AgentRunner(AgentService planner, ClaudeAgent claude, DailyBudget budget) {
        this.planner = planner;
        this.claude = claude;
        this.budget = budget;
    }

    public boolean claudeConfigured() {
        return claude != null;
    }

    public Outcome run(String message, AgentEvents events) throws IOException, InterruptedException {
        if (claude == null) {
            return runPlanner(message, events, "Demo mode: no API key is configured, so a rule-based planner answered.");
        }
        if (message.length() > MAX_MESSAGE_LENGTH) {
            return runPlanner(message, events, "That message is too long for the live model, so a rule-based planner answered.");
        }
        if (!budget.tryAcquire()) {
            return runPlanner(message, events, "Today's live model budget is used up, so a rule-based planner answered.");
        }

        boolean[] streamedText = {false};
        AgentEvents tracking = new AgentEvents() {
            @Override
            public void toolCall(String tool, Map<String, Object> args) throws IOException {
                events.toolCall(tool, args);
            }

            @Override
            public void toolResult(String tool, ToolResult result) throws IOException {
                events.toolResult(tool, result);
            }

            @Override
            public void token(String text) throws IOException {
                streamedText[0] = true;
                events.token(text);
            }
        };

        try {
            return new Outcome(Engine.CLAUDE, claude.run(message, tracking), null);
        } catch (AnthropicException | ClaudeAgent.Declined e) {
            log.warn("Claude request failed: {}", e.getMessage());
            if (streamedText[0]) {
                // Answering again would splice a second answer onto the partial one.
                events.token("\n\n(The model stopped before finishing this answer.)");
                return new Outcome(Engine.CLAUDE, false, "The live model stopped partway through.");
            }
            return runPlanner(message, events, "The live model is unavailable right now, so a rule-based planner answered.");
        }
    }

    private Outcome runPlanner(String message, AgentEvents events, String notice)
            throws IOException, InterruptedException {
        AgentService.Plan plan = planner.plan(message);
        ToolResult result = null;
        if (plan.usesTool()) {
            events.toolCall(plan.toolName(), plan.args());
            result = planner.invoke(plan);
            events.toolResult(plan.toolName(), result);
        }
        TokenStream.emit(planner.compose(message, plan, result), events::token);
        return new Outcome(Engine.DEMO, plan.usesTool(), notice);
    }
}
