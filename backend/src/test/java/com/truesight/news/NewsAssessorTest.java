package com.truesight.news;

import com.truesight.ai.AiAnswer;
import com.truesight.ai.AiCallLog;
import com.truesight.ai.AiRequest;
import com.truesight.relationship.GeminiClient;
import com.truesight.support.Examples;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NewsAssessorTest {

    @Test
    void aSingleBatchWorkerJudgesEachBatchOneAtATime() {
        NewsCheckService newsCheck = mock(NewsCheckService.class);
        NewsArticleRepository articles = mock(NewsArticleRepository.class);
        NewsAssessmentRepository assessments = mock(NewsAssessmentRepository.class);
        GeminiClient gemini = mock(GeminiClient.class);
        AiCallLog calls = mock(AiCallLog.class);

        // Saved articles have ids, and the assessor claims each one by its id.
        AtomicLong nextId = new AtomicLong(1);
        List<NewsArticle> sample = new GoogleNewsParser().parse(Examples.googleNewsTsmc()).stream()
                .map(item -> new NewsArticle(1L, item.url(), item.title(), item.source(), item.publishedAt()))
                .peek(article -> ReflectionTestUtils.setField(article, "id", nextId.getAndIncrement()))
                .toList();
        when(newsCheck.companiesFor(1L))
                .thenReturn(List.of(new NewsCheckService.NewsCompany(1L, "Taiwan Semiconductor Manufacturing", null)));
        when(articles.findUnassessedByCompanyIdIn(anyCollection(), any())).thenReturn(sample);

        AtomicInteger running = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        when(gemini.generate(any(AiRequest.class), any())).thenAnswer(call -> {
            maximum.accumulateAndGet(running.incrementAndGet(), Math::max);
            try {
                Thread.sleep(40);
                return new AiAnswer(Examples.geminiNewsAssessment(), null);
            } finally {
                running.decrementAndGet();
            }
        });

        ExecutorService oneWorker = Executors.newSingleThreadExecutor();
        try {
            NewsAssessor assessor = new NewsAssessor(newsCheck, articles, assessments, gemini, calls, oneWorker, tryLockAlwaysFree(), new com.truesight.support.NoTransactions(), new com.truesight.config.LongWork(4));
            assessor.run(1L);

            assertThat(sample.size()).isGreaterThan(20);
            assertThat(maximum.get()).isEqualTo(1);
            verify(gemini, times((sample.size() + NewsAssessor.BATCH_SIZE - 1) / NewsAssessor.BATCH_SIZE))
                    .generate(any(AiRequest.class), any());
        } finally {
            oneWorker.shutdownNow();
        }
    }

    private static com.truesight.common.DatabaseLock tryLockAlwaysFree() {
        com.truesight.common.DatabaseLock lock = mock(com.truesight.common.DatabaseLock.class);
        when(lock.tryLock(org.mockito.ArgumentMatchers.anyString())).thenReturn(true);
        return lock;
    }
}
