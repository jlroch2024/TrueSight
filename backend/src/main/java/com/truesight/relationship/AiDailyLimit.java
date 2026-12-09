package com.truesight.relationship;

import com.truesight.ai.AiCallRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;

/**
 * The brake on everything Gemini costs in a day: at most {@code AI_DAILY_CALL_LIMIT} calls of every kind together (1500
 * unless it is set), counted from the AI Audit Trail since midnight UTC. Report reading and name search keep their own,
 * lower limits ({@link ReadingLimit}); this one also covers Ask, news judging, second checks and the rest, which a busy
 * day or a misused account could otherwise run up without end.
 */
@Component
public class AiDailyLimit {

    /** Why the AI was not asked, in the words a user is shown. */
    public static final String REACHED_MESSAGE =
            "TrueSight has used as much AI as it can today. Please try again tomorrow.";

    private final AiCallRepository calls;
    private final int limit;

    public AiDailyLimit(AiCallRepository calls, @Value("${truesight.ai.daily-call-limit:1500}") int limit) {
        this.calls = calls;
        this.limit = limit;
    }

    /**
     * Stops a call once today's limit is reached.
     *
     * @throws ReachedException a {@link ReadingLimit.ReachedException}, so every caller treats it as it treats the
     *                          reading limit: a holding shows the message, and a supplier is left waiting
     */
    public void requireRoom() {
        Instant midnight = LocalDate.now(ZoneOffset.UTC).atStartOfDay(ZoneOffset.UTC).toInstant();
        if (calls.countByStartedAtGreaterThanEqual(midnight) >= limit) {
            throw new ReachedException();
        }
    }

    /** Today's limit on all AI calls is reached. */
    public static class ReachedException extends ReadingLimit.ReachedException {
        public ReachedException() {
            super(REACHED_MESSAGE);
        }
    }
}
