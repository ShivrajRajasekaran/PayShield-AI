package com.payshield.web;

import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;

/** DELETE in Task 3.9 when the real console lands (together with templates/admin/placeholder.html). */
@Controller
class AdminPlaceholderController {
    /** Renders a page rather than redirecting to "/", which would bounce an admin back here forever. */
    @GetMapping("/admin/reconciliation") String admin() { return "admin/placeholder"; }
}
