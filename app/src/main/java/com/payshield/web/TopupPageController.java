package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.TopupService;
import com.payshield.risk.RiskProperties;
import com.payshield.support.CustomerTimeline;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/** The top-up status page. Which controls appear is decided by {@link TopupControls}, never by the page script. */
@Controller
class TopupPageController {
    private final TopupService topups; private final RiskProperties risk; private final CustomerTimeline timeline;
    TopupPageController(TopupService topups, RiskProperties risk, CustomerTimeline timeline) {
        this.topups = topups; this.risk = risk; this.timeline = timeline;
    }

    @GetMapping("/topups/{id}")
    String topup(@AuthenticationPrincipal CustomerPrincipal me, @PathVariable UUID id, Model model) {
        var topup = topups.get(me.id(), id);   // PayShieldException NOT_FOUND → PageExceptionAdvice → error/404
        model.addAttribute("topup", topup);
        model.addAttribute("controls", TopupControls.of(topup.view()));
        model.addAttribute("riskBands", risk.bands());                      // Screen 2 draws its gauge zones from the live config
        // Screen 3: verified facts only. The support reference is what a customer quotes; it is not a secret.
        model.addAttribute("supportRef", id.toString().substring(0, 8).toUpperCase(java.util.Locale.ROOT));
        model.addAttribute("guidance", TopupGuidance.of(topup.view(), topup.attempt() != null));
        var attempt = topup.attempt();
        model.addAttribute("timeline", attempt == null ? java.util.List.of() : timeline.forIntent(me.id(), id));
        if (attempt != null) {
            model.addAttribute("providerLabel", switch (attempt.providerStatus()) {
                case "SUCCEEDED" -> "Confirmed"; case "FAILED" -> "Failed"; case "PENDING" -> "Pending"; default -> "Pending verification"; });
            model.addAttribute("walletLabel", switch (attempt.walletStatus()) {
                case "CREDITED" -> "Added to wallet"; case "REVERSED" -> "Reversed"; default -> "Not added yet"; });
        }
        return "topup";
    }
}
