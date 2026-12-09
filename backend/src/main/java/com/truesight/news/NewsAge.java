package com.truesight.news;

import java.time.Duration;
import java.time.Instant;

/**
 * How old news may be and still matter. Articles are kept, but an old one is never sent to the AI again and never
 * becomes a new alert: without this, a portfolio created today would get alerts for events from months ago, and every
 * Check News would resend the headlines the AI never got to.
 */
final class NewsAge {

    /** The newest week of news is fetched (see NewsCheckJob), so only that week is judged. */
    static final Duration JUDGED_WITHIN = Duration.ofDays(7);

    /** An event becomes an alert while it is at most two weeks old. */
    static final Duration ALERTED_WITHIN = Duration.ofDays(14);

    private NewsAge() {
    }

    /** The oldest publication time still judged, as of {@code now}. */
    static Instant judgedSince(Instant now) {
        return now.minus(JUDGED_WITHIN);
    }

    /** The oldest publication time that still becomes an alert, as of {@code now}. */
    static Instant alertedSince(Instant now) {
        return now.minus(ALERTED_WITHIN);
    }
}
