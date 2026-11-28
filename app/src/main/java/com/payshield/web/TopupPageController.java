package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.TopupService;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/** The top-up status page. Which controls appear is decided by {@link TopupControls}, never by the page script. */
@Controller
class TopupPageController {
    private final TopupService topups;
    TopupPageController(TopupService topups) { this.topups = topups; }

    @GetMapping("/topups/{id}")
    String topup(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, Model model) {
        var topup = topups.get(me.id(), id);   // PayShieldException NOT_FOUND → PageExceptionAdvice → error/404
        model.addAttribute("topup", topup);
        model.addAttribute("controls", TopupControls.of(topup.view()));
        return "topup";
    }
}
