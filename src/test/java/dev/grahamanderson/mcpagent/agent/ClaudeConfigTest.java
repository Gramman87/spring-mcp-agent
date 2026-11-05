package dev.grahamanderson.mcpagent.agent;

import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

class ClaudeConfigTest {

    @Nested
    @SpringBootTest
    class WithoutAKey {
        @Autowired
        AgentRunner runner;

        @Test
        void usesThePlanner() {
            assertThat(runner.claudeConfigured()).isFalse();
        }
    }

    @Nested
    @SpringBootTest(properties = "agent.claude.api-key=test-key")
    class WithAKey {
        @Autowired
        AgentRunner runner;

        @Test
        void usesClaude() {
            assertThat(runner.claudeConfigured()).isTrue();
        }
    }
}
