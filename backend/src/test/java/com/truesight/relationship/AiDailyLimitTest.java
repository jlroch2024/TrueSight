package com.truesight.relationship;

import com.truesight.ai.AiCallRepository;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** The limit on all AI calls in a day, whatever they are for. */
class AiDailyLimitTest {

    private final AiCallRepository calls = mock(AiCallRepository.class);
    private final AiDailyLimit limit = new AiDailyLimit(calls, 1500);

    @Test
    void belowTheLimitTheCallGoesAhead() {
        when(calls.countByStartedAtGreaterThanEqual(any())).thenReturn(1499L);

        assertThatCode(limit::requireRoom).doesNotThrowAnyException();
    }

    @Test
    void atTheLimitTheCallIsRefusedAsTheReadingLimitRefusesIt() {
        when(calls.countByStartedAtGreaterThanEqual(any())).thenReturn(1500L);

        assertThatThrownBy(limit::requireRoom)
                .isInstanceOf(ReadingLimit.ReachedException.class)
                .hasMessage(AiDailyLimit.REACHED_MESSAGE);
    }
}
