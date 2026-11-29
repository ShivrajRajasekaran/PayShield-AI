package com.payshield.simulator.auth;

import com.payshield.simulator.config.SimProperties;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Component;

/** Bearer API key on every /sim/v1/** route (D4). /actuator/health stays open for the compose healthcheck. */
@Component
class ApiKeyFilter extends SecretHeaderFilter {
    ApiKeyFilter(SimProperties props) { super("/sim/v1", HttpHeaders.AUTHORIZATION, "Bearer " + props.apiKey()); }

    @Override void challenge(HttpServletResponse res) { res.setHeader(HttpHeaders.WWW_AUTHENTICATE, "Bearer"); }
}
