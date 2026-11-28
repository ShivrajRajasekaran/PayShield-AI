package com.payshield.web;

import static org.assertj.core.api.Assertions.assertThat;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.core.MethodParameter;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

class PageExceptionAdviceTest {
    private final PageExceptionAdvice advice = new PageExceptionAdvice();
    private final MockHttpServletResponse response = new MockHttpServletResponse();

    @SuppressWarnings("unused")
    static class Sample { void page(@PathVariable UUID id, @RequestParam UUID from) {} }

    @Test void notFoundRendersTheStyledNotFoundPage() throws Exception {
        var mav = advice.domain(PayShieldException.notFound(), response, null);
        assertThat(mav.getViewName()).isEqualTo("error/404");
        assertThat(mav.getStatus()).isEqualTo(HttpStatus.NOT_FOUND);
    }

    @Test void otherDomainErrorsGoToTheErrorDispatchWithTheirOwnStatus() throws Exception {
        var mav = advice.domain(new PayShieldException(ErrorCode.INTENT_NOT_PAYABLE, "x"), response, null);
        assertThat(mav.isEmpty()).as("handled: nothing rendered here").isTrue();
        assertThat(response.getStatus()).isEqualTo(409);
        assertThat(response.isCommitted()).as("sendError, so Boot renders error/4xx").isTrue();
    }

    @Test void onlyAMalformedPathVariableIsANotFoundPage() throws Exception {
        var m = Sample.class.getDeclaredMethod("page", UUID.class, UUID.class);
        var path = advice.typeMismatch(mismatch(new MethodParameter(m, 0)), response, null);
        assertThat(path.getViewName()).isEqualTo("error/404");

        var query = advice.typeMismatch(mismatch(new MethodParameter(m, 1)), response, null);
        assertThat(query.isEmpty()).isTrue();
        assertThat(response.getStatus()).isEqualTo(400);
    }

    private static MethodArgumentTypeMismatchException mismatch(MethodParameter p) {
        return new MethodArgumentTypeMismatchException("abc", UUID.class, p.getParameterName(), p, new IllegalArgumentException("bad"));
    }
}
