package com.payshield.web;

import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.payshield.support.IntegrationTest;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;

/**
 * The prod asset chain (application-prod.yml): ES modules are served under a per-build prefix, /{version}/js/..., so their
 * relative imports inherit the version. Found on the prod container: Security only allowed /js/**, so every versioned
 * script was redirected to the sign-in page and the UI loaded without JavaScript.
 */
@IntegrationTest
@TestPropertySource(properties = {
    "spring.web.resources.chain.enabled=true",
    "spring.web.resources.chain.strategy.fixed.enabled=true", "spring.web.resources.chain.strategy.fixed.paths=/js/**",
    "spring.web.resources.chain.strategy.fixed.version=b1d5e7c0ffee",
    "spring.web.resources.chain.strategy.content.enabled=true", "spring.web.resources.chain.strategy.content.paths=/css/**"})
class StaticAssetsIT {
    @Autowired MockMvc mvc;

    @Test void versionedModulesAndTheirRelativeImportsAreServedAnonymously() throws Exception {
        mvc.perform(get("/b1d5e7c0ffee/js/app.js")).andExpect(status().isOk());
        mvc.perform(get("/b1d5e7c0ffee/js/api.js")).andExpect(status().isOk());       // what `import './api.js'` resolves to
    }

    @Test void pagesReferenceTheVersionedUrls() throws Exception {
        mvc.perform(get("/login")).andExpect(status().isOk())
           .andExpect(content().string(containsString("/b1d5e7c0ffee/js/app.js")))
           .andExpect(content().string(containsString("/css/app-")));            // content-hashed stylesheet
    }

    @Test void theVersionPrefixDoesNotOpenAnythingElse() throws Exception {
        mvc.perform(get("/b1d5e7c0ffee/wallet")).andExpect(status().is3xxRedirection());   // still requires sign-in
        mvc.perform(get("/b1d5e7c0ffee/js/../admin/reconciliation")).andExpect(status().is4xxClientError());
    }
}
