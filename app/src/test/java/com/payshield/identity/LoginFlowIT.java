package com.payshield.identity;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.IntegrationTest;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.test.web.servlet.MockMvc;

/** Real form login against the database: registration -> POST /login -> role landing page. */
@IntegrationTest
class LoginFlowIT {
    @Autowired MockMvc mvc;
    @Autowired CustomerRegistration registration;

    @Test void customerLandsOnWallet() throws Exception {
        var session = signIn(Role.CUSTOMER);
        mvc.perform(get("/").session(session)).andExpect(redirectedUrl("/wallet"));
    }

    @Test void adminLandsOnReconciliation() throws Exception {
        var session = signIn(Role.ADMIN);
        mvc.perform(get("/").session(session)).andExpect(redirectedUrl("/admin/reconciliation"));
        mvc.perform(get("/admin/reconciliation").session(session)).andExpect(status().isOk())
           .andExpect(content().string(containsString(">Admin</span>")));
    }

    @Test void wrongPasswordReturnsToLoginWithAccessibleError() throws Exception {
        var email = UUID.randomUUID() + "@payshield.test";
        registration.register(email, UUID.randomUUID().toString(), Role.CUSTOMER);
        mvc.perform(post("/login").with(csrf()).param("username", email).param("password", "not-the-password"))
           .andExpect(redirectedUrl("/login?error"));
        mvc.perform(get("/login").param("error", ""))
           .andExpect(content().string(containsString("role=\"alert\"")))
           .andExpect(content().string(containsString("aria-describedby=\"signin-error\"")));
    }

    /** Signs in with a mixed-case email (lookup is case-insensitive) and returns the authenticated session. */
    private MockHttpSession signIn(Role role) throws Exception {
        var email = UUID.randomUUID() + "@payshield.test";
        var password = UUID.randomUUID().toString();
        registration.register(email, password, role);
        var login = mvc.perform(post("/login").with(csrf())
                .param("username", email.toUpperCase(Locale.ROOT)).param("password", password))
            .andExpect(redirectedUrl("/"))
            .andReturn();
        return (MockHttpSession) login.getRequest().getSession(false);
    }
}
