package com.payshield.web;

import com.payshield.identity.GuestAccess;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

@Controller
class LoginController {
    private final GuestAccess guests;
    LoginController(GuestAccess guests) { this.guests = guests; }

    @GetMapping("/login") String login(Model model) {
        model.addAttribute("guestAccess", guests.enabled());
        return "login";
    }
}
