package com.truesight.news;

import com.truesight.company.Company;
import static com.truesight.support.FakeAi.answer;
import com.truesight.ai.AiRequest;
import com.truesight.ai.AiAnswer;
import com.truesight.company.CompanyDirectory;
import com.truesight.company.CompanyRepository;
import com.truesight.portfolio.Holding;
import com.truesight.portfolio.HoldingRepository;
import com.truesight.portfolio.HoldingStatus;
import com.truesight.portfolio.NewsStatus;
import com.truesight.portfolio.Portfolio;
import com.truesight.portfolio.PortfolioRepository;
import com.truesight.relationship.GeminiClient;
import com.truesight.report.SecClient;
import com.truesight.support.Examples;
import com.truesight.support.IntegrationTest;
import com.truesight.support.TestLogins;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Instant;
import java.time.Duration;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Filter Out Noise through the whole app: Check News runs the {@link NewsAssessor} step, which judges each new article
 * once. Gemini is replaced by a fake that gives {@link Examples#geminiNewsAssessment()}, its real answer for the first
 * 20 headlines of {@link Examples#googleNewsTsmc()}, so tests never call Gemini. Google News is replaced too: these
 * tests save the sample's articles themselves, in the order Gemini was sent them.
 */
@IntegrationTest
class NewsAssessorIT {

    private static final String TSMC_CIK = "0001046179";
    private static final JsonMapper JSON = JsonMapper.builder().build();

    @Autowired MockMvc mockMvc;
    @Autowired TestLogins logins;
    @Autowired PortfolioRepository portfolios;
    @Autowired HoldingRepository holdings;
    @Autowired CompanyDirectory companyDirectory;
    @Autowired CompanyRepository companies;
    @Autowired NewsArticleRepository articles;
    @Autowired NewsAssessmentRepository assessments;

    @MockitoBean NewsClient news;
    // A news check also reads each company's 8-Ks: never from the real SEC in a test.
    @MockitoBean SecClient sec;
    @MockitoBean GeminiClient gemini;

    private Company tsmc;

    @BeforeEach
    void startFromTsmcWithNoArticles() {
        reset(news, gemini);
        when(news.search(anyString())).thenReturn(List.of());
        when(gemini.generate(any(AiRequest.class), any())).thenReturn(answer(Examples.geminiNewsAssessment()));
        tsmc = companyDirectory.findOrCreate("Taiwan Semiconductor Manufacturing Company Limited", TSMC_CIK, "TSM",
                List.of());
        articles.deleteByCompanyId(tsmc.getId()); // its assessments go with it
    }

    @Test
    void eachNewArticleGetsExactlyOneAssessmentAndCheckingAgainDoesNotAskGeminiAgain() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        Portfolio portfolio = analysedPortfolio("assess-once@example.com");

        checkNews(portfolio, "assess-once@example.com", NewsStatus.IDLE);
        checkNews(portfolio, "assess-once@example.com", NewsStatus.IDLE);

        assertThat(assessmentsOf(saved)).hasSize(20)
                .extracting(NewsAssessment::getArticleId).doesNotHaveDuplicates();
        verify(gemini, times(1)).generate(any(AiRequest.class), any());
    }

    @Test
    void aHeadlineOlderThanAWeekIsNeverSentToTheAi() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        NewsItem item = new GoogleNewsParser().parse(Examples.googleNewsTsmc()).get(20);
        NewsArticle old = articles.save(new NewsArticle(tsmc.getId(), item.url(), item.title(), item.source(),
                Instant.now().minus(Duration.ofDays(8))));
        Portfolio portfolio = analysedPortfolio("assess-old@example.com");

        checkNews(portfolio, "assess-old@example.com", NewsStatus.IDLE);

        assertThat(assessmentsOf(saved)).hasSize(20);
        assertThat(assessmentsOf(List.of(old))).isEmpty();
        verify(gemini, times(1)).generate(any(AiRequest.class), any());
    }

    @Test
    void anArticleJudgedForOnePortfolioIsSharedWithAnotherWithoutAskingGeminiAgain() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        Portfolio first = analysedPortfolio("assess-shared-a@example.com");
        Portfolio second = analysedPortfolio("assess-shared-b@example.com");

        checkNews(first, "assess-shared-a@example.com", NewsStatus.IDLE);
        checkNews(second, "assess-shared-b@example.com", NewsStatus.IDLE);

        assertThat(assessmentsOf(saved)).hasSize(20);
        verify(gemini, times(1)).generate(any(AiRequest.class), any());
    }

    @Test
    void everyHeadlineInTheSampleGetsTheJudgementInTheSavedGeminiAnswer() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        Portfolio portfolio = analysedPortfolio("assess-sample@example.com");

        checkNews(portfolio, "assess-sample@example.com", NewsStatus.IDLE);

        JsonNode answers = savedAnswers();
        assertThat(answers).hasSize(20);
        Map<Long, NewsAssessment> byArticle = assessmentsByArticle(saved);
        for (JsonNode answer : answers) {
            NewsArticle article = saved.get(answer.path("index").asInt() - 1);
            NewsAssessment assessment = byArticle.get(article.getId());
            assertThat(assessment.isEvent()).isEqualTo(answer.path("isEvent").asBoolean());
            assertThat(assessment.getEventType()).isNull(); // every sample headline is noise
            assertThat(assessment.getSeverity()).isNull();
            assertThat(assessment.getConfidence().name()).isEqualTo(answer.path("confidence").asString());
            assertThat(assessment.getSummary()).isNull();
            assertThat(assessment.getReason()).isEqualTo(answer.path("reason").asString());
        }
    }

    @Test
    void theHeadlinesAreSentNumberedFromOneWithTheirCompanyUsingThePromptAndSchema() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        Portfolio portfolio = analysedPortfolio("assess-prompt@example.com");

        checkNews(portfolio, "assess-prompt@example.com", NewsStatus.IDLE);

        ArgumentCaptor<AiRequest> prompt = ArgumentCaptor.forClass(AiRequest.class);
        verify(gemini).generate(prompt.capture(), eq(NewsAssessor.NEWS_SCHEMA));
        assertThat(prompt.getValue().prompt()).startsWith(NewsAssessor.PROMPT);
        for (int i = 0; i < saved.size(); i++) {
            assertThat(prompt.getValue().prompt())
                    .contains("\n" + (i + 1) + ". [Taiwan Semiconductor Manufacturing] " + saved.get(i).getTitle() + "\n");
        }
    }

    @Test
    void moreThanTwentyNewArticlesAreSentInBatchesOfUpToTwenty() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(25);
        Portfolio portfolio = analysedPortfolio("assess-batches@example.com");

        checkNews(portfolio, "assess-batches@example.com", NewsStatus.IDLE);

        ArgumentCaptor<AiRequest> prompts = ArgumentCaptor.forClass(AiRequest.class);
        verify(gemini, times(2)).generate(prompts.capture(), any());
        List<String> batchPrompts = prompts.getAllValues().stream().map(AiRequest::prompt).toList();
        assertThat(batchPrompts).anySatisfy(prompt -> assertThat(prompt).contains("\n20. [").doesNotContain("\n21. ["));
        assertThat(batchPrompts).anySatisfy(prompt -> assertThat(prompt).contains("\n5. [").doesNotContain("\n6. ["));
        assertThat(assessmentsOf(saved)).hasSize(25);
    }

    @Test
    void judgesSixtyHeadlinesInThreeConcurrentBatchesAndSavesEveryJudgement() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(60);
        Portfolio portfolio = analysedPortfolio("assess-parallel-batches@example.com");
        CountDownLatch threeBatchesStarted = new CountDownLatch(3);
        CountDownLatch release = new CountDownLatch(1);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        when(gemini.generate(any(AiRequest.class), any())).thenAnswer(call -> {
            maximum.accumulateAndGet(running.incrementAndGet(), Math::max);
            threeBatchesStarted.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) throw new AssertionError("Timed out waiting for release");
                return answer(Examples.geminiNewsAssessment());
            } finally {
                running.decrementAndGet();
            }
        });

        ExecutorService requestThread = Executors.newSingleThreadExecutor();
        try {
            Future<?> check = requestThread.submit(() -> {
                try {
                    checkNews(portfolio, "assess-parallel-batches@example.com", NewsStatus.IDLE);
                } catch (Exception exception) {
                    throw new RuntimeException(exception);
                }
            });
            assertThat(threeBatchesStarted.await(3, TimeUnit.SECONDS)).isTrue();
            release.countDown();
            check.get(12, TimeUnit.SECONDS);

            assertThat(maximum.get()).isEqualTo(3);
            assertThat(assessmentsOf(saved)).hasSize(60)
                    .extracting(NewsAssessment::getArticleId).doesNotHaveDuplicates();
            verify(gemini, times(3)).generate(any(AiRequest.class), any());
        } finally {
            release.countDown();
            requestThread.shutdownNow();
        }
    }

    @Test
    void aHeadlineMissingFromGeminisAnswerStaysUnassessedAndIsAssessedByTheNextNewsCheck() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(2);
        Portfolio portfolio = analysedPortfolio("assess-missing@example.com");
        // A hand-made answer that judges headline 1 and leaves out headline 2.
        when(gemini.generate(any(AiRequest.class), any())).thenReturn(gemini(
                "{\"assessments\": [{\"index\": 1, \"isEvent\": false, \"eventType\": \"\", \"severity\": \"\","
                        + " \"confidence\": \"HIGH\", \"summary\": \"\", \"reason\": \"Stock commentary.\"}]}"));

        checkNews(portfolio, "assess-missing@example.com", NewsStatus.IDLE);

        assertThat(assessmentsByArticle(saved)).containsOnlyKeys(saved.get(0).getId());

        when(gemini.generate(any(AiRequest.class), any())).thenReturn(answer(Examples.geminiNewsAssessment()));
        checkNews(portfolio, "assess-missing@example.com", NewsStatus.IDLE);

        assertThat(assessmentsByArticle(saved)).containsOnlyKeys(saved.get(0).getId(), saved.get(1).getId());
        ArgumentCaptor<AiRequest> prompts = ArgumentCaptor.forClass(AiRequest.class);
        verify(gemini, times(2)).generate(prompts.capture(), any());
        assertThat(prompts.getAllValues().get(1).prompt())
                .contains("1. [Taiwan Semiconductor Manufacturing] " + saved.get(1).getTitle())
                .doesNotContain(saved.get(0).getTitle());
    }

    @Test
    void anAnswerNamingAnUnknownEventTypeIsStoredAsNoiseThatCouldNotBeUsed() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(1);
        Portfolio portfolio = analysedPortfolio("assess-unknown-type@example.com");
        when(gemini.generate(any(AiRequest.class), any())).thenReturn(gemini(
                "{\"assessments\": [{\"index\": 1, \"isEvent\": true, \"eventType\": \"ALIEN_INVASION\","
                        + " \"severity\": \"HIGH\", \"confidence\": \"HIGH\", \"summary\": \"Something happened.\","
                        + " \"reason\": \"A reason.\"}]}"));

        checkNews(portfolio, "assess-unknown-type@example.com", NewsStatus.IDLE);

        NewsAssessment assessment = assessmentsOf(saved).getFirst();
        assertThat(assessment.isEvent()).isFalse();
        assertThat(assessment.getEventType()).isNull();
        assertThat(assessment.getReason()).isEqualTo("The AI's answer could not be used.");
    }

    @Test
    void anAnswerThatCannotBeReadIsAskedForOnceMore() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        Portfolio portfolio = analysedPortfolio("assess-ask-again@example.com");
        when(gemini.generate(any(AiRequest.class), any()))
                .thenReturn(gemini("Sorry, I cannot help with that."))
                .thenReturn(answer(Examples.geminiNewsAssessment()));

        checkNews(portfolio, "assess-ask-again@example.com", NewsStatus.IDLE);

        verify(gemini, times(2)).generate(any(AiRequest.class), any());
        assertThat(assessmentsOf(saved)).hasSize(20);
    }

    @Test
    void ifGeminiFailsTheArticlesStayUnassessedThePortfolioSaysSoAndTheNextCheckRetriesThem() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        String email = "assess-gemini-fails@example.com";
        Portfolio portfolio = analysedPortfolio(email);
        when(gemini.generate(any(AiRequest.class), any()))
                .thenThrow(new GeminiClient.GeminiException("The AI could not be reached. Try again later.", null));

        checkNews(portfolio, email, NewsStatus.FAILED);

        assertThat(assessmentsOf(saved)).isEmpty();
        mockMvc.perform(get("/api/portfolios").header("Authorization", logins.bearer(email)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$[0].newsStatus").value("FAILED"))
                .andExpect(jsonPath("$[0].newsStatusReason")
                        .value("The AI could not assess the news. Please try again later."));

        reset(gemini);
        when(gemini.generate(any(AiRequest.class), any())).thenReturn(answer(Examples.geminiNewsAssessment()));
        checkNews(portfolio, email, NewsStatus.IDLE);

        assertThat(assessmentsOf(saved)).hasSize(20);
        assertThat(portfolios.findById(portfolio.getId()).orElseThrow().getNewsStatusReason()).isNull();
    }

    @Test
    void anAnswerThatStillCannotBeReadWhenAskedAgainIsAFailureToo() throws Exception {
        List<NewsArticle> saved = saveSampleArticles(20);
        String email = "assess-unreadable@example.com";
        Portfolio portfolio = analysedPortfolio(email);
        when(gemini.generate(any(AiRequest.class), any())).thenReturn(gemini("Not JSON."));

        checkNews(portfolio, email, NewsStatus.FAILED);

        verify(gemini, times(2)).generate(any(AiRequest.class), any());
        assertThat(assessmentsOf(saved)).isEmpty();
        assertThat(portfolios.findById(portfolio.getId()).orElseThrow().getNewsStatusReason())
                .isEqualTo("The AI could not assess the news. Please try again later.");
    }

    @Test
    void aPortfolioWhoseCompaniesHaveNoNewArticlesDoesNotAskGemini() throws Exception {
        Portfolio portfolio = analysedPortfolio("assess-nothing-new@example.com");

        checkNews(portfolio, "assess-nothing-new@example.com", NewsStatus.IDLE);

        verify(gemini, never()).generate(any(AiRequest.class), any());
    }

    @Test
    void twoPortfoliosJudgeAtTheSameTimeAndAnArticleTheyShareIsJudgedOnce() throws Exception {
        List<NewsItem> sample = new GoogleNewsParser().parse(Examples.googleNewsTsmc());
        // TSMC's three articles are in both portfolios; each portfolio also holds a company with three of its own.
        List<NewsArticle> shared = saveArticles(tsmc, sample.subList(0, 3));
        Company first = companyDirectory.findOrCreate("Judge First " + UUID.randomUUID(), null, null, List.of());
        Company second = companyDirectory.findOrCreate("Judge Second " + UUID.randomUUID(), null, null, List.of());
        List<NewsArticle> firstOwn = saveArticles(first, sample.subList(3, 6));
        List<NewsArticle> secondOwn = saveArticles(second, sample.subList(6, 9));
        String firstEmail = "judge-first@example.com";
        String secondEmail = "judge-second@example.com";
        Portfolio firstPortfolio = portfolioHolding(firstEmail, tsmc, first);
        Portfolio secondPortfolio = portfolioHolding(secondEmail, tsmc, second);

        // Each judging waits for the other to be asking Gemini too. If one check waited for the other to finish, they
        // would never both be asking, and the answer would not come.
        CountDownLatch bothAsking = new CountDownLatch(2);
        List<String> prompts = new CopyOnWriteArrayList<>();
        when(gemini.generate(any(AiRequest.class), any())).thenAnswer(invocation -> {
            AiRequest request = invocation.getArgument(0);
            prompts.add(request.prompt());
            bothAsking.countDown();
            if (!bothAsking.await(10, TimeUnit.SECONDS)) {
                throw new IllegalStateException("One check waited for the other instead of judging at the same time");
            }
            return answer(Examples.geminiNewsAssessment());
        });

        startNewsCheck(firstPortfolio, firstEmail);
        startNewsCheck(secondPortfolio, secondEmail);
        awaitNewsStatus(firstPortfolio, NewsStatus.IDLE);
        awaitNewsStatus(secondPortfolio, NewsStatus.IDLE);

        List<NewsArticle> all = new ArrayList<>(shared);
        all.addAll(firstOwn);
        all.addAll(secondOwn);
        assertThat(assessmentsOf(all)).hasSize(9).extracting(NewsAssessment::getArticleId).doesNotHaveDuplicates();
        assertThat(prompts).hasSize(2);
        // An article in both portfolios was sent to Gemini in one of the two questions, not both.
        for (NewsArticle article : shared) {
            assertThat(prompts.stream().filter(prompt -> prompt.contains(article.getTitle()))).hasSize(1);
        }
        verify(gemini, times(2)).generate(any(AiRequest.class), any());
    }

    /**
     * A sample article's publication time moved so the sample's newest article was published an hour ago, keeping the
     * gaps between them: only the last week's news is judged, and the sample's own dates grow older every day. The
     * sample spans under seven days, so all of it stays inside that week.
     */
    private static Instant recent(Instant publishedAt) {
        Instant newest = new GoogleNewsParser().parse(Examples.googleNewsTsmc()).stream()
                .map(NewsItem::publishedAt).max(Instant::compareTo).orElseThrow();
        return publishedAt.plus(Duration.between(newest, Instant.now().minus(Duration.ofHours(1))));
    }

    private List<NewsArticle> saveArticles(Company company, List<NewsItem> items) {
        articles.deleteByCompanyId(company.getId());
        return items.stream()
                .map(item -> articles.save(new NewsArticle(company.getId(), item.url(), item.title(), item.source(),
                        recent(item.publishedAt()))))
                .toList();
    }

    private Portfolio portfolioHolding(String email, Company... held) {
        Portfolio portfolio = portfolios.save(new Portfolio(logins.user(email).getId(), "Noise Test"));
        for (Company company : held) {
            Holding holding = new Holding(portfolio.getId(), "H" + company.getId(), new BigDecimal("50"));
            holding.setCompanyId(company.getId());
            holding.setStatus(HoldingStatus.DONE);
            holdings.save(holding);
        }
        return portfolio;
    }

    private void startNewsCheck(Portfolio portfolio, String email) throws Exception {
        mockMvc.perform(post("/api/portfolios/{id}/news-check", portfolio.getId())
                        .header("Authorization", logins.bearer(email)))
                .andExpect(status().isAccepted());
    }

    private void awaitNewsStatus(Portfolio portfolio, NewsStatus expected) throws Exception {
        for (int attempt = 0; attempt < 400; attempt++) {
            if (portfolios.findById(portfolio.getId()).orElseThrow().getNewsStatus() == expected) return;
            Thread.sleep(25);
        }
        assertThat(portfolios.findById(portfolio.getId()).orElseThrow().getNewsStatus()).isEqualTo(expected);
    }

    /** The first {@code count} articles of the saved Google News sample, saved for TSMC in order. */
    private List<NewsArticle> saveSampleArticles(int count) {
        List<NewsItem> sample = new GoogleNewsParser().parse(Examples.googleNewsTsmc());
        assertThat(sample).hasSizeGreaterThanOrEqualTo(count);
        return sample.subList(0, count).stream()
                .map(item -> articles.save(new NewsArticle(tsmc.getId(), item.url(), item.title(), item.source(),
                        recent(item.publishedAt()))))
                .toList();
    }

    private Portfolio analysedPortfolio(String email) {
        Portfolio portfolio = portfolios.save(new Portfolio(logins.user(email).getId(), "Noise Test"));
        Holding holding = new Holding(portfolio.getId(), "TSM", new BigDecimal("100"));
        holding.setCompanyId(tsmc.getId());
        holding.setStatus(HoldingStatus.DONE);
        holdings.save(holding);
        return portfolio;
    }

    private void checkNews(Portfolio portfolio, String email, NewsStatus expected) throws Exception {
        mockMvc.perform(post("/api/portfolios/{id}/news-check", portfolio.getId())
                        .header("Authorization", logins.bearer(email)))
                .andExpect(status().isAccepted());
        for (int attempt = 0; attempt < 400; attempt++) {
            if (portfolios.findById(portfolio.getId()).orElseThrow().getNewsStatus() == expected) return;
            Thread.sleep(25);
        }
        assertThat(portfolios.findById(portfolio.getId()).orElseThrow().getNewsStatus()).isEqualTo(expected);
    }

    private List<NewsAssessment> assessmentsOf(List<NewsArticle> saved) {
        return assessments.findByArticleIdIn(saved.stream().map(NewsArticle::getId).toList());
    }

    private Map<Long, NewsAssessment> assessmentsByArticle(List<NewsArticle> saved) {
        return assessmentsOf(saved).stream()
                .collect(java.util.stream.Collectors.toMap(NewsAssessment::getArticleId, a -> a));
    }

    /** The list of 20 judgements inside the saved Gemini answer. */
    private static JsonNode savedAnswers() {
        return JSON.readTree(JSON.readTree(Examples.geminiNewsAssessment())
                .path("candidates").path(0).path("content").path("parts").path(0).path("text").asString()).path("assessments");
    }

    /** A whole Gemini API response whose answer text is {@code answer}. */
    private static AiAnswer gemini(String answer) {
        return answer(JSON.writeValueAsString(Map.of("candidates", List.of(Map.of(
                "content", Map.of("role", "model", "parts", List.of(Map.of("text", answer))))))));
    }
}
