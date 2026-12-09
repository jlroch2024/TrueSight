package com.truesight.auth;

import com.truesight.common.ApiException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Slows down guessing passwords and making accounts in bulk: at most {@link #MOST_FAILED_LOGINS} wrong passwords for
 * one email in {@link #LOGIN_WINDOW}, and at most {@code truesight.auth.sign-ups-per-hour} new accounts from one
 * address in an hour. Kept in memory, so it starts again when the backend does, which is enough for one server.
 */
@Component
class AuthRateLimit {

    static final int MOST_FAILED_LOGINS = 10;
    static final Duration LOGIN_WINDOW = Duration.ofMinutes(15);
    private static final Duration SIGN_UP_WINDOW = Duration.ofHours(1);
    /** Past this many keys, the ones with nothing recent are dropped, so the maps cannot grow without end. */
    private static final int TIDY_AT = 10_000;

    static final String TOO_MANY_LOGINS = "Too many wrong passwords for this email. Please wait 15 minutes and try again.";
    static final String TOO_MANY_SIGN_UPS = "Too many accounts have been made from here. Please try again later.";

    private final Clock clock;
    private final int signUpsPerHour;
    private final Map<String, Deque<Instant>> failedLogins = new ConcurrentHashMap<>();
    private final Map<String, Deque<Instant>> signUps = new ConcurrentHashMap<>();

    @Autowired
    AuthRateLimit(@Value("${truesight.auth.sign-ups-per-hour:20}") int signUpsPerHour) {
        this(Clock.systemUTC(), signUpsPerHour);
    }

    AuthRateLimit(Clock clock, int signUpsPerHour) {
        this.clock = clock;
        this.signUpsPerHour = signUpsPerHour;
    }

    /** Refuses a login for an email that has had too many wrong passwords lately, whatever the password now. */
    void checkLogIn(String email) {
        if (recent(failedLogins, email, LOGIN_WINDOW) >= MOST_FAILED_LOGINS) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, TOO_MANY_LOGINS);
        }
    }

    /** Counts a wrong password for this email. */
    void loginFailed(String email) {
        add(failedLogins, email);
    }

    /** Counts a new account from this address, or refuses it when the address has made too many this hour. */
    void takeSignUp(String address) {
        if (recent(signUps, address, SIGN_UP_WINDOW) >= signUpsPerHour) {
            throw new ApiException(HttpStatus.TOO_MANY_REQUESTS, TOO_MANY_SIGN_UPS);
        }
        add(signUps, address);
    }

    private int recent(Map<String, Deque<Instant>> times, String key, Duration window) {
        Deque<Instant> found = times.get(key);
        if (found == null) return 0;
        synchronized (found) {
            Instant since = clock.instant().minus(window);
            while (!found.isEmpty() && found.peekFirst().isBefore(since)) found.removeFirst();
            return found.size();
        }
    }

    private void add(Map<String, Deque<Instant>> times, String key) {
        if (times.size() > TIDY_AT) tidy(times);
        Deque<Instant> found = times.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        synchronized (found) {
            found.addLast(clock.instant());
        }
    }

    /** Drops every key with nothing in the last hour, the longer of the two windows. */
    private void tidy(Map<String, Deque<Instant>> times) {
        Instant since = clock.instant().minus(SIGN_UP_WINDOW);
        times.entrySet().removeIf(entry -> {
            synchronized (entry.getValue()) {
                return entry.getValue().isEmpty() || entry.getValue().peekLast().isBefore(since);
            }
        });
    }

    /** How many keys are kept. For tests. */
    int keys() {
        return failedLogins.size() + signUps.size();
    }
}
