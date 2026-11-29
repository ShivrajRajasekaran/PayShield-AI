package com.payshield.web;

import com.payshield.identity.CustomerPrincipal;
import com.payshield.identity.Role;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class HomeController {
    @GetMapping("/")
    String home(@AuthenticationPrincipal CustomerPrincipal user) {
        if (user == null) return "redirect:/login";   // a principal of another type (resolves to null)
        return user.role() == Role.ADMIN ? "redirect:/admin/reconciliation" : "redirect:/wallet";
    }
}
