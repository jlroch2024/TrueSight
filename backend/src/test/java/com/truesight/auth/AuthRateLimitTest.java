package com.truesight.auth;

import com.truesight.common.ApiException;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Wrong passwords and new accounts are limited, each for a while, and the limits forget what is old. */
class AuthRateLimitTest {

    private Instant now = Instant.parse("2026-12-09T09:00:00Z");
    private final AuthRateLimit limits = new AuthRateLimit(new Clock() {
        @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
        @Override public Clock withZone(java.time.ZoneId zone) { return this; }
        @Override public Instant instant() { return now; }
    }, 3);

    @Test
    void tenWrongPasswordsForOneEmailStopItsLoginsForFifteenMinutes() {
        for (int i = 0; i < AuthRateLimit.MOST_FAILED_LOGINS; i++) {
            assertThatCode(() -> limits.checkLogIn("jo@example.com")).doesNotThrowAnyException();
            limits.loginFailed("jo@example.com");
        }

        assertThatThrownBy(() -> limits.checkLogIn("jo@example.com"))
                .isInstanceOfSatisfying(ApiException.class,
                        e -> assertThat(e.status()).isEqualTo(HttpStatus.TOO_MANY_REQUESTS))
                .hasMessage(AuthRateLimit.TOO_MANY_LOGINS);
        assertThatCode(() -> limits.checkLogIn("someone-else@example.com")).doesNotThrowAnyException();

        now = now.plus(AuthRateLimit.LOGIN_WINDOW).plusSeconds(1);
        assertThatCode(() -> limits.checkLogIn("jo@example.com")).doesNotThrowAnyException();
    }

    @Test
    void oneAddressMakesOnlySoManyAccountsAnHour() {
        for (int i = 0; i < 3; i++) limits.takeSignUp("203.0.113.7");

        assertThatThrownBy(() -> limits.takeSignUp("203.0.113.7")).hasMessage(AuthRateLimit.TOO_MANY_SIGN_UPS);
        assertThatCode(() -> limits.takeSignUp("198.51.100.2")).doesNotThrowAnyException();

        now = now.plus(Duration.ofHours(1)).plusSeconds(1);
        assertThatCode(() -> limits.takeSignUp("203.0.113.7")).doesNotThrowAnyException();
    }

    @Test
    void oldEntriesAreDroppedSoTheLimitsCannotGrowWithoutEnd() {
        for (int i = 0; i <= 10_001; i++) limits.loginFailed("guess-" + i + "@example.com");
        now = now.plus(Duration.ofHours(2));

        limits.loginFailed("new@example.com");

        assertThat(limits.keys()).isEqualTo(1);
    }
}
