package dev.grahamanderson.mcpagent.agent;

import com.anthropic.client.AnthropicClient;
import com.fasterxml.jackson.databind.JsonNode;
import dev.grahamanderson.mcpagent.tools.ToolRegistry;
import dev.grahamanderson.mcpagent.tools.ToolResult;
import dev.grahamanderson.mcpagent.tools.impl.CalculatorTool;
import dev.grahamanderson.mcpagent.tools.impl.CustomerLookupTool;
import dev.grahamanderson.mcpagent.tools.impl.WeatherTool;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static dev.grahamanderson.mcpagent.agent.FakeAnthropic.text;
import static dev.grahamanderson.mcpagent.agent.FakeAnthropic.thinking;
import static dev.grahamanderson.mcpagent.agent.FakeAnthropic.tool;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class ClaudeAgentTest {

    private static class Recorder implements AgentEvents {
        final List<String> log = new ArrayList<>();
        final StringBuilder answer = new StringBuilder();

        @Override
        public void toolCall(String name, Map<String, Object> args) {
            log.add("call:" + name);
        }

        @Override
        public void toolResult(String name, ToolResult result) {
            log.add("result:" + name + ":" + result.ok());
        }

        @Override
        public void token(String value) {
            answer.append(value);
        }
    }

    private final ToolRegistry registry =
            new ToolRegistry(List.of(new CalculatorTool(), new CustomerLookupTool(), new WeatherTool()));
    private final AgentService planner = new AgentService(registry);
    private final Recorder events = new Recorder();

    private FakeAnthropic fake;
    private AnthropicClient client;
    private ClaudeAgent claude;

    @BeforeEach
    void start() throws IOException {
        fake = new FakeAnthropic();
        client = fake.client();
        claude = new ClaudeAgent(client, registry, "test-model");
    }

    @AfterEach
    void stop() {
        client.close();
        fake.close();
    }

    private AgentRunner runner(int dailyLimit) {
        return new AgentRunner(planner, claude, new DailyBudget(dailyLimit, Clock.systemUTC()));
    }

    @Test
    void streamsTextWithoutCallingTools() throws Exception {
        fake.stream("end_turn", thinking("easy", "sig"), text("Hello there."));

        boolean usedTool = claude.run("hi", events);

        assertThat(usedTool).isFalse();
        assertThat(events.answer).hasToString("Hello there.");
        assertThat(events.log).isEmpty();
        assertThat(fake.requests()).hasSize(1);
    }

    @Test
    void publishesRegistryToolsWithTheirSchemas() throws Exception {
        fake.stream("end_turn", text("ok"));

        claude.run("hi", events);

        JsonNode request = fake.requests().get(0);
        assertThat(request.get("model").asText()).isEqualTo("test-model");
        assertThat(request.get("stream").asBoolean()).isTrue();
        assertThat(request.get("output_config").get("effort").asText()).isEqualTo("low");
        assertThat(request.get("tools")).hasSize(3);
        for (JsonNode published : request.get("tools")) {
            Map<String, Object> schema = registry.get(published.get("name").asText()).inputSchema();
            assertThat(published.get("input_schema").get("properties").size())
                    .isEqualTo(((Map<?, ?>) schema.get("properties")).size());
            assertThat(published.get("input_schema").get("required").size()).isPositive();
            if (published.get("name").asText().equals("calculate")) {
                assertThat(published.get("input_schema").get("properties").get("op").get("enum")).hasSize(4);
            }
        }
    }

    @Test
    void runsToolAndReturnsResultWithAssistantTurnIntact() throws Exception {
        fake.stream("tool_use", thinking("need math", "sig-abc"), tool("toolu_1", "calculate", "{\"a\":12,\"b\":8,\"op\":\"multiply\"}"))
                .stream("end_turn", text("It's 96."));

        boolean usedTool = claude.run("What is 12 * 8?", events);

        assertThat(usedTool).isTrue();
        assertThat(events.log).containsExactly("call:calculate", "result:calculate:true");
        assertThat(events.answer).hasToString("It's 96.");

        JsonNode messages = fake.requests().get(1).get("messages");
        assertThat(messages).hasSize(3);
        JsonNode assistant = messages.get(1);
        assertThat(assistant.get("role").asText()).isEqualTo("assistant");
        assertThat(assistant.get("content").get(0).get("type").asText()).isEqualTo("thinking");
        assertThat(assistant.get("content").get(0).get("signature").asText()).isEqualTo("sig-abc");
        JsonNode result = messages.get(2).get("content").get(0);
        assertThat(result.get("type").asText()).isEqualTo("tool_result");
        assertThat(result.get("tool_use_id").asText()).isEqualTo("toolu_1");
        assertThat(result.get("content").asText()).contains("96");
    }

    @Test
    void answersParallelToolCallsInOneUserMessage() throws Exception {
        fake.stream("tool_use",
                        tool("toolu_1", "calculate", "{\"a\":1,\"b\":1,\"op\":\"add\"}"),
                        tool("toolu_2", "lookup_customer", "{\"id\":\"C-1001\"}"))
                .stream("end_turn", text("Done."));

        claude.run("both please", events);

        JsonNode messages = fake.requests().get(1).get("messages");
        assertThat(messages).hasSize(3);
        JsonNode results = messages.get(2).get("content");
        assertThat(results).hasSize(2);
        assertThat(results.get(0).get("tool_use_id").asText()).isEqualTo("toolu_1");
        assertThat(results.get(1).get("tool_use_id").asText()).isEqualTo("toolu_2");
    }

    @Test
    void unknownToolGoesBackToClaudeAsAnError() throws Exception {
        fake.stream("tool_use", tool("toolu_1", "delete_everything", "{}"))
                .stream("end_turn", text("I can't do that."));

        claude.run("delete it", events);

        assertThat(events.log).containsExactly("call:delete_everything", "result:delete_everything:false");
        JsonNode result = fake.requests().get(1).get("messages").get(2).get("content").get(0);
        assertThat(result.get("is_error").asBoolean()).isTrue();
        assertThat(result.get("content").asText()).contains("delete_everything");
    }

    @Test
    void badArgumentsGoBackToClaudeAsAnError() throws Exception {
        fake.stream("tool_use", tool("toolu_1", "calculate", "{\"a\":\"not a number\"}"))
                .stream("end_turn", text("Those arguments were wrong."));

        claude.run("add", events);

        assertThat(events.log).containsExactly("call:calculate", "result:calculate:false");
        JsonNode result = fake.requests().get(1).get("messages").get(2).get("content").get(0);
        assertThat(result.get("is_error").asBoolean()).isTrue();
    }

    @Test
    void stopsAfterTooManyToolTurns() throws Exception {
        fake.stream("tool_use", tool("toolu_1", "calculate", "{\"a\":1,\"b\":1,\"op\":\"add\"}"));

        claude.run("loop forever", events);

        assertThat(fake.requests()).hasSize(5);
        assertThat(events.answer.toString()).contains("too many tool calls");
    }

    @Test
    void disconnectedClientStopsTheTurnInsteadOfFallingBack() throws Exception {
        fake.stream("end_turn", text("Hello"));
        AgentEvents gone = new Recorder() {
            @Override
            public void token(String value) {
                sneak(new IOException("broken pipe"));
            }

            @SuppressWarnings("unchecked")
            private <E extends Throwable> void sneak(Throwable e) throws E {
                throw (E) e;
            }
        };

        assertThatThrownBy(() -> runner(10).run("hi", gone)).isInstanceOf(IOException.class);
        assertThat(fake.requests()).hasSize(1);
    }

    @Test
    void runnerReportsClaudeWhenItAnswers() throws Exception {
        fake.stream("end_turn", text("Hi."));

        AgentRunner.Outcome outcome = runner(10).run("hi", events);

        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.CLAUDE);
        assertThat(outcome.notice()).isNull();
    }

    @Test
    void apiFailureFallsBackToPlanner() throws Exception {
        fake.fail(500);

        AgentRunner.Outcome outcome = runner(10).run("What is 12 * 8?", events);

        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.DEMO);
        assertThat(outcome.notice()).contains("unavailable");
        assertThat(events.log).containsExactly("call:calculate", "result:calculate:true");
        assertThat(events.answer.toString()).contains("96");
    }

    @Test
    void refusalFallsBackToPlanner() throws Exception {
        fake.stream("refusal");

        AgentRunner.Outcome outcome = runner(10).run("What is 12 * 8?", events);

        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.DEMO);
        assertThat(events.answer.toString()).contains("96");
    }

    @Test
    void failureAfterTextDoesNotSpliceInASecondAnswer() throws Exception {
        fake.rawStream(FakeAnthropic.open()
                + FakeAnthropic.event("content_block_start", "{\"type\":\"content_block_start\",\"index\":0,\"content_block\":{\"type\":\"text\",\"text\":\"\"}}")
                + FakeAnthropic.event("content_block_delta", "{\"type\":\"content_block_delta\",\"index\":0,\"delta\":{\"type\":\"text_delta\",\"text\":\"The answer is\"}}")
                + FakeAnthropic.event("error", "{\"type\":\"error\",\"error\":{\"type\":\"overloaded_error\",\"message\":\"Overloaded\"}}"));

        AgentRunner.Outcome outcome = runner(10).run("What is 12 * 8?", events);

        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.CLAUDE);
        assertThat(outcome.notice()).contains("partway");
        assertThat(events.answer.toString()).startsWith("The answer is").doesNotContain("96");
        assertThat(events.log).isEmpty();
    }

    @Test
    void exhaustedBudgetNeverCallsTheApi() throws Exception {
        fake.stream("end_turn", text("Hi."));
        AgentRunner runner = runner(1);
        runner.run("first", new Recorder());

        AgentRunner.Outcome outcome = runner.run("What is 12 * 8?", events);

        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.DEMO);
        assertThat(outcome.notice()).contains("budget");
        assertThat(fake.requests()).hasSize(1);
    }

    @Test
    void overlongMessageNeverCallsTheApi() throws Exception {
        AgentRunner.Outcome outcome = runner(10).run("x".repeat(AgentRunner.MAX_MESSAGE_LENGTH + 1), events);

        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.DEMO);
        assertThat(fake.requests()).isEmpty();
    }

    @Test
    void noKeyMeansPlannerOnly() throws Exception {
        AgentRunner runner = new AgentRunner(planner, (ClaudeAgent) null, new DailyBudget(10, Clock.systemUTC()));

        AgentRunner.Outcome outcome = runner.run("What is 12 * 8?", events);

        assertThat(runner.claudeConfigured()).isFalse();
        assertThat(outcome.engine()).isEqualTo(AgentRunner.Engine.DEMO);
        assertThat(outcome.notice()).contains("no API key");
    }

    @Test
    void budgetResetsTheNextDay() {
        Instant monday = Instant.parse("2026-11-02T23:00:00Z");
        DailyBudget today = new DailyBudget(1, Clock.fixed(monday, ZoneOffset.UTC));
        assertThat(today.tryAcquire()).isTrue();
        assertThat(today.tryAcquire()).isFalse();

        MutableClock clock = new MutableClock(monday);
        DailyBudget rolling = new DailyBudget(1, clock);
        assertThat(rolling.tryAcquire()).isTrue();
        assertThat(rolling.tryAcquire()).isFalse();
        clock.now = monday.plusSeconds(3600 * 2);
        assertThat(rolling.tryAcquire()).isTrue();
    }

    private static final class MutableClock extends Clock {
        Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(java.time.ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
