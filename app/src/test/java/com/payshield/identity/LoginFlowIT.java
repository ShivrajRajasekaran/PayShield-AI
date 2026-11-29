package com.payshield.identity;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.IntegrationTestBase;
import java.util.Locale;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.mock.web.MockHttpSession;
import org.springframework.security.core.context.SecurityContext;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.test.web.servlet.MockMvc;

/** Real form login against the database: registration -> POST /login -> role landing page. */
class LoginFlowIT extends IntegrationTestBase {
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

    @Test void sessionPrincipalCarriesNoPasswordHash() throws Exception {
        var context = (SecurityContext) signIn(Role.CUSTOMER)
            .getAttribute(HttpSessionSecurityContextRepository.SPRING_SECURITY_CONTEXT_KEY);
        var principal = (CustomerPrincipal) context.getAuthentication().getPrincipal();
        assertThat(principal.getPassword()).isNull();
        assertThat(principal.role()).isEqualTo(Role.CUSTOMER);
    }

    @Test void sessionIdChangesOnLogin() throws Exception {
        var session = new MockHttpSession();
        var anonymousId = session.getId();
        var credentials = register(Role.CUSTOMER);
        // Fixation protection only rotates a session the client actually presented (JSESSIONID), so mimic the cookie.
        mvc.perform(post("/login").session(session).with(csrf())
                .with(request -> { request.setRequestedSessionId(anonymousId); return request; })
                .param("username", credentials.email()).param("password", credentials.password()))
           .andExpect(redirectedUrl("/"));
        assertThat(session.getId()).isNotEqualTo(anonymousId);
    }

    @Test void logoutEndsTheSession() throws Exception {
        var session = signIn(Role.CUSTOMER);
        mvc.perform(post("/logout").session(session).with(csrf())).andExpect(redirectedUrl("/login?logout"));
        assertThat(session.isInvalid()).isTrue();
        mvc.perform(get("/").session(session)).andExpect(redirectedUrl("/login"));
    }

    @Test void wrongPasswordReturnsToLoginWithAccessibleError() throws Exception {
        var credentials = register(Role.CUSTOMER);
        mvc.perform(post("/login").with(csrf()).param("username", credentials.email()).param("password", "not-the-password"))
           .andExpect(redirectedUrl("/login?error"));
        mvc.perform(get("/login").param("error", ""))
           .andExpect(content().string(containsString("role=\"alert\"")))
           .andExpect(content().string(containsString("aria-describedby=\"signin-error\"")));
    }

    /** Anti-enumeration: an unknown email is indistinguishable from a wrong password. */
    @Test void unknownEmailFailsExactlyLikeWrongPassword() throws Exception {
        mvc.perform(post("/login").with(csrf()).param("username", UUID.randomUUID() + "@payshield.test").param("password", "whatever-pw"))
           .andExpect(redirectedUrl("/login?error"));
    }

    /** Brute force: after five wrong passwords even the RIGHT one is refused, without checking it, until the cooldown ends. */
    @Test void repeatedFailuresLockTheAccountTemporarily() throws Exception {
        var credentials = register(Role.CUSTOMER);
        for (int i = 0; i < LoginThrottle.FREE_FAILURES; i++)
            mvc.perform(post("/login").with(csrf()).param("username", credentials.email()).param("password", "wrong-" + i))
               .andExpect(redirectedUrl("/login?error"));
        mvc.perform(post("/login").with(csrf()).param("username", credentials.email()).param("password", credentials.password()))
           .andExpect(redirectedUrl("/login?locked"));
        mvc.perform(get("/login").param("locked", ""))
           .andExpect(content().string(containsString("Too many sign-in attempts")));
    }

    /** Anti-enumeration holds under the lock too: an unknown email is throttled exactly like a real one. */
    @Test void unknownEmailIsThrottledLikeARealOne() throws Exception {
        String unknown = UUID.randomUUID() + "@payshield.test";
        for (int i = 0; i < LoginThrottle.FREE_FAILURES; i++)
            mvc.perform(post("/login").with(csrf()).param("username", unknown).param("password", "wrong")).andExpect(redirectedUrl("/login?error"));
        mvc.perform(post("/login").with(csrf()).param("username", unknown).param("password", "wrong")).andExpect(redirectedUrl("/login?locked"));
    }

    private record Credentials(String email, String password) {}

    private Credentials register(Role role) {
        var credentials = new Credentials(UUID.randomUUID() + "@payshield.test", UUID.randomUUID().toString());
        registration.register(credentials.email(), credentials.password(), role);
        return credentials;
    }

    /** Signs in with a padded, upper-case email (login normalises like registration) and returns the authenticated session. */
    private MockHttpSession signIn(Role role) throws Exception {
        var credentials = register(role);
        var login = mvc.perform(post("/login").with(csrf())
                .param("username", " " + credentials.email().toUpperCase(Locale.ROOT) + " ").param("password", credentials.password()))
            .andExpect(redirectedUrl("/"))
            .andReturn();
        return (MockHttpSession) login.getRequest().getSession(false);
    }
}
