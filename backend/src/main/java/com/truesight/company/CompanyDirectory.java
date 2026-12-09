package com.truesight.company;

import com.truesight.common.DatabaseLock;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The one way to get a company: finds it if TrueSight already knows it, otherwise creates it. Never create a
 * {@link Company} any other way.
 *
 * <p>Used by the annual report story (for each holding's company) and the AI story (for every supplier and customer it
 * finds). Because both go through here, the same company is one row, whoever finds it first.
 *
 * <p>Matching is, in order: the SEC company number ({@code cik}); then an exact match on {@link #nameKey the tidied
 * name} of {@code name} or any {@code otherNames}, against every name TrueSight has already stored; then the same
 * stock {@code ticker}, but only when the names also agree ({@link CompanyNameKeys#namesAgree}: "Sony" and "Sony
 * Group"); otherwise a new company is created. A ticker alone never joins two companies, in case the AI gave a wrong
 * one. Two different names are only ever the same company when one of these matches: when unsure, they are kept
 * apart, because merging two different companies is worse than showing one company twice.
 */
@Service
public class CompanyDirectory {

    /**
     * Endings ignored when comparing names, because they say nothing about which company it is. Each is a single
     * word once punctuation and capitals are gone, e.g. "N.V." becomes "nv". Only ever removed from the end of a
     * name, one word at a time, so "Group Dynamics" keeps "Group": "Dynamics" is not one of these, so nothing is
     * removed.
     *
     * <p>They cover both ways a company is written: the SEC's own list of companies, which holdings are named from
     * ("NVIDIA CORP", "TAIWAN SEMICONDUCTOR MANUFACTURING CO LTD"), and the names reports use for suppliers and
     * customers ("NVIDIA Corporation", "Taiwan Semiconductor Manufacturing Company Limited"). "Group" and "Holding"
     * are kept: they can tell two different companies apart, and when unsure, names are kept apart.
     */
    private static final Set<String> IGNORED_ENDINGS = Set.of(
            "inc", "incorporated", "corp", "corporation", "co", "company", "ltd", "limited",
            "plc", "nv", "sa", "ag", "se", "llc", "lp");

    /**
     * What the SEC writes after a slash at the end of a name: where the company is registered ("QUALCOMM INC/DE",
     * "/MD", "/CAN"), or that the shares are American depositary receipts ("/ADR"). Never part of the name itself.
     */
    private static final Pattern SEC_REGISTRATION_MARK = Pattern.compile("\\s*/\\s*[A-Za-z]+\\s*/?\\s*$");

    private final CompanyRepository companies;
    private final CompanyNameRepository names;
    private final DatabaseLock lock;
    private final TransactionTemplate shortTransaction;

    public CompanyDirectory(CompanyRepository companies, CompanyNameRepository names, DatabaseLock lock,
                            PlatformTransactionManager transactions) {
        this.companies = companies;
        this.names = names;
        this.lock = lock;
        this.shortTransaction = new TransactionTemplate(transactions);
        this.shortTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    /**
     * Finds or creates a company, and remembers every name it has been seen under.
     *
     * @param name       the company's name, as written, e.g. "Taiwan Semiconductor Manufacturing Company Limited"
     * @param cik        the SEC company number, or null if it does not file with the SEC
     * @param ticker     its stock ticker, or null if unknown. The same ticker joins a company to an existing one only
     *                   when their names also agree
     * @param otherNames other names for it, such as the AI's {@code alsoKnownAs} ("TSMC"). Empty values are ignored
     */
    @Transactional
    public Company findOrCreate(String name, String cik, String ticker, Collection<String> otherNames) {
        List<String> allNames = new ArrayList<>();
        allNames.add(name);
        otherNames.stream().filter(n -> n != null && !n.isBlank()).forEach(allNames::add);

        Company company = find(cik, ticker, allNames);
        if (company == null) {
            // Analyses of different companies run at once and often name the same new supplier. A new company is created
            // in a short transaction of its own, one at a time on every server, so it can never be created twice, and the
            // analysis holding this transaction open for minutes never holds the lock.
            Long id = shortTransaction.execute(status -> {
                lock.lock("company-directory");
                Company again = find(cik, ticker, allNames);
                return again != null ? again.getId() : companies.save(new Company(name, cik, ticker)).getId();
            });
            company = companies.findById(id).orElseThrow();
        }
        if (company.getCik() == null && cik != null) {
            company.setCik(cik);
        }
        if (company.getTicker() == null && ticker != null) {
            company.setTicker(ticker);
        }
        Long companyId = company.getId();
        // Names are remembered the same way, so two analyses adding one name cannot clash.
        shortTransaction.executeWithoutResult(status -> {
            lock.lock("company-directory");
            remember(companyId, allNames);
        });
        return company;
    }

    private Company find(String cik, String ticker, List<String> allNames) {
        Company company = cik == null ? null : companies.findByCik(cik).orElse(null);
        for (int i = 0; company == null && i < allNames.size(); i++) {
            String key = nameKey(allNames.get(i));
            // A name of punctuation alone has no key and matches nothing: otherwise every such name would be one company.
            if (key.isEmpty()) continue;
            company = names.findByNameKey(key)
                    .flatMap(known -> companies.findById(known.getCompanyId()))
                    .orElse(null);
        }
        if (company == null && ticker != null && !ticker.isBlank()) {
            company = withSameTickerAndAgreeingName(ticker.strip(), cik, allNames);
        }
        return company;
    }

    /**
     * A name tidied for comparison: capitals and punctuation are ignored, the SEC's registration mark after a slash
     * is dropped, and an ending such as "Inc.", "Corp", "Company", "Ltd.", "Limited" or "N.V." is dropped from the
     * end, one word at a time (so "Co., Ltd." loses both). Accents are dropped ("Société" is "societe"), and the letters
     * of every alphabet are kept, so a name written in Chinese or Japanese has a key of its own. Two names with the same
     * key are the same company; a name of punctuation alone has an empty key, which matches nothing.
     */
    public static String nameKey(String name) {
        String plain = Normalizer.normalize(SEC_REGISTRATION_MARK.matcher(name).replaceFirst(""), Normalizer.Form.NFKD)
                .replaceAll("\\p{M}", "");
        String cleaned = plain
                .toLowerCase(Locale.ROOT)
                .replace(".", "")
                .replaceAll("[^\\p{L}\\p{N}\\s]", " ")
                .trim()
                .replaceAll("\\s+", " ");
        if (cleaned.isEmpty()) {
            return cleaned;
        }

        List<String> words = new ArrayList<>(Arrays.asList(cleaned.split(" ")));
        while (words.size() > 1 && IGNORED_ENDINGS.contains(words.get(words.size() - 1))) {
            words.remove(words.size() - 1);
        }
        return String.join(" ", words);
    }

    /**
     * A ticker as the AI gave it, tidied: capitals, no spaces, and only letters, digits, dots and dashes, 1 to 10
     * characters ("BRK.B", "SONY"). Anything else, such as an empty answer or "NYSE: SONY", is no ticker at all (null).
     * The AI's ticker comes from its own knowledge, so it is never trusted further than this.
     */
    public static String cleanTicker(String ticker) {
        if (ticker == null) {
            return null;
        }
        String tidy = ticker.strip().toUpperCase(Locale.ROOT);
        return tidy.matches("[A-Z0-9][A-Z0-9.\\-]{0,9}") ? tidy : null;
    }

    /**
     * The existing company with this ticker whose name, or any name it has been seen under, agrees with one of these
     * names. Never one with a different SEC number. If several fit, the oldest.
     */
    private Company withSameTickerAndAgreeingName(String ticker, String cik, List<String> allNames) {
        return companies.findByTickerIgnoreCase(ticker).stream()
                .filter(candidate -> cik == null || candidate.getCik() == null || cik.equals(candidate.getCik()))
                .filter(candidate -> knownNames(candidate).anyMatch(
                        known -> allNames.stream().anyMatch(written -> CompanyNameKeys.namesAgree(known, written))))
                .min(Comparator.comparing(Company::getId))
                .orElse(null);
    }

    /** The company's own name and every other name it has been seen under. */
    Stream<String> knownNames(Company company) {
        return Stream.concat(Stream.of(company.getName()),
                names.findByCompanyId(company.getId()).stream().map(CompanyName::getName));
    }

    /** Stores each name not seen before, so it is matched straight away next time. */
    void remember(Company company, List<String> allNames) {
        remember(company.getId(), allNames);
    }

    private void remember(Long companyId, List<String> allNames) {
        for (String name : allNames) {
            String key = nameKey(name);
            if (!key.isEmpty() && !names.existsByNameKey(key)) {
                names.save(new CompanyName(companyId, name.trim(), key));
            }
        }
    }
}
