package com.payshield;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.*;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.user;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import com.jayway.jsonpath.JsonPath;
import com.payshield.support.IntegrationTestBase;
import com.payshield.support.TestUsers;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.web.servlet.MockMvc;

/** Task 4.4: the §14 REST API documented as OpenAPI 3.1 + Swagger UI, admin-only, without a single secret. */
class OpenApiIT extends IntegrationTestBase {
    @Autowired MockMvc mvc;

    String spec() throws Exception {
        return mvc.perform(get("/v3/api-docs").with(user(TestUsers.admin()))).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
    }

    @Test void theSpecIsOpenApi31AndCoversEverySection14Endpoint() throws Exception {
        String spec = spec();
        assertThat((String) JsonPath.read(spec, "$.openapi")).startsWith("3.1");
        Map<String, List<String>> section14 = Map.of(
            "/api/v1/topups", List.of("post"), "/api/v1/topups/{id}", List.of("get"), "/api/v1/topups/{id}/risk", List.of("post"),
            "/api/v1/topups/{id}/pay", List.of("post"), "/api/v1/wallet", List.of("get"), "/api/v1/wallet/entries", List.of("get"),
            "/api/v1/webhooks/{provider}", List.of("post"), "/api/v1/admin/reconciliation", List.of("get"),
            "/api/v1/admin/reconciliation/{id}/recheck", List.of("post"), "/api/v1/admin/reconciliation/{id}/report", List.of("get"));
        section14.forEach((path, methods) -> methods.forEach(m ->
            assertThat(JsonPath.<Map<String, Object>>read(spec, "$.paths['" + path + "']")).as(path).containsKey(m)));
        // only the JSON API: no pages, no actuator, and no "mark paid" anywhere
        assertThat((Map<String, ?>) JsonPath.read(spec, "$.paths")).allSatisfy((p, v) -> assertThat(p).startsWith("/api/v1/"));
        assertThat(spec).doesNotContainIgnoringCase("mark-paid").doesNotContain("/actuator");
    }

    @Test void securitySchemesAndPerOperationRequirementsAreAccurate() throws Exception {
        String spec = spec();
        assertThat((Map<String, ?>) JsonPath.read(spec, "$.components.securitySchemes")).containsKeys("session", "csrf", "webhookSignature");
        assertThat((String) JsonPath.read(spec, "$.components.securitySchemes.webhookSignature.name")).isEqualTo("PayShield-Signature");
        assertThat((String) JsonPath.read(spec, "$.components.securitySchemes.session.in")).isEqualTo("cookie");
        // unsafe methods need the session AND the CSRF header; reads only the session; the webhook only its HMAC
        assertThat(JsonPath.<List<Map<String, ?>>>read(spec, "$.paths['/api/v1/topups/{id}/pay'].post.security")).singleElement()
            .satisfies(req -> assertThat(req).containsOnlyKeys("session", "csrf"));
        assertThat(JsonPath.<List<Map<String, ?>>>read(spec, "$.paths['/api/v1/wallet'].get.security")).singleElement()
            .satisfies(req -> assertThat(req).containsOnlyKeys("session"));
        assertThat(JsonPath.<List<Map<String, ?>>>read(spec, "$.paths['/api/v1/webhooks/{provider}'].post.security")).singleElement()
            .satisfies(req -> assertThat(req).containsOnlyKeys("webhookSignature"));
    }

    @Test void idempotencyKeyProblemDetailAndKeyErrorsAreDocumented() throws Exception {
        String spec = spec();
        assertThat(JsonPath.<List<String>>read(spec, "$.paths['/api/v1/topups/{id}/pay'].post.parameters[*].name")).contains("Idempotency-Key");
        assertThat(JsonPath.<List<String>>read(spec, "$.paths['/api/v1/topups'].post.parameters[*].name")).contains("Idempotency-Key");
        assertThat((Map<String, ?>) JsonPath.read(spec, "$.components.schemas.ProblemDetail.properties")).containsKeys("type", "title", "status", "detail", "code");
        assertThat((Map<String, ?>) JsonPath.read(spec, "$.paths['/api/v1/topups/{id}/pay'].post.responses")).containsKeys("200", "401", "403", "404", "409");
        assertThat((String) JsonPath.read(spec, "$.paths['/api/v1/topups/{id}/pay'].post.responses['409'].content['application/problem+json'].schema.$ref"))
            .endsWith("/ProblemDetail");
        assertThat((Map<String, ?>) JsonPath.read(spec, "$.paths['/api/v1/webhooks/{provider}'].post.responses")).containsKeys("200", "400", "401", "413");
        // no error documented with a success schema, and no invented body for the webhook's 2xx
        var errorRefs = new java.util.ArrayList<String>();
        JsonPath.<Map<String, Map<String, Map<String, Object>>>>read(spec, "$.paths").forEach((path, ops) -> ops.forEach((method, op) ->
            ((Map<String, Map<String, Object>>) op.get("responses")).forEach((status, response) -> {
                if (status.charAt(0) < '4') return;
                assertThat(response).as(method + " " + path + " " + status).containsKey("content");
                ((Map<String, Map<String, Map<String, String>>>) response.get("content")).forEach((type, media) -> {
                    assertThat(type).as(method + " " + path + " " + status).isEqualTo("application/problem+json");
                    errorRefs.add(media.get("schema").get("$ref"));
                });
            })));
        assertThat(errorRefs).isNotEmpty().allSatisfy(ref -> assertThat(ref).endsWith("/ProblemDetail"));
        assertThat(JsonPath.<Map<String, Object>>read(spec, "$.paths['/api/v1/webhooks/{provider}'].post.responses['200']")).doesNotContainKey("content");
        assertThat((String) JsonPath.read(spec, "$.paths['/api/v1/topups/{id}/pay'].post.responses['200'].content['application/json'].schema.$ref"))
            .endsWith("/TopupView");
        assertThat((Map<String, ?>) JsonPath.read(spec, "$.paths['/api/v1/topups/{id}/risk'].post.responses")).containsKey("429");
    }

    @Test void theDocumentLeaksNoSecretOrInternalDetail() throws Exception {
        assertThat(spec()).doesNotContain("whsec_", "Bearer ", "test-sim-api-key", "sim-api-key", "PAYSHIELD_WEBHOOK_SECRET", "password_hash",
                                          "payload_hash", "@payshield.test", "localhost:8090");
    }

    @Test void onlyAdminsSeeTheDocsAndTheUiKeepsAStrictScriptPolicy() throws Exception {
        mvc.perform(get("/v3/api-docs")).andExpect(status().isUnauthorized()).andExpect(jsonPath("$.code").value("UNAUTHENTICATED"));
        mvc.perform(get("/v3/api-docs").with(user(TestUsers.customer()))).andExpect(status().isForbidden()).andExpect(jsonPath("$.code").value("FORBIDDEN"));
        mvc.perform(get("/swagger-ui/index.html")).andExpect(status().is3xxRedirection()).andExpect(redirectedUrl("/login"));
        mvc.perform(get("/swagger-ui/index.html").with(user(TestUsers.customer()))).andExpect(status().isForbidden());
        mvc.perform(get("/swagger-ui/index.html").with(user(TestUsers.admin()))).andExpect(status().isOk())
            .andExpect(header().string("Content-Security-Policy", allOf(containsString("script-src 'self'"),
                containsString("style-src 'self' 'unsafe-inline'"), not(containsString("script-src 'self' 'unsafe-inline'")))));
        // the relaxation is scoped: every app page keeps the strict policy
        mvc.perform(get("/login")).andExpect(header().string("Content-Security-Policy", not(containsString("unsafe-inline"))));
        mvc.perform(get("/admin/reconciliation").with(user(TestUsers.admin())))
            .andExpect(header().string("Content-Security-Policy", not(containsString("unsafe-inline"))));
    }

    @Test void tryItOutIsLimitedToReads() throws Exception {
        String config = mvc.perform(get("/v3/api-docs/swagger-config").with(user(TestUsers.admin()))).andExpect(status().isOk())
            .andReturn().getResponse().getContentAsString();
        assertThat(JsonPath.<List<String>>read(config, "$.supportedSubmitMethods")).containsExactly("get");
    }
}
