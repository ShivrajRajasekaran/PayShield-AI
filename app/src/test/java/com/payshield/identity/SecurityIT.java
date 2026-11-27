package com.payshield.identity;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.IntegrationTest;
import com.payshield.support.TestUsers;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;

@IntegrationTest
class SecurityIT {
    @Autowired MockMvc mvc;

    @Test void anonymousPageRedirectsToLogin() throws Exception {
        // Security 7 issues a relative Location ("/login"), which the old "**/login" pattern does not match.
        mvc.perform(get("/wallet")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
    }
    @Test void anonymousApiGets401NotRedirect() throws Exception {
        mvc.perform(get("/api/v1/wallet")).andExpect(status().isUnauthorized()).andExpect(header().doesNotExist("Location"));
    }
    @Test void loginPageRendersWithCsrf() throws Exception {
        mvc.perform(get("/login")).andExpect(status().isOk())
           .andExpect(content().string(containsString("name=\"_csrf\"")));
    }
    @Test void customerCannotReachAdmin() throws Exception {
        // Pages keep Spring's default 403 (error page), not the API's ProblemDetail JSON.
        mvc.perform(get("/admin/reconciliation").with(user(TestUsers.customer())))
           .andExpect(status().isForbidden()).andExpect(content().string(""));
    }
    @Test void adminCannotReachCustomerWallet() throws Exception {
        expectProblem(mvc.perform(get("/api/v1/wallet").with(user(TestUsers.admin()))), "FORBIDDEN");
    }
    @Test void apiPostWithoutCsrfIsRejectedAsCsrfInvalid() throws Exception {
        expectProblem(mvc.perform(post("/api/v1/topups").with(user(TestUsers.customer()))), "CSRF_INVALID");
    }
    @Test void apiPostWithStaleCsrfTokenIsRejectedAsCsrfInvalid() throws Exception {
        expectProblem(mvc.perform(post("/api/v1/topups").with(user(TestUsers.customer())).with(csrf().useInvalidToken())), "CSRF_INVALID");
    }
    @Test void customerHittingAdminApiGetsForbiddenProblem() throws Exception {
        expectProblem(mvc.perform(get("/api/v1/admin/anything").with(user(TestUsers.customer()))), "FORBIDDEN");
    }
    @Test void securityHeadersPresent() throws Exception {
        mvc.perform(get("/login"))
           .andExpect(header().string("Content-Security-Policy", containsString("script-src 'self'")))
           .andExpect(header().string("Content-Security-Policy", org.hamcrest.Matchers.not(containsString("unsafe-inline"))))
           .andExpect(header().string("X-Frame-Options", "DENY"));
    }

    private static void expectProblem(ResultActions result, String code) throws Exception {
        result.andExpect(status().isForbidden())
              .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
              .andExpect(jsonPath("$.status").value(403))
              .andExpect(jsonPath("$.type").value("urn:payshield:problem:" + code))
              .andExpect(jsonPath("$.code").value(code));
    }
}
