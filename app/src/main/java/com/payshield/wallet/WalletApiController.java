package com.payshield.wallet;

import com.payshield.identity.CustomerPrincipal;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

/** The wallet is always the caller's own: resolved from the principal, never from a request parameter. */
@RestController
@RequestMapping("/api/v1/wallet")
class WalletApiController {
    private final WalletQueryService query;
    WalletApiController(WalletQueryService query) { this.query = query; }

    @GetMapping WalletViews.Balance balance(@AuthenticationPrincipal CustomerPrincipal me) { return query.balance(me.id()); }

    @GetMapping("/entries")
    WalletViews.EntryPage entries(@AuthenticationPrincipal CustomerPrincipal me,
                                  @RequestParam(defaultValue = "0") int page, @RequestParam(defaultValue = "20") int size) {
        return query.entries(me.id(), page, size);
    }
}
