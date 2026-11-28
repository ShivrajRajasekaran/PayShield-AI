package com.payshield.simulator.api;

import java.util.Map;
import org.springframework.context.annotation.Profile;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;

/**
 * Optional chaos control panel (chaos profile only). Static and secret-free: the operator types the admin token, which
 * the page keeps in memory and sends as X-Sim-Admin-Token to /sim/admin/**. Only the allow-listed files are served.
 */
@Controller
@Profile("chaos")
class PanelController {
    private static final Map<String, MediaType> FILES = Map.of(
        "index.html", MediaType.TEXT_HTML, "panel.js", MediaType.parseMediaType("text/javascript"), "panel.css", MediaType.parseMediaType("text/css"));
    private static final String CSP = "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; "
        + "frame-ancestors 'none'; base-uri 'none'; form-action 'none'; object-src 'none'";

    @GetMapping({"/sim/panel", "/sim/panel/"}) ResponseEntity<Resource> page() { return file("index.html"); }

    @GetMapping("/sim/panel/{name}") ResponseEntity<Resource> asset(@PathVariable String name) {
        return FILES.containsKey(name) ? file(name) : ResponseEntity.notFound().build();
    }

    private static ResponseEntity<Resource> file(String name) {
        return ResponseEntity.ok().contentType(FILES.get(name)).cacheControl(CacheControl.noStore())
            .header("Content-Security-Policy", CSP).header("X-Content-Type-Options", "nosniff").header("Referrer-Policy", "no-referrer")
            .body(new ClassPathResource("sim-panel/" + name));
    }
}
