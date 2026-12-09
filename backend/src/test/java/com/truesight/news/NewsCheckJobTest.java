package com.truesight.news;

import com.truesight.common.DatabaseLock;
import com.truesight.config.LongWork;
import com.truesight.report.SecClient;
import com.truesight.support.NoTransactions;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A news check that stops on an error never leaves its portfolio on Checking: the server is still running, so nothing
 * else would ever end the check, and Check News would be refused until the next restart.
 */
class NewsCheckJobTest {

    private final NewsCheckService service = mock(NewsCheckService.class);
    private final NewsCheckJob job = new NewsCheckJob(service, mock(NewsClient.class), mock(SecClient.class),
            mock(NewsCheckStepRunner.class), mock(DatabaseLock.class), new NoTransactions(), new LongWork(4));

    @Test
    void aCheckThatStopsOnAnUnexpectedFailureIsMarkedFailed() {
        when(service.roundsFor(7L)).thenThrow(new IllegalStateException("The database could not be reached."));

        job.run(7L);

        verify(service).fail(7L, NewsCheckJob.COULD_NOT_CHECK);
    }

    @Test
    void aCheckThatStopsOnAnErrorSuchAsRunningOutOfMemoryIsMarkedFailedToo() {
        when(service.roundsFor(7L)).thenThrow(new StackOverflowError());

        assertThatThrownBy(() -> job.run(7L)).isInstanceOf(StackOverflowError.class);

        verify(service).fail(7L, NewsCheckJob.COULD_NOT_CHECK);
    }

    @Test
    void failingToMarkTheCheckFailedDoesNotHideTheFirstFailureBehindASecondOne() {
        when(service.roundsFor(7L)).thenThrow(new IllegalStateException("The database could not be reached."));
        doThrow(new IllegalStateException("The database could not be reached.")).when(service).fail(anyLong(), any());

        assertThatCode(() -> job.run(7L)).doesNotThrowAnyException();
    }
}
