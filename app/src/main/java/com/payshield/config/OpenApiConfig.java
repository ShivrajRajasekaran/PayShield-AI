package com.payshield.config;

import io.swagger.v3.oas.models.Components;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.info.Info;
import io.swagger.v3.oas.models.media.Content;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.ObjectSchema;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.media.StringSchema;
import io.swagger.v3.oas.models.parameters.RequestBody;
import io.swagger.v3.oas.models.responses.ApiResponse;
import io.swagger.v3.oas.models.responses.ApiResponses;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import java.util.List;
import java.util.Map;
import org.springdoc.core.customizers.GlobalOpenApiCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * §14 REST API as OpenAPI 3.1 (springdoc), served to ADMINS only (SecurityConfig). Everything here is description: no secret,
 * key, token or example credential appears in the document. Per-operation security mirrors SecurityConfig exactly:
 * reads need the session; unsafe methods need the session AND the CSRF header; the webhook needs only its HMAC signature.
 */
@Configuration(proxyBeanMethods = false)
class OpenApiConfig {
    static final String PROBLEM = "ProblemDetail", WEBHOOK_EVENT = "WebhookEvent", PROBLEM_JSON = "application/problem+json";

    @Bean
    OpenAPI payShieldOpenApi() {
        return new OpenAPI()
            .info(new Info().title("PayShield API").version("v1").description("""
                Wallet top-ups over (simulated) UPI with a pre-payment health check, idempotent initiation, signed provider webhooks and \
                durable reconciliation. Money is integer **paise** (`amountPaise`); there is no floating-point money anywhere.

                **Authentication.** Customer and admin routes use the browser session established by the sign-in form (`POST /login`). \
                Unsafe methods also need the CSRF token, sent in the header named by the page's `_csrf_header` meta tag. \
                Provider webhooks are authenticated by an HMAC signature over the raw request body (`webhookSignature`), never by session.

                **Idempotency.** `POST /api/v1/topups` and `POST /api/v1/topups/{id}/pay` require an `Idempotency-Key` (8 to 64 letters, \
                digits or hyphens), scoped per customer. The same key with the same body replays the original outcome \
                (`Idempotent-Replayed: true` on pay). The same key with a different body is `409 IDEMPOTENCY_KEY_REUSED`.

                **Errors.** Every error is an RFC 9457 `application/problem+json` body whose `code` is stable \
                (`urn:payshield:problem:<code>`) and whose `detail` never carries internal state. 429 responses carry `Retry-After`.

                **Tracing.** Every response carries `X-Correlation-Id`. A well-formed id sent by the caller (8 to 64 letters, \
                digits or hyphens) is kept; anything else is replaced.

                **Truthfulness.** Payment states are derived only from verified provider evidence. No endpoint can mark a payment paid.
                """))
            .components(new Components()
                .addSecuritySchemes("session", new SecurityScheme().type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.COOKIE).name("PSSESSION")
                    .description("Session cookie from the sign-in form. HttpOnly, SameSite=Lax."))
                .addSecuritySchemes("csrf", new SecurityScheme().type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER).name("X-CSRF-TOKEN")
                    .description("CSRF token of the current session (meta tags `_csrf` / `_csrf_header`). Required on unsafe methods."))
                .addSecuritySchemes("webhookSignature", new SecurityScheme().type(SecurityScheme.Type.APIKEY).in(SecurityScheme.In.HEADER)
                    .name("PayShield-Signature").description("""
                        `t=<unix seconds>,v1=<hex>`, where `v1 = HMAC-SHA256(secret, t + "." + rawBody)` over the exact request bytes. \
                        Several `v1` values may be sent (secret rotation). Deliveries more than 300 s from the server clock are rejected \
                        as replays. The shared secret is provisioned out of band and never appears in this API."""))
                .addSchemas(PROBLEM, problemSchema())
                .addSchemas(WEBHOOK_EVENT, webhookEventSchema()));
    }

    /** Runs after springdoc has built the paths from the controllers. */
    @Bean
    GlobalOpenApiCustomizer payShieldOperationRules() {
        return api -> {
            api.getComponents().addSchemas(PROBLEM, problemSchema());       // replaces springdoc's reflection of ProblemDetail (no `code`)
            api.getPaths().forEach((path, item) -> item.readOperationsMap().forEach((method, op) -> {
                boolean webhook = path.startsWith("/api/v1/webhooks/");
                op.setSecurity(List.of(webhook ? new SecurityRequirement().addList("webhookSignature")
                    : method == PathItem.HttpMethod.GET ? new SecurityRequirement().addList("session")
                    : new SecurityRequirement().addList("session").addList("csrf")));
                if (op.getParameters() != null) {
                    op.getParameters().removeIf(p -> "PayShield-Signature".equals(p.getName()));        // documented as the security scheme
                    op.getParameters().stream().filter(p -> "Idempotency-Key".equals(p.getName())).forEach(p -> p.required(true)
                        .description("Client-generated key, scoped per customer; same key + same body replays, a different body is 409.")
                        .schema(new StringSchema().pattern("^[A-Za-z0-9-]{8,64}$").example("6d596bf8-4ee9-4d35-a24f-83a942315566")));
                }
                if (webhook) op.requestBody(new RequestBody().required(true).description("Raw bytes, verified before parsing; at most 64 KiB.")
                    .content(new Content().addMediaType("application/json", new MediaType().schema(ref(WEBHOOK_EVENT)))));
                standardErrors(op, path, method, webhook);
            }));
        };
    }

    private static void standardErrors(Operation op, String path, PathItem.HttpMethod method, boolean webhook) {
        var responses = op.getResponses() == null ? new ApiResponses() : op.getResponses();
        if (!webhook) {
            responses.putIfAbsent("401", problem("Not signed in (`UNAUTHENTICATED`)."));
            responses.putIfAbsent("403", problem(method == PathItem.HttpMethod.GET ? "Wrong role (`FORBIDDEN`)."
                : "Wrong role (`FORBIDDEN`) or missing/stale CSRF token (`CSRF_INVALID`)."));
        }
        if (path.contains("{")) responses.putIfAbsent("404", problem("Unknown, or not yours: indistinguishable on purpose (`NOT_FOUND`)."));
        responses.putIfAbsent("400", problem("Malformed request (`VALIDATION_FAILED`)."));
        responses.putIfAbsent("500", problem("Unexpected error (`INTERNAL`); no internal detail is returned."));
        // Every error response is a ProblemDetail, including those declared on controllers: springdoc would otherwise give them
        // the method's SUCCESS body type (pay's 409 would claim to return a TopupView).
        responses.forEach((code, r) -> { if (code.charAt(0) >= '4') r.content(problemContent()); });
        if (webhook && responses.get("200") != null) responses.get("200").content(null);         // a 2xx webhook answer has no body
        op.setResponses(responses);
    }

    private static ApiResponse problem(String description) { return new ApiResponse().description(description).content(problemContent()); }
    private static Content problemContent() { return new Content().addMediaType(PROBLEM_JSON, new MediaType().schema(ref(PROBLEM))); }
    @SuppressWarnings("rawtypes")
    private static Schema ref(String name) { return new Schema<>().$ref("#/components/schemas/" + name); }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Schema problemSchema() {
        return new ObjectSchema().description("RFC 9457 problem details with a stable machine `code`.")
            .properties(Map.of(
                "type", new StringSchema().example("urn:payshield:problem:IDEMPOTENCY_KEY_REUSED"),
                "title", new StringSchema().example("Idempotency key reused"),
                "status", new Schema<Integer>().type("integer").example(409),
                "detail", new StringSchema().example("This Idempotency-Key was already used with a different request."),
                "instance", new StringSchema().example("/api/v1/topups/3f2a9c1b-0000-4000-8000-000000000000/pay"),
                "code", new StringSchema().example("IDEMPOTENCY_KEY_REUSED")));
    }

    @SuppressWarnings({"rawtypes", "unchecked"})
    private static Schema webhookEventSchema() {
        var data = new ObjectSchema().properties(Map.of(
            "providerReference", new StringSchema().example("SIM-AB12CD34"),
            "merchantReference", new StringSchema().format("uuid").description("The payment attempt id PayShield sent at initiation."),
            "amountPaise", new Schema<Long>().type("integer").format("int64").example(50000),
            "currency", new StringSchema().example("INR"),
            "status", new StringSchema()._enum(List.of("PENDING", "SUCCEEDED", "FAILED")),
            "recovery", new StringSchema()._enum(List.of("NONE", "REVERSED", "REFUND_PENDING", "REFUNDED"))));
        return new ObjectSchema().description("Provider event. Deduplicated on (provider, eventId); applied monotonically.")
            .properties(Map.of(
                "eventId", new StringSchema().pattern("^[A-Za-z0-9_-]{1,64}$").example("evt_5f0c2a7e"),
                "type", new StringSchema().example("payment.succeeded"),
                "occurredAt", new StringSchema().format("date-time"),
                "data", data));
    }
}
