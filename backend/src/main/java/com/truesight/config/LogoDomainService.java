package com.truesight.config;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

/**
 * Finds the website domains of companies without a ticker, for the graph's logos, and remembers each answer (found or
 * not) for as long as the backend runs, so Logo.dev is asked about each company once. They are kept in memory rather
 * than in the database: a domain is only a nicety for a logo.
 *
 * <p>Only answers are remembered. When Logo.dev cannot be reached, nothing is remembered and the rest of the request
 * is not asked about, so a brief outage costs one slow lookup, and every name is asked about again next time. One
 * request also spends at most {@link #BUDGET} asking; names it did not reach are asked about by the next.
 */
@Service
public class LogoDomainService {

    /** The longest one request spends asking Logo.dev. */
    static final Duration BUDGET = Duration.ofSeconds(10);

    /** Past this many remembered names, all are forgotten, so names sent by users cannot fill the memory. */
    static final int MOST_REMEMBERED = 20_000;

    private final LogoDomainClient client;
    private final LongSupplier nanoTime;
    private final Map<String, Optional<String>> known = new ConcurrentHashMap<>();

    @Autowired
    public LogoDomainService(LogoDomainClient client) {
        this(client, System::nanoTime);
    }

    /** For tests, which pass their own clock. */
    LogoDomainService(LogoDomainClient client, LongSupplier nanoTime) {
        this.client = client;
        this.nanoTime = nanoTime;
    }

    /** Each name that has a domain, with its domain, in the order asked. Names without one are left out. */
    public Map<String, String> domainsOf(List<String> companyNames) {
        Map<String, String> found = new LinkedHashMap<>();
        long deadline = nanoTime.getAsLong() + BUDGET.toNanos();
        boolean asking = true;
        for (String name : companyNames) {
            if (name == null || name.isBlank()) continue;
            Optional<String> domain = known.get(name);
            if (domain == null && asking) {
                try {
                    domain = client.domainOf(name);
                    remember(name, domain);
                } catch (LogoDomainClient.Unreachable unreachable) {
                    asking = false;
                }
                if (nanoTime.getAsLong() - deadline > 0) asking = false;
            }
            if (domain != null) domain.ifPresent(d -> found.put(name, d));
        }
        return found;
    }

    private void remember(String name, Optional<String> domain) {
        if (known.size() >= MOST_REMEMBERED) known.clear();
        known.put(name, domain);
    }
}
