package com.truesight.report;

import com.truesight.support.Examples;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.ExpectedCount;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withServerError;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class SecClientTest {

    @Test
    void readsEachEightKWithItsItemsAcceptanceTimeAndAddressFromTheSubmissionsList() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(requestTo("https://data.sec.gov/submissions/CIK0000021076.json"))
                .andRespond(withSuccess(Examples.secSubmissionsClorox(), MediaType.APPLICATION_JSON));

        List<SecClient.SecCurrentReport> reports = sec.recentCurrentReports("0000021076");

        server.verify();
        assertThat(reports).isNotEmpty();
        assertThat(reports.getFirst()).isEqualTo(new SecClient.SecCurrentReport("0001206774-26-000586",
                List.of("5.02", "7.01", "9.01"), Instant.parse("2026-10-29T11:05:37Z"),
                "https://www.sec.gov/Archives/edgar/data/21076/000120677426000586/clx4708451-8k.htm"));
        assertThat(reports).filteredOn(report -> report.accessionNumber().equals("0001206774-23-000969"))
                .singleElement()
                .isEqualTo(new SecClient.SecCurrentReport("0001206774-23-000969", List.of("8.01", "9.01"),
                        Instant.parse("2023-08-14T21:29:29Z"),
                        "https://www.sec.gov/Archives/edgar/data/21076/000120677423000969/clx4231381-8k.htm"));
        // Only 8-Ks: no 10-K, 10-Q or Form 4, and no amendment (8-K/A).
        JsonNode recent = JsonMapper.builder().build().readTree(Examples.secSubmissionsClorox())
                .path("filings").path("recent");
        long eightKs = 0;
        for (JsonNode form : recent.path("form")) {
            if (form.asText().equals("8-K")) eightKs++;
        }
        assertThat(reports).hasSize((int) eightKs);
        // Its one amendment, an 8-K/A of 30 March 2018.
        assertThat(reports).extracting(SecClient.SecCurrentReport::accessionNumber)
                .doesNotContain("0001206774-18-001044");
    }

    @Test
    void concurrentCallersAreStillPacedAtNoMoreThanTenRequestsPerSecond() throws Exception {
        String url = "https://www.sec.gov/test-report";
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        RestClient client = builder.build();
        SecClient sec = new SecClient(client, JsonMapper.builder().build(), 10);
        List<Long> startedAt = Collections.synchronizedList(new ArrayList<>());
        server.expect(org.springframework.test.web.client.ExpectedCount.times(12), requestTo(url))
                .andExpect(request -> startedAt.add(System.nanoTime()))
                .andRespond(withSuccess("report", MediaType.TEXT_PLAIN));

        ExecutorService callers = Executors.newFixedThreadPool(12);
        try {
            List<Future<String>> responses = new ArrayList<>();
            for (int i = 0; i < 12; i++) responses.add(callers.submit(() -> sec.download(url)));
            for (Future<String> response : responses) assertThat(response.get()).isEqualTo("report");

            server.verify();
            assertThat(startedAt).hasSize(12);
            List<Long> ordered = startedAt.stream().sorted().toList();
            for (int i = 0; i + 10 < ordered.size(); i++) {
                assertThat(ordered.get(i + 10) - ordered.get(i)).isGreaterThanOrEqualTo(1_000_000_000L);
            }
        } finally {
            callers.shutdownNow();
        }
    }

    // The SEC's real submissions response for NVIDIA, saved unchanged in docs/examples (see its README).

    private SecClient secAnswering(String cik, String body) {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        server.expect(requestTo("https://data.sec.gov/submissions/CIK%s.json".formatted(cik)))
                .andRespond(withSuccess(body, MediaType.APPLICATION_JSON));
        return new SecClient(builder.build(), JsonMapper.builder().build(), 10);
    }

    private static final String NVIDIA_CIK = "0001045810";

    @Test
    void annualFilingsAreNvidiasNewestTenKsInTheOrderTheSecListsThem() {
        SecClient sec = secAnswering(NVIDIA_CIK, Examples.secSubmissionsNvidia());

        List<SecClient.SecFiling> filings = sec.annualFilings(NVIDIA_CIK, 3);

        assertThat(filings).hasSize(3);
        assertThat(filings).extracting(SecClient.SecFiling::form).containsOnly("10-K");
        assertThat(filings.get(0).accessionNumber()).isEqualTo("0001045810-26-000021");
        assertThat(filings.get(0).filingDate()).hasToString("2026-02-25");
        assertThat(filings.get(1).accessionNumber()).isEqualTo("0001045810-25-000023");
        assertThat(filings).extracting(SecClient.SecFiling::filingDate).isSortedAccordingTo(Comparator.reverseOrder());
        assertThat(filings.get(0).url())
                .startsWith("https://www.sec.gov/Archives/edgar/data/1045810/000104581026000021/");
    }

    @Test
    void annualFilingsStopAtTheCountAskedFor() {
        SecClient sec = secAnswering(NVIDIA_CIK, Examples.secSubmissionsNvidia());

        assertThat(sec.annualFilings(NVIDIA_CIK, 2)).hasSize(2);
    }

    @Test
    void askingForManyAnnualFilingsGivesEveryOneInTheListNewestFirstAndNothingElse() {
        SecClient sec = secAnswering(NVIDIA_CIK, Examples.secSubmissionsNvidia());

        List<SecClient.SecFiling> filings = sec.annualFilings(NVIDIA_CIK, 1000);

        assertThat(filings.size()).isGreaterThanOrEqualTo(3);
        assertThat(filings).extracting(SecClient.SecFiling::form).isSubsetOf("10-K", "20-F");
        assertThat(filings).extracting(SecClient.SecFiling::filingDate).isSortedAccordingTo(Comparator.reverseOrder());
    }

    @Test
    void theLatestAnnualFilingIsStillTheFirstOfThem() {
        SecClient sec = secAnswering(NVIDIA_CIK, Examples.secSubmissionsNvidia());

        assertThat(sec.latestAnnualFiling(NVIDIA_CIK).accessionNumber()).isEqualTo("0001045810-26-000021");
    }

    // ---- 40-F: a Canadian company's annual report, read from its annual information form ----------------------------

    private static final String MAGNA_CIK = "0000749098";

    @Test
    void aCanadianCompanysLatestAnnualFilingIsItsFortyF() {
        SecClient sec = secAnswering(MAGNA_CIK, Examples.secSubmissionsMagna());

        SecClient.SecFiling filing = sec.latestAnnualFiling(MAGNA_CIK);

        assertThat(filing.form()).isEqualTo("40-F");
        assertThat(filing.accessionNumber()).isEqualTo("0001193125-26-128771");
        assertThat(filing.filingDate()).hasToString("2026-03-27");
        assertThat(filing.url())
                .isEqualTo("https://www.sec.gov/Archives/edgar/data/749098/000119312526128771/d20215d40f.htm");
    }

    @Test
    void aFortyFIsReadFromItsExhibitNinetyNineOneTheAnnualInformationForm() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        String folder = "https://www.sec.gov/Archives/edgar/data/749098/000119312526128771/";
        server.expect(requestTo(folder + "index.json"))
                .andRespond(withSuccess(Examples.secIndexMagna(), MediaType.APPLICATION_JSON));

        SecClient.SecFiling document = sec.withReportDocument(new SecClient.SecFiling("40-F", "0001193125-26-128771",
                java.time.LocalDate.parse("2026-03-27"), folder + "d20215d40f.htm"));

        server.verify();
        // Exhibit 99.1 is the form itself; its printer-friendly copy (dex9911.pdf) and exhibits 99.2 on are not.
        assertThat(document.url()).isEqualTo(folder + "d20215dex991.htm");
        assertThat(document.accessionNumber()).isEqualTo("0001193125-26-128771");
    }

    @Test
    void aFortyFWithNoExhibitNinetyNineOneIsReadFromItsOwnDocument() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        String folder = "https://www.sec.gov/Archives/edgar/data/16868/000110465926010352/";
        server.expect(requestTo(folder + "index.json"))
                .andRespond(withSuccess(Examples.secIndexCnRail(), MediaType.APPLICATION_JSON));
        SecClient.SecFiling filing = new SecClient.SecFiling("40-F", "0001104659-26-010352",
                java.time.LocalDate.parse("2026-02-04"), folder + "tm261145d1_40f.htm");

        assertThat(sec.withReportDocument(filing)).isEqualTo(filing);
        server.verify();
    }

    @Test
    void aTenKIsReadFromItsOwnDocumentWithoutAskingTheSec() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        SecClient.SecFiling filing = new SecClient.SecFiling("10-K", "0001045810-26-000021",
                java.time.LocalDate.parse("2026-02-25"), "https://www.sec.gov/Archives/edgar/data/1045810/x/nvda.htm");

        assertThat(sec.withReportDocument(filing)).isEqualTo(filing);
        server.verify();
    }

    // ---- the ticker list: downloaded once a day, not once per ticker -----------------------------------------------

    // The body has the shape of the SEC's company_tickers.json (a number for each row, with cik_str, ticker and title).
    // The companies are made up: only how often the list is downloaded matters here.
    private static final String TICKERS = """
            {"0": {"cik_str": 1111, "ticker": "AAA", "title": "Test Company A"},
             "1": {"cik_str": 2222, "ticker": "BBB", "title": "Test Company B"}}""";
    private static final String TICKERS_URL = "https://www.sec.gov/files/company_tickers.json";

    /** A clock the test moves. */
    private static final class MovableClock extends Clock {
        private Instant now = Instant.parse("2026-10-30T09:00:00Z");

        void advance(Duration by) {
            now = now.plus(by);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }

    @Test
    void manyTickersAreFoundFromOneDownloadOfTheList() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        // Exactly one request is expected: a second would fail the test.
        server.expect(ExpectedCount.once(), requestTo(TICKERS_URL))
                .andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));

        assertThat(sec.companyForTicker("AAA").cik()).isEqualTo("0000001111");
        assertThat(sec.companyForTicker("bbb").name()).isEqualTo("Test Company B");
        assertThat(sec.companyForTicker("ZZZ")).isNull();

        server.verify();
    }

    @Test
    void theListIsKeptForADay() {
        MovableClock clock = new MovableClock();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10, clock);
        server.expect(ExpectedCount.once(), requestTo(TICKERS_URL))
                .andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));

        sec.companyForTicker("AAA");
        clock.advance(Duration.ofHours(23));

        assertThat(sec.companyForTicker("BBB")).isNotNull();
        server.verify();
    }

    @Test
    void theListIsDownloadedAgainOnceItIsMoreThanADayOld() {
        MovableClock clock = new MovableClock();
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10, clock);
        server.expect(ExpectedCount.times(2), requestTo(TICKERS_URL))
                .andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));

        sec.companyForTicker("AAA");
        clock.advance(Duration.ofHours(25));
        sec.companyForTicker("AAA");

        server.verify();
    }

    @Test
    void aListThatCouldNotBeDownloadedIsNotKeptSoTheNextTickerTriesAgain() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(ExpectedCount.once(), requestTo(TICKERS_URL)).andRespond(withServerError());
        server.expect(ExpectedCount.once(), requestTo(TICKERS_URL))
                .andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));

        assertThatThrownBy(() -> sec.companyForTicker("AAA")).isInstanceOf(SecClient.SecAccessException.class);
        assertThat(sec.companyForTicker("AAA")).isNotNull();

        server.verify();
    }

    @Test
    void concurrentTickersShareOneDownload() throws Exception {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(ExpectedCount.once(), requestTo(TICKERS_URL))
                .andRespond(withSuccess(TICKERS, MediaType.APPLICATION_JSON));

        ExecutorService callers = Executors.newFixedThreadPool(8);
        try {
            List<Future<SecClient.SecCompany>> found = new ArrayList<>();
            for (int i = 0; i < 8; i++) found.add(callers.submit(() -> sec.companyForTicker("AAA")));
            for (Future<SecClient.SecCompany> company : found) assertThat(company.get()).isNotNull();

            server.verify();
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void twoDownloadsOverlapWhileStillStartingNoFasterThanThePace() throws Exception {
        String url = "https://www.sec.gov/test-large-report";
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        // Two a second, so the second download's turn comes 550 ms after the first's, well clear of the few
        // milliseconds a request takes to be built after its turn (the 10-a-second pace itself is checked above).
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 2);
        List<Long> startedAt = Collections.synchronizedList(new ArrayList<>());
        // Each download is held open until both have started: under one lock for the whole download, the second
        // could never start while the first was running, and this would time out.
        CountDownLatch bothDownloading = new CountDownLatch(2);
        server.expect(ExpectedCount.times(2), requestTo(url))
                .andExpect(request -> startedAt.add(System.nanoTime()))
                .andRespond(request -> {
                    bothDownloading.countDown();
                    try {
                        if (!bothDownloading.await(3, TimeUnit.SECONDS)) {
                            throw new AssertionError("The second download never started while the first was running.");
                        }
                    } catch (InterruptedException exception) {
                        throw new AssertionError(exception);
                    }
                    return withSuccess("report", MediaType.TEXT_PLAIN).createResponse(request);
                });

        ExecutorService callers = Executors.newFixedThreadPool(2);
        try {
            Future<String> first = callers.submit(() -> sec.download(url));
            Future<String> second = callers.submit(() -> sec.download(url));
            assertThat(first.get(5, TimeUnit.SECONDS)).isEqualTo("report");
            assertThat(second.get(5, TimeUnit.SECONDS)).isEqualTo("report");

            server.verify();
            List<Long> ordered = startedAt.stream().sorted().toList();
            assertThat(ordered.get(1) - ordered.get(0)).isGreaterThanOrEqualTo(500_000_000L);
        } finally {
            callers.shutdownNow();
        }
    }

    private static Report cirrusReport() {
        return new Report(1L, "10-K", "0000772406-26-000018", java.time.LocalDate.parse("2026-05-21"),
                "https://www.sec.gov/Archives/edgar/data/772406/000077240626000018/crus-20260328.htm", "text");
    }

    @Test
    void findsAFilingsTaggedFiguresInItsFolderListingAndDownloadsBothFiles() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        String folder = "https://www.sec.gov/Archives/edgar/data/772406/000077240626000018/";
        server.expect(requestTo(folder + "index.json"))
                .andRespond(withSuccess(Examples.secIndexCirrus(), MediaType.APPLICATION_JSON));
        server.expect(requestTo(folder + "crus-20260328_htm.xml")).andRespond(withSuccess("<xbrl/>", MediaType.APPLICATION_XML));
        server.expect(requestTo(folder + "crus-20260328_lab.xml")).andRespond(withSuccess("<linkbase/>", MediaType.APPLICATION_XML));

        SecClient.TaggedFigures figures = sec.taggedFigures(cirrusReport()).orElseThrow();

        server.verify();
        assertThat(figures.instance()).isEqualTo("<xbrl/>");
        assertThat(figures.labels()).isEqualTo("<linkbase/>");
    }

    @Test
    void aFilingFolderWithNoTaggedFilesGivesNoFiguresAndDownloadsNothingMore() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(requestTo("https://www.sec.gov/Archives/edgar/data/772406/000077240626000018/index.json"))
                .andRespond(withSuccess("{\"directory\":{\"item\":[{\"name\":\"crus-20260328.htm\"}]}}",
                        MediaType.APPLICATION_JSON));

        assertThat(sec.taggedFigures(cirrusReport())).isEmpty();
        server.verify();
    }

    @Test
    void aFolderListingTheSecCannotServeIsAnAccessError() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(requestTo("https://www.sec.gov/Archives/edgar/data/772406/000077240626000018/index.json"))
                .andRespond(withServerError());

        assertThatThrownBy(() -> sec.taggedFigures(cirrusReport()))
                .isInstanceOf(SecClient.SecAccessException.class);
    }

    // ---- Find Who Names My Holding -------------------------------------------------------------------------------

    @Test
    void theHitsOfTheSavedCirrusLogicSearchAreReadWithTheirCompanyFileAndAddress() throws Exception {
        JsonNode response = JsonMapper.builder().build().readTree(Examples.secSearchCirrusLogic());

        List<SecClient.SecSearchHit> hits = SecClient.searchHitsIn(response);

        assertThat(hits).hasSize(23);
        assertThat(hits.getFirst().companyName()).isEqualTo("CIRRUS LOGIC, INC.");
        assertThat(hits.getFirst().isTheReport()).isFalse(); // an exhibit, EX-23.1
        SecClient.SecSearchHit ceva = hits.stream().filter(hit -> hit.cik().equals("0001173489")).findFirst().orElseThrow();
        assertThat(ceva).isEqualTo(new SecClient.SecSearchHit("0001437749-26-006091", "0001173489", "CEVA INC", "CEVA",
                "10-K", "10-K", java.time.LocalDate.parse("2026-02-27"),
                "https://www.sec.gov/Archives/edgar/data/1173489/000143774926006091/ceva20251231_10k.htm"));
        assertThat(ceva.isTheReport()).isTrue();
        // An amendment is found under 10-K too, but is not the annual report. (This hit is made up for the test.)
        assertThat(new SecClient.SecSearchHit("0001437749-26-009999", "0001173489", "CEVA INC", "CEVA", "10-K/A",
                "10-K/A", ceva.filingDate(), ceva.url()).isTheReport()).isFalse();
        // Two tickers: the first is kept. No ticker at all: none.
        assertThat(hits.stream().filter(hit -> hit.cik().equals("0002007825")).findFirst().orElseThrow().ticker())
                .isEqualTo("INFQ");
        assertThat(hits.stream().filter(hit -> hit.cik().equals("0002027033")).findFirst().orElseThrow().ticker())
                .isNull();
    }

    @Test
    void theSearchAsksForTheNameInQuotesInTenKsAndTwentyFsBetweenTheTwoDates() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(requestTo("https://efts.sec.gov/LATEST/search-index?q=%22Cirrus%20Logic%22&forms=10-K,20-F"
                        + "&dateRange=custom&startdt=2025-08-08&enddt=2026-11-08"))
                .andRespond(withSuccess(Examples.secSearchCirrusLogic(), MediaType.APPLICATION_JSON));
        server.expect(requestTo("https://efts.sec.gov/LATEST/search-index?q=%22Johnson%20%26%20Johnson%22&forms=10-K,20-F"
                        + "&dateRange=custom&startdt=2025-08-08&enddt=2026-11-08"))
                .andRespond(withSuccess("{\"hits\":{\"hits\":[]}}", MediaType.APPLICATION_JSON));

        java.time.LocalDate from = java.time.LocalDate.parse("2025-08-08");
        java.time.LocalDate to = java.time.LocalDate.parse("2026-11-08");
        assertThat(sec.searchAnnualReports("Cirrus Logic", from, to)).hasSize(23);
        assertThat(sec.searchAnnualReports("Johnson & Johnson", from, to)).isEmpty();
        server.verify();
    }

    @Test
    void aSearchTheSecCannotAnswerIsAnAccessFailure() {
        RestClient.Builder builder = RestClient.builder();
        MockRestServiceServer server = MockRestServiceServer.bindTo(builder).build();
        SecClient sec = new SecClient(builder.build(), JsonMapper.builder().build(), 10);
        server.expect(org.springframework.test.web.client.match.MockRestRequestMatchers.anything())
                .andRespond(withServerError());

        assertThatThrownBy(() -> sec.searchAnnualReports("Cirrus Logic", java.time.LocalDate.parse("2025-08-08"),
                java.time.LocalDate.parse("2026-11-08")))
                .isInstanceOf(SecClient.SecAccessException.class)
                .hasMessage("The SEC returned HTTP 500 for a request.");
    }
}
