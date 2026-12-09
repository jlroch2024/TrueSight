package com.truesight.news;

import com.truesight.config.LongWork;
import com.truesight.common.DatabaseLock;
import com.truesight.relationship.GeminiClient;
import com.truesight.relationship.ReadingLimit;
import com.truesight.report.SecClient;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Collects news away from the request thread, in three rounds, one shared company at a time: its Google News headlines
 * and, for a company with an SEC number, its 8-Ks (see {@link CurrentReports}).
 */
@Component
public class NewsCheckJob {

    /**
     * The most articles kept for a holding or a direct supplier in one check, its 8-Ks and its news together. A busy
     * company has far more than 10 headlines a day, and these are the companies that matter most.
     */
    static final int HEADLINES_FOR_HOLDINGS_AND_SUPPLIERS = 30;

    /** The same for a company that is only a supplier's supplier. */
    static final int HEADLINES_FOR_OTHERS = 10;

    static final String COULD_NOT_CHECK = "News could not be checked. Please try again later.";

    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(NewsCheckJob.class);

    private final NewsCheckService service;
    private final NewsClient news;
    private final SecClient sec;
    private final NewsCheckStepRunner steps;
    private final DatabaseLock lock;
    private final TransactionTemplate transaction;
    private final LongWork longWork;

    public NewsCheckJob(NewsCheckService service, NewsClient news, SecClient sec, NewsCheckStepRunner steps,
                        DatabaseLock lock, PlatformTransactionManager transactions, LongWork longWork) {
        this.longWork = longWork;
        this.service = service;
        this.news = news;
        this.sec = sec;
        this.steps = steps;
        this.lock = lock;
        this.transaction = new TransactionTemplate(transactions);
    }

    @Async
    public void run(Long portfolioId) {
        check(portfolioId);
    }

    /** The daily check: every portfolio with an analysed holding, one after another. */
    @Async
    public void runDaily() {
        for (Long portfolioId : service.portfolioIdsWithAnalysedHoldings()) {
            if (service.startForDaily(portfolioId)) {
                check(portfolioId);
            }
        }
    }

    /** How long a holding's or a direct supplier's news is kept before it is fetched again. */
    static final Duration FRESH = Duration.ofHours(1);

    /** The same for a company that is only a supplier's supplier in the portfolio: most of the companies. */
    static final Duration FRESH_FOR_SUPPLIERS_SUPPLIERS = Duration.ofHours(6);

    /**
     * Fetches the news in three rounds, most important first: the holdings', their suppliers', then the suppliers'
     * suppliers'. After each round the headlines are judged and the alerts built, so an alert about a holding exists
     * within seconds, and the suppliers' follow. A round that fetches nothing new does not stop the next.
     */
    private void check(Long portfolioId) {
        try {
            NewsCheckService.NewsRounds rounds = service.roundsFor(portfolioId);
            Fetched total = new Fetched();
            round(portfolioId, rounds.holdings(), FRESH, HEADLINES_FOR_HOLDINGS_AND_SUPPLIERS, total);
            round(portfolioId, rounds.suppliers(), FRESH, HEADLINES_FOR_HOLDINGS_AND_SUPPLIERS, total);
            round(portfolioId, rounds.suppliersSuppliers(), FRESH_FOR_SUPPLIERS_SUPPLIERS, HEADLINES_FOR_OTHERS, total);
            if (total.attempted > 0 && total.succeeded == 0) {
                service.fail(portfolioId, NewsClient.UNREACHABLE);
                return;
            }
            service.finish(portfolioId, Instant.now(), total.failed.isEmpty() ? null : missedReason(total.failed, total.attempted));
        } catch (GeminiClient.GeminiException exception) {
            // The AI is not answering, so the later rounds could not be judged either: the check stops here and fails.
            // What the earlier rounds fetched is kept, and the articles the AI did not judge stay unassessed, so the
            // next Check News judges them (and fetches the rounds it did not reach).
            log.warn("The news check of portfolio {} stopped because the AI failed.", portfolioId, exception);
            // Past today's AI limit, the check says so rather than that the AI failed.
            failQuietly(portfolioId, exception instanceof ReadingLimit.ReachedException ? exception.getMessage()
                    : NewsAssessor.AI_FAILED);
        } catch (RuntimeException | Error exception) {
            // Whatever stopped it, the portfolio must not stay on Checking: this server is alive, so recovery would
            // leave it alone and Check News would be refused until the next restart.
            log.error("The news check of portfolio {} failed.", portfolioId, exception);
            failQuietly(portfolioId, COULD_NOT_CHECK);
            if (exception instanceof Error error) throw error;
        }
    }

    /** Marks the check Failed. Never throws: it runs while another error is handled. */
    private void failQuietly(Long portfolioId, String reason) {
        try {
            service.fail(portfolioId, reason);
        } catch (RuntimeException failure) {
            log.error("The news check of portfolio {} could not be marked Failed; it stays Checking until this "
                    + "server restarts.", portfolioId, failure);
        }
    }

    /** What the rounds so far have fetched. */
    private static final class Fetched {
        int attempted;
        int succeeded;
        final List<String> failed = new ArrayList<>();
    }

    /**
     * Fetches one round's companies, unless they were fetched within {@code fresh}, keeping at most {@code headlines}
     * articles each, then has the steps judge the headlines and build the alerts. A round whose every fetch failed has
     * nothing new for the steps.
     */
    private void round(Long portfolioId, List<NewsCheckService.NewsCompany> companies, Duration fresh, int headlines,
                       Fetched total) {
        if (companies.isEmpty()) return;
        int attempted = 0;
        int succeeded = 0;
        for (NewsCheckService.NewsCompany company : companies) {
            // A place is taken first: the transaction keeps a database connection while the news is fetched.
            Boolean fetched = longWork.call(() -> transaction.execute(status -> {
                // Across every server, one news check at a time looks a company up; the next finds it just checked.
                lock.lock("news:" + company.id());
                Instant now = Instant.now();
                if (service.wasCheckedWithin(company.id(), now, fresh)) return null;
                String searchName = NewsSearchName.of(company.name());
                try {
                    // The company's own 8-Ks are kept first, so a busy week of headlines never crowds them out, and
                    // its news fills the rest of the limit.
                    List<NewsItem> recent = new ArrayList<>(currentReports(company, now, headlines));
                    recent.addAll(newestRecentItems(news.search(searchName), now, headlines - recent.size()));
                    service.save(company.id(), recent, now);
                    return true;
                } catch (NewsClient.NewsAccessException ignored) {
                    // A failed company stays unchecked so this portfolio, or another one, can try it again.
                    total.failed.add(searchName);
                    return false;
                }
            }));
            if (fetched == null) continue;
            attempted++;
            if (fetched) succeeded++;
        }
        total.attempted += attempted;
        total.succeeded += succeeded;
        if (attempted > 0 && succeeded == 0) return;
        steps.run(portfolioId);
    }

    private static String missedReason(List<String> failed, int attempted) {
        int shown = Math.min(5, failed.size());
        String names = String.join(", ", failed.subList(0, shown));
        if (failed.size() > shown) {
            names += " and " + (failed.size() - shown) + " more";
        }
        String prefix = "News for %d of %d companies could not be fetched: ".formatted(failed.size(), attempted);
        String suffix = ". Check News again to retry " + (failed.size() == 1 ? "it." : "them.");
        int available = 500 - prefix.length() - suffix.length();
        if (names.length() > available) {
            names = names.substring(0, available - 1) + "…";
        }
        return prefix + names + suffix;
    }

    private List<NewsItem> newestRecentItems(List<NewsItem> items, Instant now, int limit) {
        Instant oldest = now.minus(Duration.ofDays(7));
        Set<String> urls = new HashSet<>();
        return items.stream()
                .filter(item -> !item.publishedAt().isBefore(oldest) && !item.publishedAt().isAfter(now))
                .sorted(Comparator.comparing(NewsItem::publishedAt).reversed())
                .filter(item -> urls.add(item.url()))
                .limit(Math.max(0, limit))
                .toList();
    }

    /**
     * A company's 8-Ks that report one of the nine items, as articles: by the same rules as news (the last 7 days,
     * newest first, at most {@code limit}), and only those not already saved, so none is downloaded twice. They are
     * taken before the news, so every one chosen here is saved and never downloaded again. None for a
     * company without an SEC number, or when the SEC cannot be reached: its Google News is still saved, and its 8-Ks
     * are read on its next check.
     */
    private List<NewsItem> currentReports(NewsCheckService.NewsCompany company, Instant now, int limit) {
        if (!company.hasSecNumber()) return List.of();
        List<SecClient.SecCurrentReport> filings;
        try {
            filings = sec.recentCurrentReports(company.cik());
        } catch (SecClient.SecAccessException exception) {
            return List.of();
        }
        Instant oldest = now.minus(Duration.ofDays(7));
        return CurrentReports.kept(filings).stream()
                .filter(filing -> !filing.acceptedAt().isBefore(oldest) && !filing.acceptedAt().isAfter(now))
                .sorted(Comparator.comparing(SecClient.SecCurrentReport::acceptedAt).reversed())
                .limit(limit)
                .filter(filing -> !service.isSaved(company.id(), filing.url()))
                .map(filing -> CurrentReports.newsItem(company.name(), filing, download(filing.url())))
                .toList();
    }

    /** The filing's document, or null when it cannot be downloaded: its headline is then the item's name. */
    private String download(String url) {
        try {
            return sec.download(url);
        } catch (SecClient.SecAccessException exception) {
            return null;
        }
    }
}
