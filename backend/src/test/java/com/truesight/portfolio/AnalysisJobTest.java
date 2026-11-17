package com.truesight.portfolio;

import com.truesight.relationship.HighlightJob;
import com.truesight.relationship.NameSearchJob;
import com.truesight.relationship.SecondCheckPassService;
import com.truesight.report.FigureService;
import com.truesight.report.SupplierReader;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AnalysisJobTest {

    /** These tests are about running holdings side by side; a mock has no report to second-check. */
    private final SecondCheckPassService secondChecks = mock(SecondCheckPassService.class);

    @Test
    void analyzesManyHoldingsConcurrentlyUpToTheExecutorLimit() throws Exception {
        AnalysisService analysis = mock(AnalysisService.class);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        CountDownLatch firstFourStarted = new CountDownLatch(4);
        CountDownLatch release = new CountDownLatch(1);
        doAnswer(call -> {
            int active = running.incrementAndGet();
            maximum.accumulateAndGet(active, Math::max);
            firstFourStarted.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for release");
            } finally {
                running.decrementAndGet();
            }
            return null;
        }).when(analysis).analyze(anyLong());

        ExecutorService workers = Executors.newFixedThreadPool(4);
        ExecutorService caller = Executors.newSingleThreadExecutor();
        try {
            AnalysisJob job = new AnalysisJob(analysis, secondChecks, workers, mock(HighlightJob.class), mock(SupplierReader.class), mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4));
            Future<?> finished = caller.submit(() -> job.run(List.of(1L, 2L, 3L, 4L, 5L, 6L, 7L, 8L, 9L, 10L)));

            assertThat(firstFourStarted.await(3, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            finished.get(5, TimeUnit.SECONDS);

            assertThat(maximum.get()).isEqualTo(4);
            org.mockito.Mockito.verify(analysis, org.mockito.Mockito.times(10)).analyze(anyLong());
        } finally {
            release.countDown();
            caller.shutdownNow();
            workers.shutdownNow();
        }
    }

    @Test
    void aSingleWorkerKeepsAnalysisSequential() throws Exception {
        AnalysisService analysis = mock(AnalysisService.class);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        doAnswer(call -> {
            maximum.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(30);
            } finally {
                running.decrementAndGet();
            }
            return null;
        }).when(analysis).analyze(anyLong());

        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            new AnalysisJob(analysis, secondChecks, workers, mock(HighlightJob.class), mock(SupplierReader.class), mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4)).run(List.of(1L, 2L, 3L));
            assertThat(maximum.get()).isEqualTo(1);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void startsTheHighlightsPassOnceAHoldingsRelationshipsAreSaved() {
        AnalysisService analysis = mock(AnalysisService.class);
        HighlightJob highlights = mock(HighlightJob.class);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            new AnalysisJob(analysis, secondChecks, workers, highlights, mock(SupplierReader.class), mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4)).run(List.of(1L));

            var order = inOrder(analysis, highlights);
            order.verify(analysis).analyze(1L);
            order.verify(highlights).run();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void readsTheSuppliersOneByOneOnlyAfterTheHoldingIsAnalysed() throws Exception {
        AnalysisService analysis = mock(AnalysisService.class);
        SupplierReader suppliers = mock(SupplierReader.class);
        when(suppliers.waitingFor(1L)).thenReturn(List.of(21L, 22L));
        CountDownLatch bothRead = new CountDownLatch(2);
        doAnswer(call -> {
            bothRead.countDown();
            return null;
        }).when(suppliers).read(anyLong());
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            new AnalysisJob(analysis, secondChecks, workers, mock(HighlightJob.class), suppliers, mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4)).run(List.of(1L));

            assertThat(bothRead.await(3, TimeUnit.SECONDS)).isTrue();
            var order = inOrder(analysis, suppliers);
            order.verify(analysis).analyze(1L);
            order.verify(suppliers).waitingFor(1L);
            order.verify(suppliers).read(21L);
            order.verify(suppliers).read(22L);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void aSupplierThatCannotBeReadIsMarkedFailedAndTheNextIsStillRead() throws Exception {
        AnalysisService analysis = mock(AnalysisService.class);
        SupplierReader suppliers = mock(SupplierReader.class);
        when(suppliers.waitingFor(1L)).thenReturn(List.of(21L, 22L));
        doThrow(new IllegalStateException("The transaction could not be saved.")).when(suppliers).read(21L);
        CountDownLatch secondRead = new CountDownLatch(1);
        doAnswer(call -> {
            secondRead.countDown();
            return null;
        }).when(suppliers).read(22L);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            new AnalysisJob(analysis, secondChecks, workers, mock(HighlightJob.class), suppliers, mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4)).run(List.of(1L));

            assertThat(secondRead.await(3, TimeUnit.SECONDS)).isTrue();
            org.mockito.Mockito.verify(suppliers).fail(21L);
            org.mockito.Mockito.verify(suppliers, org.mockito.Mockito.never()).fail(22L);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void aHoldingWhoseAnalysisStopsOnAnErrorItCouldNotRecordIsMarkedFailedAndTheRestAreStillAnalysed() {
        AnalysisService analysis = mock(AnalysisService.class);
        HighlightJob highlights = mock(HighlightJob.class);
        // What Spring throws when the analysis's transaction was undone underneath it, so its own "Failed" was lost.
        doThrow(new org.springframework.transaction.UnexpectedRollbackException("The transaction was rolled back."))
                .when(analysis).analyze(1L);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            new AnalysisJob(analysis, secondChecks, workers, highlights, mock(SupplierReader.class), mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4)).run(List.of(1L, 2L));

            org.mockito.Mockito.verify(analysis).failIfStillAnalysing(1L);
            org.mockito.Mockito.verify(analysis).analyze(2L);
            org.mockito.Mockito.verify(analysis, org.mockito.Mockito.never()).failIfStillAnalysing(2L);
            // Only the holding that was analysed goes on to its highlights, suppliers and second check.
            org.mockito.Mockito.verify(highlights, org.mockito.Mockito.times(1)).run();
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void aHoldingWhoseAnalysisRunsOutOfMemoryIsMarkedFailedBeforeTheErrorGoesOn() {
        AnalysisService analysis = mock(AnalysisService.class);
        doThrow(new StackOverflowError()).when(analysis).analyze(1L);
        ExecutorService workers = Executors.newSingleThreadExecutor();
        try {
            AnalysisJob job = new AnalysisJob(analysis, secondChecks, workers, mock(HighlightJob.class), mock(SupplierReader.class), mock(FigureService.class), mock(NameSearchJob.class), new com.truesight.config.LongWork(4));

            org.assertj.core.api.Assertions.assertThatThrownBy(() -> job.run(List.of(1L)))
                    .hasCauseInstanceOf(StackOverflowError.class);

            org.mockito.Mockito.verify(analysis).failIfStillAnalysing(1L);
        } finally {
            workers.shutdownNow();
        }
    }
}
