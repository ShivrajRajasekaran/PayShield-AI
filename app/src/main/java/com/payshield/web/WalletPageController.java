package com.payshield.web;

import com.payshield.common.money.Money;
import com.payshield.identity.CustomerPrincipal;
import com.payshield.payment.PayShieldTopupProperties;
import com.payshield.payment.TopupService;
import com.payshield.wallet.WalletQueryService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

/** Screen 1: balance, the add-money form and the latest top-ups. */
@Controller
class WalletPageController {
    private final WalletQueryService wallets; private final TopupService topups; private final PayShieldTopupProperties props;

    WalletPageController(WalletQueryService wallets, TopupService topups, PayShieldTopupProperties props) {
        this.wallets = wallets; this.topups = topups; this.props = props;
    }

    @GetMapping("/wallet")
    String wallet(@AuthenticationPrincipal CustomerPrincipal me, Model model) {
        model.addAttribute("wallet", wallets.balance(me.id()));
        model.addAttribute("topups", topups.recent(me.id()));
        model.addAttribute("minPaise", props.minPaise());
        model.addAttribute("maxPaise", props.maxPaise());
        model.addAttribute("minLabel", Money.formatInr(props.minPaise()));
        model.addAttribute("maxLabel", Money.formatInr(props.maxPaise()));
        return "wallet";
    }
}
