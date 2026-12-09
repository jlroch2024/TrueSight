package com.truesight.common;

import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Proves every error leaves the backend in the same shape: the right HTTP status and a {@code message}.
 *
 * <p>It uses a small controller that exists only in this test and throws on purpose.
 */
@AutoConfigureMockMvc(addFilters = false) // security is tested separately, in AuthIT
@WebMvcTest(GlobalExceptionHandlerTest.ThrowingController.class)
@Import(GlobalExceptionHandlerTest.ThrowingController.class)
class GlobalExceptionHandlerTest {

    @RestController
    static class ThrowingController {

        @GetMapping("/test/not-found")
        void notFound() {
            throw ApiException.notFound("Portfolio not found.");
        }

        @GetMapping("/test/bad-request")
        void badRequest() {
            throw ApiException.badRequest("The file needs a ticker column.");
        }

        @GetMapping("/test/forbidden")
        void forbidden() {
            throw ApiException.forbidden("This action requires an Analyst role.");
        }

        @GetMapping("/test/number/{id}")
        void number(@PathVariable Long id) {
        }

        @GetMapping("/test/needs-a-parameter")
        void needsAParameter(@RequestParam String decision) {
        }

        @GetMapping("/test/same-email")
        void sameEmail() {
            throw clash("23505", "users_email_key");
        }

        @GetMapping("/test/same-something-else")
        void sameSomethingElse() {
            throw clash("23505", "news_articles_company_id_url_key");
        }

        @GetMapping("/test/broken-check")
        void brokenCheck() {
            throw clash("23514", "holdings_status_check");
        }

        private static DataIntegrityViolationException clash(String state, String rule) {
            return new DataIntegrityViolationException("could not execute statement",
                    new ConstraintViolationException("could not execute statement", new SQLException("x", state), rule));
        }

        @GetMapping("/test/bug")
        void bug() {
            throw new IllegalStateException("database password is hunter2");
        }
    }

    @Autowired
    MockMvc mockMvc;

    @Test
    void anApiExceptionKeepsItsStatusAndMessage() throws Exception {
        mockMvc.perform(get("/test/not-found"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("Portfolio not found."));

        mockMvc.perform(get("/test/bad-request"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("The file needs a ticker column."));

        mockMvc.perform(get("/test/forbidden"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("This action requires an Analyst role."));
    }

    @Test
    void aValueOfTheWrongKindInTheAddressIsABadRequest() throws Exception {
        mockMvc.perform(get("/test/number/abc"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("The request is not valid."));
    }

    @Test
    void aMissingParameterIsABadRequestThatNamesIt() throws Exception {
        mockMvc.perform(get("/test/needs-a-parameter"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value("The request is missing decision."));
    }

    @Test
    void twoSignUpsWithOneEmailAtTheSameMomentGiveTheSecondAConflict() throws Exception {
        mockMvc.perform(get("/test/same-email"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message").value("This email is already registered."));
    }

    @Test
    void anyOtherClashWithAUniqueRuleIsAConflictToo() throws Exception {
        mockMvc.perform(get("/test/same-something-else"))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.message")
                        .value("This was changed at the same moment by another request. Please refresh and try again."));
    }

    @Test
    void anyOtherBrokenDatabaseRuleIsStillTreatedAsABug() throws Exception {
        mockMvc.perform(get("/test/broken-check"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Something went wrong. Please try again."));
    }

    @Test
    void anUnexpectedErrorGivesAPlainMessageAndHidesTheDetails() throws Exception {
        mockMvc.perform(get("/test/bug"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value("Something went wrong. Please try again."));
    }
}
