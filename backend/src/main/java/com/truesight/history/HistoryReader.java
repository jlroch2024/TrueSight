package com.truesight.history;

import com.truesight.config.LongWork;
import com.truesight.common.DatabaseLock;
import com.truesight.company.Company;
import com.truesight.company.CompanyRepository;
import com.truesight.portfolio.Holding;
import com.truesight.portfolio.HoldingRepository;
import com.truesight.portfolio.HoldingStatus;
import com.truesight.relationship.GeminiClient;
import com.truesight.relationship.RelationshipFinder;
import com.truesight.report.Report;
import com.truesight.report.ReportInfo;
import com.truesight.report.ReportRepository;
import com.truesight.report.ReportTextExtractor;
import com.truesight.report.SecClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reads each holding's two previous annual reports: the work behind Load History.
 *
 * <p>For each holding whose earlier reports are not all read, it asks the SEC for the company's annual reports, saves
 * the two filed before the latest (as ordinary reports), and has the AI read each for the relationships it names, with
 * the same prompt and quote check as the latest report ({@link RelationshipFinder#findPast}). A report already read is
 * skipped, so a second run reads nothing it read before. If the SEC or the AI fails it stops, says why, and keeps
 * everything read so far; running it again carries on.
 */
@Service
public class HistoryReader {

    private static final Logger log = LoggerFactory.getLogger(HistoryReader.class);

    private final HoldingRepository holdings;
    private final CompanyRepository companies;
    private final ReportRepository reports;
    private final SecClient sec;
    private final RelationshipFinder finder;
    private final HistoryReads reads;
    private final HistoryProgress progress;
    private final DatabaseLock lock;
    private final TransactionTemplate transaction;
    private final LongWork longWork;

    HistoryReader(HoldingRepository holdings, CompanyRepository companies, ReportRepository reports, SecClient sec,
                  RelationshipFinder finder, HistoryReads reads, HistoryProgress progress, DatabaseLock lock,
                  PlatformTransactionManager transactions, LongWork longWork) {
        this.longWork = longWork;
        this.holdings = holdings;
        this.companies = companies;
        this.reports = reports;
        this.sec = sec;
        this.finder = finder;
        this.reads = reads;
        this.progress = progress;
        this.lock = lock;
        this.transaction = new TransactionTemplate(transactions);
    }

    /** Reads what is missing for this portfolio, updating its progress as it goes. */
    public void read(Long portfolioId) {
        try {
            for (Long companyId : companiesToRead(portfolioId)) {
                readCompany(portfolioId, companyId);
            }
            progress.finish(portfolioId);
        } catch (SecClient.SecAccessException | GeminiClient.GeminiException exception) {
            progress.fail(portfolioId, exception.getMessage());
        } catch (RuntimeException exception) {
            log.error("Reading the earlier annual reports of portfolio {} failed", portfolioId, exception);
            progress.fail(portfolioId, "The earlier annual reports could not be read. Please try again.");
        }
    }

    /** The companies of the portfolio's analysed holdings that still have earlier reports to read. */
    private Set<Long> companiesToRead(Long portfolioId) {
        Set<Long> companyIds = new LinkedHashSet<>();
        for (Holding holding : holdings.findByPortfolioIdOrderByTickerAsc(portfolioId)) {
            if (holding.getCompanyId() != null && holding.getStatus() == HoldingStatus.DONE) {
                companyIds.add(holding.getCompanyId());
            }
        }
        Map<Long, List<ReportInfo>> byCompany = reads.reportsByCompany(companyIds);
        companyIds.removeIf(id -> reads.unread(id, byCompany.getOrDefault(id, List.of())) == 0);
        return companyIds;
    }

    /** Two portfolios holding one company, on any server, never store or read one of its reports twice: see the locks. */
    private void readCompany(Long portfolioId, Long companyId) {
        Company company = companies.findById(companyId).orElse(null);
        if (company == null || company.getCik() == null) return;
        List<ReportInfo> saved = reads.reportsByCompany(List.of(companyId)).getOrDefault(companyId, List.of());
        if (saved.isEmpty()) return;
        ReportInfo latest = saved.get(0);

        List<SecClient.SecFiling> earlier = sec.annualFilings(company.getCik(), HistoryReads.EARLIER + 2).stream()
                .filter(filing -> filing.filingDate().isBefore(latest.getFilingDate()))
                .limit(HistoryReads.EARLIER)
                .toList();
        // Remembered, so a company with fewer than two earlier reports is not offered again (see HistoryReads).
        reads.rememberAtTheSec(companyId, earlier.size());

        // Download every report not saved yet before saving any, so the reports saved are always all there are:
        // that is what lets a company's earlier reports be counted from what is saved (see HistoryReads.expected).
        Map<SecClient.SecFiling, String> downloaded = new LinkedHashMap<>();
        // Where each report itself is: a 40-F's annual information form is one of its exhibits.
        Map<SecClient.SecFiling, String> documents = new LinkedHashMap<>();
        for (SecClient.SecFiling filing : earlier) {
            if (reports.findByAccessionNumber(filing.accessionNumber()).isEmpty()) {
                SecClient.SecFiling document = filing.isFortyF() ? sec.withReportDocument(filing) : filing;
                documents.put(filing, document.url());
                downloaded.put(filing, ReportTextExtractor.extract(sec.download(document.url())));
            }
        }
        List<Report> toRead = new ArrayList<>();
        for (SecClient.SecFiling filing : earlier) {
            toRead.add(transaction.execute(status -> {
                lock.lock("report:" + filing.accessionNumber());
                return reports.findByAccessionNumber(filing.accessionNumber())
                        .orElseGet(() -> reports.save(new Report(companyId, filing.form(), filing.accessionNumber(),
                                filing.filingDate(), documents.get(filing), downloaded.get(filing))));
            }));
        }
        for (Report report : toRead) {
            if (reads.isRead(report.getId())) continue;
            // findPast asks again whether the report has been read, once it holds the lock.
            // A place is taken first: the transaction keeps a database connection until the AI has answered.
            longWork.run(() -> transaction.executeWithoutResult(status -> {
                lock.lock("past-report:" + report.getId());
                finder.findPast(report, company);
            }));
            progress.advance(portfolioId);
        }
    }
}
