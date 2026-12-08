package com.truesight.config;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The secret login tokens are signed with: optional on a laptop, required on the live site. */
class SigningSecretTest {

    private static final String SECRET = "a-secret-of-at-least-thirty-two-characters";

    @Test
    void theLiveSiteRefusesToStartWithoutASecret() {
        assertThatThrownBy(() -> SecurityConfig.tokenSigningKey("", true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("JWT_SECRET must be set on the live site.");
        assertThatThrownBy(() -> SecurityConfig.tokenSigningKey(null, true))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void aLaptopWithoutASecretGetsARandomOne() {
        assertThat(SecurityConfig.tokenSigningKey("", false).getEncoded()).hasSize(32);
        assertThat(SecurityConfig.tokenSigningKey("", false).getEncoded())
                .isNotEqualTo(SecurityConfig.tokenSigningKey("", false).getEncoded());
    }

    @Test
    void aSecretThatIsSetIsUsedAndATooShortOneIsRefused() {
        assertThat(SecurityConfig.tokenSigningKey(SECRET, true).getEncoded()).isEqualTo(SECRET.getBytes());
        assertThatThrownBy(() -> SecurityConfig.tokenSigningKey("short", false))
                .hasMessage("JWT_SECRET must be at least 32 characters.");
    }
}
