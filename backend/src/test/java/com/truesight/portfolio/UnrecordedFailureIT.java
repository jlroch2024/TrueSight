package com.truesight.portfolio;

import com.truesight.company.Company;
import com.truesight.company.CompanyDirectory;
import com.truesight.report.Report;
import com.truesight.report.ReportInfo;
import com.truesight.report.ReportRepository;
import com.truesight.support.IntegrationTest;
import com.truesight.support.TestLogins;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Two things the screens rely on, against the real database: a holding whose analysis stopped without recording why is
 * marked Failed, and a report can be read without its text.
 */
@IntegrationTest
class UnrecordedFailureIT {

    @Autowired TestLogins logins;
    @Autowired PortfolioRepository portfolios;
    @Autowired HoldingRepository holdings;
    @Autowired AnalysisService analysis;
    @Autowired CompanyDirectory directory;
    @Autowired ReportRepository reports;

    @Test
    void aHoldingStillAnalysingIsMarkedFailedWithAReasonTheUserCanRead() {
        Holding stuck = holding("unrecorded-stuck@example.com", "NVDA", HoldingStatus.ANALYSING);

        analysis.failIfStillAnalysing(stuck.getId());

        Holding after = holdings.findById(stuck.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(HoldingStatus.FAILED);
        assertThat(after.getStatusReason()).isEqualTo("The annual report could not be processed.");
    }

    @Test
    void aHoldingThatFinishedMeanwhileIsLeftAsItIs() {
        Holding done = holding("unrecorded-done@example.com", "AMD", HoldingStatus.DONE);

        analysis.failIfStillAnalysing(done.getId());

        Holding after = holdings.findById(done.getId()).orElseThrow();
        assertThat(after.getStatus()).isEqualTo(HoldingStatus.DONE);
        assertThat(after.getStatusReason()).isNull();
    }

    @Test
    void aCompanysNewestReportIsReadWithoutItsText() {
        Company company = directory.findOrCreate("Unrecorded Reports " + UUID.randomUUID(), null, null, List.of());
        Report older = reports.save(new Report(company.getId(), "10-K", accession(), LocalDate.parse("2025-02-20"),
                "https://www.sec.gov/Archives/edgar/data/1/older.htm", "The older report's text."));
        Report newer = reports.save(new Report(company.getId(), "10-K", accession(), LocalDate.parse("2026-02-25"),
                "https://www.sec.gov/Archives/edgar/data/1/newer.htm", "The newer report's text."));

        ReportInfo latest = reports.findFirstInfoByCompanyIdOrderByFilingDateDesc(company.getId()).orElseThrow();

        assertThat(latest.getId()).isEqualTo(newer.getId());
        assertThat(latest.getForm()).isEqualTo("10-K");
        assertThat(latest.getFilingDate()).isEqualTo(LocalDate.parse("2026-02-25"));
        assertThat(latest.getUrl()).isEqualTo("https://www.sec.gov/Archives/edgar/data/1/newer.htm");
        assertThat(latest.getCreatedAt()).isNotNull();
        assertThat(reports.findInfoByIdIn(List.of(older.getId(), newer.getId())))
                .extracting(ReportInfo::getId).containsExactlyInAnyOrder(older.getId(), newer.getId());
    }

    private Holding holding(String email, String ticker, HoldingStatus status) {
        Portfolio portfolio = portfolios.save(
                new Portfolio(logins.user(email).getId(), "Unrecorded " + System.nanoTime()));
        Holding holding = new Holding(portfolio.getId(), ticker, new BigDecimal("10"));
        holding.setStatus(status);
        return holdings.save(holding);
    }

    private static String accession() {
        return "uf-" + System.nanoTime();
    }
}
