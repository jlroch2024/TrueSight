package com.truesight.relationship;

import com.truesight.company.Company;
import com.truesight.company.CompanyDirectory;
import com.truesight.news.Alert;
import com.truesight.news.AlertHolding;
import com.truesight.news.AlertHoldingRepository;
import com.truesight.news.AlertRepository;
import com.truesight.news.NewsArticle;
import com.truesight.news.NewsArticleRepository;
import com.truesight.portfolio.Holding;
import com.truesight.portfolio.HoldingRepository;
import com.truesight.portfolio.Portfolio;
import com.truesight.portfolio.PortfolioRepository;
import com.truesight.report.Report;
import com.truesight.report.ReportRepository;
import com.truesight.support.IntegrationTest;
import com.truesight.support.TestLogins;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.math.BigDecimal;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What happens to a report's relationships when a newer annual report replaces it: they leave the graph for the SEC
 * Filing Timeline, and an alert that went through one of them keeps its holding. The names here are made up and unique
 * to the test; no report text or AI answer is in question.
 */
@IntegrationTest
class ReplacedReportIT {

    @Autowired ReplacedReport replaced;
    @Autowired CompanyDirectory directory;
    @Autowired ReportRepository reports;
    @Autowired RelationshipRepository relationships;
    @Autowired PastRelationshipRepository pastRelationships;
    @Autowired PortfolioRepository portfolios;
    @Autowired HoldingRepository holdings;
    @Autowired NewsArticleRepository articles;
    @Autowired AlertRepository alerts;
    @Autowired AlertHoldingRepository alertHoldings;
    @Autowired TestLogins logins;

    private static String word() {
        return "Zq" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
    }

    @Test
    void aReplacedReportsRelationshipsMoveToTheTimelineAndItsAlertsKeepTheirHoldings() {
        Company customer = directory.findOrCreate(word() + " Customer", null, null, List.of());
        Company supplier = directory.findOrCreate(word() + " Supplier", null, null, List.of());
        Report old = reports.save(new Report(customer.getId(), "10-K", "rr-" + UUID.randomUUID().toString().substring(0, 20),
                LocalDate.now().minusMonths(14), "https://www.sec.gov/Archives/" + UUID.randomUUID(), "text"));
        Relationship link = relationships.save(new Relationship(old.getId(), customer.getId(), supplier.getId(),
                RelationshipType.SUPPLIER, "parts", "Set by the test: evidence"));

        Portfolio portfolio = portfolios.save(new Portfolio(logins.user("replaced-report@example.com").getId(),
                "Replaced " + word()));
        Holding unsaved = new Holding(portfolio.getId(), "T" + word().substring(2, 7).toUpperCase(), BigDecimal.TEN);
        unsaved.setCompanyId(customer.getId());
        Holding holding = holdings.save(unsaved);
        NewsArticle article = articles.save(new NewsArticle(supplier.getId(), "https://example.com/" + UUID.randomUUID(),
                "Set by the test: supplier news", "Test", Instant.now()));
        Alert alert = alerts.save(new Alert(portfolio.getId(), article.getId(), BigDecimal.TEN));
        AlertHolding reached = new AlertHolding(alert.getId(), holding.getId(), link.getId());
        reached.setSecondRelationshipId(link.getId());
        alertHoldings.save(reached);

        replaced.retire(old.getId());

        assertThat(relationships.findByReportIdOrderByIdAsc(old.getId())).isEmpty();
        assertThat(pastRelationships.findByReportIdOrderByIdAsc(old.getId()))
                .singleElement()
                .satisfies(past -> {
                    assertThat(past.getCompanyId()).isEqualTo(customer.getId());
                    assertThat(past.getCounterpartyId()).isEqualTo(supplier.getId());
                    assertThat(past.getEvidence()).isEqualTo("Set by the test: evidence");
                });
        assertThat(alertHoldings.findByAlertId(alert.getId()))
                .singleElement()
                .satisfies(kept -> {
                    assertThat(kept.getHoldingId()).isEqualTo(holding.getId());
                    assertThat(kept.getRelationshipId()).isNull();
                    assertThat(kept.getSecondRelationshipId()).isNull();
                });
    }

    @Test
    void aReportWithNoRelationshipsIsRetiredWithoutChange() {
        Company company = directory.findOrCreate(word() + " Alone", null, null, List.of());
        Report old = reports.save(new Report(company.getId(), "10-K", "rr-" + UUID.randomUUID().toString().substring(0, 20),
                LocalDate.now().minusMonths(14), "https://www.sec.gov/Archives/" + UUID.randomUUID(), "text"));

        replaced.retire(old.getId());

        assertThat(pastRelationships.findByReportIdOrderByIdAsc(old.getId())).isEmpty();
    }
}
