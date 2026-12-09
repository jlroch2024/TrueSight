package com.truesight.report;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.transaction.annotation.Transactional;

import java.util.Collection;
import java.util.List;
import java.util.Optional;

/** Reads and saves annual reports. */
public interface ReportRepository extends JpaRepository<Report, Long> {

    /** The report with its row locked until the transaction ends, so two servers never change it at once. */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select report from Report report where report.id = :id")
    Optional<Report> findForUpdateById(@Param("id") Long id);

    Optional<Report> findByAccessionNumber(String accessionNumber);

    /** Whether this report's own text matches the pattern, in any capitals, without loading the text. */
    @Query(value = "select exists(select 1 from reports where id = :id and text ~* :pattern)", nativeQuery = true)
    boolean textMatches(@Param("id") Long id, @Param("pattern") String pattern);

    /** The company's newest saved report, if any. */
    Optional<Report> findFirstByCompanyIdOrderByFilingDateDesc(Long companyId);

    /** The id of the company's newest saved report, if any, without loading the report's text. */
    @Query("select r.id from Report r where r.companyId = :companyId order by r.filingDate desc limit 1")
    Optional<Long> findLatestIdByCompanyId(Long companyId);

    /**
     * These companies' reports as {@link ReportInfo}, which leaves out the text (megabytes a report), for the SEC
     * Filing Timeline, which needs only when each was filed and where.
     */
    List<ReportInfo> findInfoByCompanyIdIn(Collection<Long> companyIds);

    /**
     * The company's newest saved report without its text, for the screens that only say which report it is: the
     * holdings list is asked for every moment while a portfolio is analysed.
     */
    Optional<ReportInfo> findFirstInfoByCompanyIdOrderByFilingDateDesc(Long companyId);

    /** These reports without their text, for the graph, which shows only each one's form, date and address. */
    List<ReportInfo> findInfoByIdIn(Collection<Long> ids);

    @Query("select distinct r.companyId from Report r")
    List<Long> findCompanyIdsWithAReport();

    @Transactional
    void deleteByCompanyId(Long companyId);
}
