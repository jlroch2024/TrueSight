package com.truesight.news;

import com.truesight.config.LongWork;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import com.truesight.ai.AiAnswer;
import com.truesight.ai.AiPurpose;
import com.truesight.ai.AiRequest;
import com.truesight.common.DatabaseLock;
import com.truesight.company.Company;
import com.truesight.company.CompanyRepository;
import com.truesight.relationship.GeminiClient;
import com.truesight.relationship.Relationship;
import com.truesight.relationship.RelationshipRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/** Writes one analyst-reviewed research suggestion for each newly alerted event. */
@Component
@Order(3)
public class RecommendationWriter implements NewsCheckStep {
    private static final Logger log = LoggerFactory.getLogger(RecommendationWriter.class);
    static final String PROMPT = """
            Give a portfolio manager one practical research step to check or watch based only on the event facts below.
            Write one or two concise sentences. This is research support, never investment advice: do not recommend
            buying, selling or holding securities, give a price target, or suggest changing portfolio allocation.
            Do not use any of these terms as whole words: buy, sell, hold, price target, overweight, underweight.
            Answer JSON only as {"nextStep":"..."}.
            """;
    static final Map<String, Object> SCHEMA = Map.of("type", "OBJECT", "properties",
            Map.of("nextStep", Map.of("type", "STRING")), "required", List.of("nextStep"),
            "propertyOrdering", List.of("nextStep"));
    private static final Pattern FORBIDDEN = Pattern.compile("\\b(buy|sell|hold|price\\s+target|overweight|underweight)\\b",
            Pattern.CASE_INSENSITIVE);

    private final NewsArticleRepository articles;
    private final NewsAssessmentRepository assessments;
    private final AlertRepository alerts;
    private final RecommendationRepository recommendations;
    private final CompanyRepository companies;
    private final RelationshipRepository relationships;
    private final GeminiClient gemini;
    private final ObjectMapper mapper;
    private final DatabaseLock lock;
    private final TransactionTemplate transaction;
    private final LongWork longWork;

    public RecommendationWriter(NewsArticleRepository articles, NewsAssessmentRepository assessments,
                               AlertRepository alerts, RecommendationRepository recommendations,
                               CompanyRepository companies, RelationshipRepository relationships,
                               GeminiClient gemini, ObjectMapper mapper, DatabaseLock lock,
                               PlatformTransactionManager transactions, LongWork longWork) {
        this.longWork = longWork;
        this.articles = articles;
        this.assessments = assessments;
        this.alerts = alerts;
        this.recommendations = recommendations;
        this.companies = companies;
        this.relationships = relationships;
        this.gemini = gemini;
        this.mapper = mapper;
        this.lock = lock;
        this.transaction = transactions == null ? null : new TransactionTemplate(transactions);
    }

    @Override
    public void run(Long portfolioId) {
        List<Alert> portfolioAlerts = alerts.findByPortfolioId(portfolioId);
        Set<Long> articleIds = portfolioAlerts.stream().map(Alert::getArticleId).collect(Collectors.toSet());
        if (articleIds.isEmpty()) return;
        Map<Long, NewsAssessment> judgment = assessments.findByArticleIdIn(articleIds).stream()
                .collect(Collectors.toMap(NewsAssessment::getArticleId, item -> item));
        for (NewsArticle article : articles.findAllById(articleIds)) {
            NewsAssessment assessment = judgment.get(article.getId());
            if (assessment == null) continue;
            // One lock per event (company and type), across every server, so two news checks write only one suggestion.
            String eventKey = article.getCompanyId() + ":" + assessment.getEventType();
            try {
                // A place is taken first: the transaction keeps a database connection until the AI has answered.
                longWork.run(() -> transaction.executeWithoutResult(status -> {
                    lock.lock("event:" + eventKey);
                    if (!eventHasSuggestion(article)) recommendations.save(write(article, assessment));
                }));
            } catch (RuntimeException failure) {
                // Recommendation generation must never fail the news check; absence makes this event eligible next time.
                log.warn("Could not write a recommendation for article {}. It will be retried on the next news check.",
                        article.getId(), failure);
            }
        }
    }

    /** Whether any saved article of this article's event, across all portfolios, already has a suggestion. */
    private boolean eventHasSuggestion(NewsArticle article) {
        List<NewsArticle> companyArticles = articles.findByCompanyIdOrderByPublishedAtDesc(article.getCompanyId());
        List<NewsAssessment> companyAssessments = assessments.findByArticleIdIn(
                companyArticles.stream().map(NewsArticle::getId).toList());
        List<Long> eventArticleIds = NewsEvents.articleIdsOfEventContaining(article.getId(), companyArticles,
                companyAssessments);
        return !recommendations.findByArticleIdIn(eventArticleIds).isEmpty();
    }

    private Recommendation write(NewsArticle article, NewsAssessment assessment) {
        Company company = companies.findById(article.getCompanyId()).orElse(null);
        String companyName = company == null ? "the company" : company.getName();
        List<Relationship> links = relationships.findByCompanyIdInOrCounterpartyIdIn(
                        Set.of(article.getCompanyId()), Set.of(article.getCompanyId())).stream()
                .filter(Relationship::countsForAlerts).toList();
        Set<Long> relatedIds = links.stream().map(link -> link.getCompanyId().equals(article.getCompanyId())
                ? link.getCounterpartyId() : link.getCompanyId()).collect(Collectors.toSet());
        String related = companies.findAllById(relatedIds).stream().map(Company::getName).distinct().limit(30)
                .collect(Collectors.joining(", "));
        String prompt = PROMPT + "\nCompany: " + companyName + "\nHeadline: " + article.getTitle()
                + "\nEvent summary: " + assessment.getSummary() + "\nReason: " + assessment.getReason()
                + "\nRecorded suppliers and customers: " + (related.isBlank() ? "none" : related);
        AiAnswer answer = gemini.generate(AiRequest.of(AiPurpose.RECOMMEND, prompt), SCHEMA);
        String text = read(answer.text());
        Recommendation recommendation = new Recommendation(article.getId(), text);
        if (isInvestmentAdvice(text)) {
            recommendation.setStatus(RecommendationStatus.WITHHELD);
            recommendation.setNote("Read as investment advice.");
        }
        return recommendation;
    }

    public static boolean isInvestmentAdvice(String text) {
        return FORBIDDEN.matcher(text).find();
    }

    String read(String json) {
        try {
            String text = mapper.readTree(answerText(json)).path("nextStep").asString("").strip();
            if (text.isBlank() || text.length() > 1000) throw new IllegalArgumentException("Invalid nextStep");
            return text;
        } catch (Exception exception) {
            throw new IllegalArgumentException("The AI's recommendation could not be read.", exception);
        }
    }

    private String answerText(String response) {
        JsonNode parts = mapper.readTree(response).path("candidates").path(0).path("content").path("parts");
        StringBuilder text = new StringBuilder();
        for (JsonNode part : parts) {
            if (!part.path("thought").asBoolean(false)) text.append(part.path("text").asString(""));
        }
        if (text.isEmpty()) throw new IllegalArgumentException("The AI's recommendation could not be read.");
        return text.toString();
    }
}
