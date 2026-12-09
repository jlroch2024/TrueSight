package com.truesight.report;

import com.truesight.company.Company;
import com.truesight.company.CompanyDirectory;
import com.truesight.relationship.RelationshipFinder;
import com.truesight.relationship.ReplacedReport;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.time.Period;
import java.util.List;

/**
 * Finds, downloads and reads a company's latest annual report: the one way a report is read, for a holding and for a
 * holding's supplier alike, so the two never differ.
 *
 * <ol>
 *   <li>{@link #companyFor} looks the ticker up at the SEC, and finds or creates the company it names.</li>
 *   <li>{@link #read} downloads the company's latest 10-K, 20-F or 40-F, unless it is stored already, and has
 *       {@link RelationshipFinder} find the suppliers and customers it names.</li>
 * </ol>
 *
 * <p>Not transactional itself: it runs inside its caller's transaction, so a failure here never stops the caller
 * from recording it.
 */
@Component
public class ReportReader {

    private final SecClient sec;
    private final CompanyDirectory companies;
    private final ReportRepository reports;
    private final RelationshipFinder relationshipFinder;
    private final ReplacedReport replaced;

    public ReportReader(SecClient sec, CompanyDirectory companies, ReportRepository reports,
                        RelationshipFinder relationshipFinder, ReplacedReport replaced) {
        this.sec = sec;
        this.companies = companies;
        this.reports = reports;
        this.relationshipFinder = relationshipFinder;
        this.replaced = replaced;
    }

    /** Whether this report has been read whole, not just the passages a name search read. */
    public boolean isRead(Long reportId) {
        return relationshipFinder.isRead(reportId);
    }

    /** The company the SEC knows by this ticker, or null if it knows none. */
    public Company companyFor(String ticker) {
        SecClient.SecCompany secCompany = sec.companyForTicker(ticker);
        if (secCompany == null) {
            return null;
        }
        return companies.findOrCreate(secCompany.name(), secCompany.cik(), secCompany.ticker(), List.of());
    }

    /**
     * Reads the company's latest annual report and saves the relationships it names. A report already stored is
     * never downloaded again, and one already read is never sent to the AI again. A stored report more than
     * {@link #REFRESH_AFTER} old is checked against the SEC: a newer one replaces it, and the old one's relationships
     * move to the timeline.
     *
     * @return false if the company has no 10-K, 20-F or 40-F
     * @throws SecClient.SecAccessException if the SEC cannot be reached
     * @throws com.truesight.relationship.GeminiClient.GeminiException if the AI fails, or the day's limit on reading
     *         reports is reached (a {@link com.truesight.relationship.ReadingLimit.ReachedException})
     */
    public boolean read(Company company) {
        Report report = reports.findFirstByCompanyIdOrderByFilingDateDesc(company.getId()).orElse(null);
        if (report != null && isDue(report.getFilingDate())) {
            Report newer = newerThan(report, company);
            if (newer != null) {
                // The new report replaces the old one in the graph; the old one's relationships join the timeline.
                replaced.retire(report.getId());
                report = newer;
            }
        }
        if (report == null) {
            // A report not stored yet has to be sent to the AI once it is: past the day's limit, do not download it.
            relationshipFinder.requireRoomToRead();
            SecClient.SecFiling latest = sec.latestAnnualFiling(company.getCik());
            if (latest == null) {
                return false;
            }
            SecClient.SecFiling filing = latest.isFortyF() ? sec.withReportDocument(latest) : latest;
            String text = ReportTextExtractor.extract(sec.download(filing.url()));
            report = reports.save(new Report(company.getId(), filing.form(), filing.accessionNumber(),
                    filing.filingDate(), filing.url(), text));
        }
        boolean refreshed = false;
        if (ReportTextExtractor.hasLegacyWrappedParagraphs(report.getText())) {
            String currentText = ReportTextExtractor.extract(sec.download(report.getUrl()));
            if (!currentText.isBlank() && !currentText.equals(report.getText())) {
                report.setText(currentText);
                reports.save(report);
                refreshed = true;
            }
        }
        // A changed report gets one new assessment; unchanged answered reports remain idempotent.
        relationshipFinder.findIn(report, company, refreshed);
        return true;
    }

    /** How old a stored report may be before the SEC is asked for a newer one: a year, and a month to file it in. */
    static final Period REFRESH_AFTER = Period.ofMonths(13);

    /** Whether a report filed on this date is old enough that a newer annual report is likely to exist. */
    public static boolean isDue(LocalDate filingDate) {
        return filingDate.isBefore(LocalDate.now().minus(REFRESH_AFTER));
    }

    /**
     * The company's newer annual report, downloaded and saved, or null when the SEC has none newer than {@code stored}
     * or cannot be reached: the stored report is then read as before, and the SEC is asked again at the next Analyse.
     */
    private Report newerThan(Report stored, Company company) {
        SecClient.SecFiling filing;
        try {
            filing = sec.latestAnnualFiling(company.getCik());
        } catch (SecClient.SecAccessException unreachable) {
            return null;
        }
        if (filing == null || !filing.filingDate().isAfter(stored.getFilingDate())) return null;
        Report saved = reports.findByAccessionNumber(filing.accessionNumber()).orElse(null);
        if (saved != null) return saved;
        // A new report is sent to the AI once it is stored: past the day's limit, do not download it.
        relationshipFinder.requireRoomToRead();
        // A 40-F is read from its annual information form, as when its first report is read.
        SecClient.SecFiling document = filing.isFortyF() ? sec.withReportDocument(filing) : filing;
        String text = ReportTextExtractor.extract(sec.download(document.url()));
        return reports.save(new Report(company.getId(), document.form(), document.accessionNumber(),
                document.filingDate(), document.url(), text));
    }
}
