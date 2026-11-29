package com.payshield.web;

import com.payshield.reconciliation.ReconciliationProperties;
import com.payshield.support.AdminCases;
import java.time.Clock;
import java.util.List;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

/**
 * Screen 4, server-rendered: the case list with filters works without JavaScript; admin.js adds the case drawer
 * (GET /api/v1/admin/reconciliation/{id}) and the recheck/escalate actions. An unusable search is shown as such, not a 400 page.
 */
@Controller
class AdminPageController {
    private final AdminCases cases; private final ReconciliationProperties props; private final Clock clock;
    AdminPageController(AdminCases cases, ReconciliationProperties props, Clock clock) { this.cases = cases; this.props = props; this.clock = clock; }

    @GetMapping("/admin/reconciliation")
    String console(@RequestParam(defaultValue = "ACTIVE") AdminCases.StatusFilter status, @RequestParam(required = false) AdminCases.Reason reason,
                   @RequestParam(required = false) String q, @RequestParam(defaultValue = "0") int page, Model model) {
        boolean searchValid = q == null || q.isBlank() || AdminCases.SEARCH.matcher(q).matches();
        var filter = new AdminCases.Filter(status, reason, searchValid ? q : null, Math.clamp(page, 0, 10_000));
        model.addAttribute("result", cases.list(filter, clock.instant()));
        model.addAttribute("filter", filter);
        model.addAttribute("q", q == null ? "" : q);
        model.addAttribute("searchInvalid", !searchValid);
        model.addAttribute("statuses", List.of(AdminCases.StatusFilter.values()));
        model.addAttribute("reasons", List.of(AdminCases.Reason.values()));
        model.addAttribute("slaMinutes", props.escalateAfter().toMinutes());
        return "admin/reconciliation";
    }
}
