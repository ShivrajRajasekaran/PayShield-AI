package com.payshield.web;

import com.payshield.identity.GuestAccess;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.context.HttpSessionSecurityContextRepository;
import org.springframework.security.web.context.SecurityContextRepository;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.server.ResponseStatusException;

/** "Try the demo": a CSRF-protected POST that signs the visitor into a fresh guest account (see {@link GuestAccess}). */
@Controller
class GuestController {
    private final GuestAccess guests;
    private final SecurityContextRepository contexts = new HttpSessionSecurityContextRepository();

    GuestController(GuestAccess guests) { this.guests = guests; }

    @PostMapping("/demo/guest")
    String start(HttpServletRequest request, HttpServletResponse response) {
        if (!guests.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        var principal = guests.start(request.getRemoteAddr()).orElse(null);
        if (principal == null) return "redirect:/login?busy";
        if (request.getSession(false) != null) request.changeSessionId();          // session-fixation protection, as on form login
        var context = SecurityContextHolder.createEmptyContext();
        context.setAuthentication(UsernamePasswordAuthenticationToken.authenticated(principal, null, principal.getAuthorities()));
        SecurityContextHolder.setContext(context);
        contexts.saveContext(context, request, response);
        return "redirect:/wallet";
    }
}
