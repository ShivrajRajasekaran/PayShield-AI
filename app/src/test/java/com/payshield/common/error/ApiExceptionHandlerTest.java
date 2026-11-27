package com.payshield.common.error;

import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.ResultActions;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.*;

class ApiExceptionHandlerTest {
    record Body(@NotBlank String name) {}

    @RestController
    static class Probe {
        @PostMapping("/probe") String echo(@Valid @RequestBody Body body) { return body.name(); }
        @GetMapping("/probe/header") String header(@RequestHeader("X-Required") String value) { return value; }
        @GetMapping("/probe/slow") void slow() { throw new PayShieldException(ErrorCode.RECHECK_TOO_SOON, "Try again shortly.", Duration.ofMillis(1500)); }
        @GetMapping("/probe/boom") void boom() { throw new IllegalStateException("org.secret.Thing failed for user@example.com"); }
    }

    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new Probe()).setControllerAdvice(new ApiExceptionHandler()).build();

    @Test void malformedJsonIs400Problem() throws Exception {
        expectProblem(mvc.perform(post("/probe").contentType(MediaType.APPLICATION_JSON).content("{\"name\":")), 400, "VALIDATION_FAILED");
    }
    @Test void beanValidationFailureIs400Problem() throws Exception {
        expectProblem(mvc.perform(post("/probe").contentType(MediaType.APPLICATION_JSON).content("{\"name\":\" \"}")), 400, "VALIDATION_FAILED");
    }
    @Test void unsupportedContentTypeIs415Problem() throws Exception {
        expectProblem(mvc.perform(post("/probe").contentType(MediaType.TEXT_PLAIN).content("x")), 415, "UNSUPPORTED_MEDIA_TYPE");
    }
    @Test void missingRequiredHeaderIs400Problem() throws Exception {
        expectProblem(mvc.perform(get("/probe/header")), 400, "VALIDATION_FAILED");
    }
    @Test void domainExceptionKeepsCodeDetailAndRetryAfterRoundedUp() throws Exception {
        expectProblem(mvc.perform(get("/probe/slow")), 429, "RECHECK_TOO_SOON")
            .andExpect(jsonPath("$.detail").value("Try again shortly."))
            .andExpect(header().string("Retry-After", "2"));
    }
    @Test void unexpectedExceptionIs500ProblemWithoutItsMessage() throws Exception {
        expectProblem(mvc.perform(get("/probe/boom")), 500, "INTERNAL")
            .andExpect(content().string(not(containsString("secret"))))
            .andExpect(content().string(not(containsString("@example.com"))));
    }

    private static ResultActions expectProblem(ResultActions result, int status, String code) throws Exception {
        return result.andExpect(status().is(status))
              .andExpect(content().contentTypeCompatibleWith(MediaType.APPLICATION_PROBLEM_JSON))
              .andExpect(jsonPath("$.type").value("urn:payshield:problem:" + code))
              .andExpect(jsonPath("$.code").value(code))
              .andExpect(jsonPath("$.title").value(code.replace('_', ' ').toLowerCase()))
              .andExpect(content().string(not(containsString("Exception"))))
              .andExpect(content().string(not(containsString("org."))));
    }
}
