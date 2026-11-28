package com.payshield.web;

import com.payshield.common.money.Money;
import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.*;
import com.payshield.wallet.WalletQueryService;
import java.time.Clock;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/** Screen 1: balance, the add-money form and the latest top-ups. */
@Controller
class WalletPageController {
    private final WalletQueryService wallets; private final TopupIntentRepository intents; private final PaymentAttemptRepository attempts;
    private final PayShieldTopupProperties props; private final Clock clock;

    WalletPageController(WalletQueryService wallets, TopupIntentRepository intents, PaymentAttemptRepository attempts,
                         PayShieldTopupProperties props, Clock clock) {
        this.wallets = wallets; this.intents = intents; this.attempts = attempts; this.props = props; this.clock = clock;
    }

    @GetMapping("/wallet")
    String wallet(@AuthenticationPrincipal CustomerPrincipal me, Model model) {
        var now = clock.instant();
        model.addAttribute("wallet", wallets.balance(me.id()));
        // One current-attempt query per row (<= 10 rows, N+1 accepted for the MVP); same live-first view as the top-up page.
        model.addAttribute("topups", intents.findTop10ByCustomerIdOrderByCreatedAtDesc(me.id()).stream()
            .map(i -> TopupViews.of(i, attempts.findCurrentByIntentId(i.getId()).orElse(null), now)).toList());
        model.addAttribute("minPaise", props.minPaise());
        model.addAttribute("maxPaise", props.maxPaise());
        model.addAttribute("minLabel", Money.formatInr(props.minPaise()));
        model.addAttribute("maxLabel", Money.formatInr(props.maxPaise()));
        return "wallet";
    }
}
