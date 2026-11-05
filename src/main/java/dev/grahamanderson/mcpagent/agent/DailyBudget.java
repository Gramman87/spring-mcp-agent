package dev.grahamanderson.mcpagent.agent;

import java.time.Clock;
import java.time.LocalDate;

/**
 * Caps Claude requests per day, because the demo is public and every request spends real
 * credits. Past the cap the agent keeps working on the deterministic planner. The count lives in
 * memory, so a restart resets it: this limits runaway spend, it isn't billing-grade accounting.
 */
public class DailyBudget {

    private final int limit;
    private final Clock clock;
    private LocalDate day;
    private int used;

    public DailyBudget(int limit, Clock clock) {
        this.limit = limit;
        this.clock = clock;
    }

    public synchronized boolean tryAcquire() {
        LocalDate today = LocalDate.now(clock);
        if (!today.equals(day)) {
            day = today;
            used = 0;
        }
        if (used >= limit) {
            return false;
        }
        used++;
        return true;
    }
}
