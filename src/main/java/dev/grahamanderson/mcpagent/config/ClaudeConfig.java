package dev.grahamanderson.mcpagent.config;

import com.anthropic.client.AnthropicClient;
import com.anthropic.client.okhttp.AnthropicOkHttpClient;
import dev.grahamanderson.mcpagent.agent.ClaudeAgent;
import dev.grahamanderson.mcpagent.agent.DailyBudget;
import dev.grahamanderson.mcpagent.tools.ToolRegistry;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.time.Clock;
import java.time.Duration;

@Configuration
public class ClaudeConfig {

    @Bean
    public DailyBudget dailyBudget(@Value("${agent.claude.daily-limit}") int limit) {
        return new DailyBudget(limit, Clock.systemUTC());
    }

    /** Only exists with a key. Without one, the agent runs entirely on the deterministic planner. */
    @Bean(destroyMethod = "close")
    @ConditionalOnExpression("!'${agent.claude.api-key:}'.isBlank()")
    public AnthropicClient anthropicClient(@Value("${agent.claude.api-key}") String apiKey) {
        return AnthropicOkHttpClient.builder().apiKey(apiKey).timeout(Duration.ofSeconds(30)).build();
    }

    @Bean
    @ConditionalOnExpression("!'${agent.claude.api-key:}'.isBlank()")
    public ClaudeAgent claudeAgent(AnthropicClient client, ToolRegistry registry,
                                   @Value("${agent.claude.model}") String model) {
        return new ClaudeAgent(client, registry, model);
    }
}
