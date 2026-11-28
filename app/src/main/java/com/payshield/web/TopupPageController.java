package com.payshield.web;

import static com.payshield.payment.state.CustomerView.*;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.TopupService;
import com.payshield.payment.state.CustomerView;
import java.util.EnumSet;
import java.util.Set;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/** The top-up status page. Which controls appear is decided here from the server's view, never by the page script. */
@Controller
class TopupPageController {
    /** A provider status check can still move these forward; an escalated (UNDER_REVIEW) attempt is left to the team. */
    private static final Set<CustomerView> CHECKABLE = EnumSet.of(VERIFYING, PENDING, PAID_CREDIT_PENDING);
    /** Money may be in flight: a second payment could be a double charge. */
    private static final Set<CustomerView> HOLD = EnumSet.of(VERIFYING, PENDING, PAID_CREDIT_PENDING, UNDER_REVIEW);
    /** Resolved without the customer acting, so the page polls; every other view is final or waits for the customer. */
    private static final Set<CustomerView> UNRESOLVED = EnumSet.of(VERIFYING, PENDING, PAID_CREDIT_PENDING, UNDER_REVIEW, REFUND_PENDING);

    private final TopupService topups;
    TopupPageController(TopupService topups) { this.topups = topups; }

    @GetMapping("/topups/{id}")
    String topup(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, Model model) {
        var topup = topups.get(me.id(), id);   // PayShieldException NOT_FOUND → PageExceptionAdvice → error/404
        model.addAttribute("topup", topup);
        model.addAttribute("checkable", CHECKABLE.contains(topup.view()));
        model.addAttribute("hold", HOLD.contains(topup.view()));
        model.addAttribute("poll", UNRESOLVED.contains(topup.view()));
        return "topup";
    }
}
