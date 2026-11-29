package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.ControllerAdvice;
import org.springframework.web.bind.annotation.ModelAttribute;

/** Makes ${currentUser} available to every view without the Thymeleaf security extras module. */
@ControllerAdvice(annotations = Controller.class)
class CurrentUserAdvice {
    @ModelAttribute("currentUser")
    CustomerPrincipal currentUser(@AuthenticationPrincipal CustomerPrincipal user) { return user; }
}
