package com.truesight.report;

import com.truesight.company.Company;
import com.truesight.company.CompanyDirectory;
import com.truesight.relationship.RelationshipFinder;
import com.truesight.relationship.ReplacedReport;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDate;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The yearly check for a newer annual report. The SEC is a fake here: the filing below only names where a newer report
 * would be, and its text is never read for relationships, so nothing in it is in question.
 */
class ReportReaderTest {

    private static final String CIK = "0000000001";

    private final SecClient sec = mock(SecClient.class);
    private final ReportRepository reports = mock(ReportRepository.class);
    private final RelationshipFinder finder = mock(RelationshipFinder.class);
    private final ReplacedReport replaced = mock(ReplacedReport.class);
    private final ReportReader reader = new ReportReader(sec, mock(CompanyDirectory.class), reports, finder, replaced);
    private final Company company = company();

    private static Company company() {
        Company company = mock(Company.class);
        when(company.getId()).thenReturn(5L);
        when(company.getCik()).thenReturn(CIK);
        return company;
    }

    private Report stored(LocalDate filed) {
        Report report = new Report(5L, "10-K", "stored-1", filed, "https://www.sec.gov/stored", "Stored text.");
        ReflectionTestUtils.setField(report, "id", 11L);
        when(reports.findFirstByCompanyIdOrderByFilingDateDesc(5L)).thenReturn(Optional.of(report));
        return report;
    }

    @Test
    void aReportFiledWithinThirteenMonthsIsNotDue() {
        assertThat(ReportReader.isDue(LocalDate.now().minusMonths(12))).isFalse();
        assertThat(ReportReader.isDue(LocalDate.now().minusMonths(13).minusDays(1))).isTrue();
    }

    @Test
    void aRecentReportIsReadWithoutAskingTheSec() {
        Report report = stored(LocalDate.now().minusMonths(3));

        assertThat(reader.read(company)).isTrue();

        verifyNoInteractions(sec, replaced);
        verify(finder).findIn(report, company, false);
    }

    @Test
    void aNewerReportReplacesOneOverAYearOld() {
        stored(LocalDate.now().minusMonths(14));
        LocalDate newerDate = LocalDate.now().minusMonths(2);
        when(sec.latestAnnualFiling(CIK)).thenReturn(
                new SecClient.SecFiling("10-K", "newer-1", newerDate, "https://www.sec.gov/newer"));
        when(reports.findByAccessionNumber("newer-1")).thenReturn(Optional.empty());
        when(sec.download("https://www.sec.gov/newer")).thenReturn("<p>Newer text.</p>");
        when(reports.save(any(Report.class))).thenAnswer(call -> call.getArgument(0));

        assertThat(reader.read(company)).isTrue();

        verify(replaced).retire(11L);
        verify(finder).requireRoomToRead();
        verify(finder).findIn(org.mockito.ArgumentMatchers.argThat(r -> "newer-1".equals(r.getAccessionNumber())),
                eq(company), anyBoolean());
    }

    @Test
    void aNewer40FIsReadFromItsAnnualInformationForm() {
        stored(LocalDate.now().minusMonths(14));
        LocalDate newerDate = LocalDate.now().minusMonths(2);
        SecClient.SecFiling cover = new SecClient.SecFiling("40-F", "newer-2", newerDate, "https://www.sec.gov/f40");
        when(sec.latestAnnualFiling(CIK)).thenReturn(cover);
        when(sec.withReportDocument(cover)).thenReturn(
                new SecClient.SecFiling("40-F", "newer-2", newerDate, "https://www.sec.gov/ex99-1"));
        when(reports.findByAccessionNumber("newer-2")).thenReturn(Optional.empty());
        when(sec.download("https://www.sec.gov/ex99-1")).thenReturn("<p>Annual information form.</p>");
        when(reports.save(any(Report.class))).thenAnswer(call -> call.getArgument(0));

        assertThat(reader.read(company)).isTrue();

        verify(sec, never()).download("https://www.sec.gov/f40");
        verify(replaced).retire(11L);
        verify(finder).findIn(org.mockito.ArgumentMatchers.argThat(r -> "https://www.sec.gov/ex99-1".equals(r.getUrl())),
                eq(company), anyBoolean());
    }

    @Test
    void anOldReportStaysWhenTheSecHasNothingNewer() {
        Report report = stored(LocalDate.now().minusMonths(14));
        when(sec.latestAnnualFiling(CIK)).thenReturn(
                new SecClient.SecFiling("10-K", "stored-1", report.getFilingDate(), "https://www.sec.gov/stored"));

        assertThat(reader.read(company)).isTrue();

        verify(replaced, never()).retire(any());
        verify(finder).findIn(report, company, false);
    }

    @Test
    void anOldReportIsStillReadWhenTheSecCannotBeReached() {
        Report report = stored(LocalDate.now().minusMonths(14));
        when(sec.latestAnnualFiling(CIK)).thenThrow(new SecClient.SecAccessException("The SEC could not be reached.", null));

        assertThat(reader.read(company)).isTrue();

        verify(replaced, never()).retire(any());
        verify(finder).findIn(report, company, false);
    }
}
