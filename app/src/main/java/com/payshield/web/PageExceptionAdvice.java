package com.payshield.web;

import com.payshield.common.error.ErrorCode;
import com.payshield.common.error.PayShieldException;
import com.payshield.identity.CustomerPrincipal;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.ModelAndView;

/**
 * HTML pages. @RestController is meta-annotated @Controller, so this advice also matches REST controllers, but
 * ApiExceptionHandler (HIGHEST_PRECEDENCE, handles every Exception) is consulted first and always wins there.
 * Everything not handled here propagates to Boot's /error dispatch, which renders templates/error/{status|4xx}.html.
 */
@ControllerAdvice(annotations = Controller.class)
class PageExceptionAdvice {
    @ExceptionHandler(PayShieldException.class)
    ModelAndView domain(PayShieldException e, @AuthenticationPrincipal CustomerPrincipal me) {
        if (e.code() != ErrorCode.NOT_FOUND) throw e;    // rethrowing the original falls through to the error dispatch
        return notFound(me);
    }

    /** A malformed id in the URL ("/topups/abc") is a page that does not exist, not a bad request. */
    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    ModelAndView malformedPath(@AuthenticationPrincipal CustomerPrincipal me) { return notFound(me); }

    /** Exception handlers skip @ModelAttribute methods, so the layout's currentUser is added here. */
    private static ModelAndView notFound(CustomerPrincipal me) {
        var mav = new ModelAndView("error/404", HttpStatus.NOT_FOUND);
        if (me != null) mav.addObject("currentUser", me);
        return mav;
    }
}
