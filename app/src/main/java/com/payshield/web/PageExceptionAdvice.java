package com.payshield.web;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.identity.CustomerPrincipal;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.ModelAndView;

/**
 * HTML pages. @RestController is meta-annotated @Controller, so this advice also matches REST controllers, but
 * ApiExceptionHandler (HIGHEST_PRECEDENCE, handles every Exception) is consulted first and always wins there.
 * Not-found renders here; other statuses go through sendError to Boot's /error dispatch, which renders
 * templates/error/{status|4xx|5xx}.html. Anything unhandled reaches that dispatch as a 500.
 */
@ControllerAdvice(annotations = Controller.class)
class PageExceptionAdvice {
    private static final Logger log = LoggerFactory.getLogger(PageExceptionAdvice.class);

    @ExceptionHandler(PayShieldException.class)
    ModelAndView domain(PayShieldException e, HttpServletResponse response, @AuthenticationPrincipal CustomerPrincipal me) throws IOException {
        if (e.code() == ErrorCode.NOT_FOUND) return notFound(me);
        if (e.code().status.is5xxServerError()) log.error("Page failed code={}", e.code(), e);
        response.sendError(e.code().status.value());
        return new ModelAndView();
    }

    /** A malformed id in the URL ("/topups/abc") is a page that does not exist; any other bad parameter is a 400. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ModelAndView typeMismatch(MethodArgumentTypeMismatchException e, HttpServletResponse response,
                              @AuthenticationPrincipal CustomerPrincipal me) throws IOException {
        if (e.getParameter().hasParameterAnnotation(PathVariable.class)) return notFound(me);
        response.sendError(HttpStatus.BAD_REQUEST.value());
        return new ModelAndView();
    }

    /** Exception handlers skip @ModelAttribute methods, so the layout's currentUser is added here. */
    private static ModelAndView notFound(CustomerPrincipal me) {
        var mav = new ModelAndView("error/404", HttpStatus.NOT_FOUND);
        if (me != null) mav.addObject("currentUser", me);
        return mav;
    }
}
