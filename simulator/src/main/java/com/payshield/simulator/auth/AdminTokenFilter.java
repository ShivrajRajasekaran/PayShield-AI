package com.payshield.simulator.auth;

import com.payshield.simulator.config.SimProperties;
import org.springframework.context.annotation.Profile;
import org.springframework.stereotype.Component;

/** X-Sim-Admin-Token on /sim/admin/** (D4). Exists only under the chaos profile, like the routes it guards. */
@Component
@Profile("chaos")
class AdminTokenFilter extends SecretHeaderFilter {
    AdminTokenFilter(SimProperties props) { super("/sim/admin", "X-Sim-Admin-Token", requireToken(props.adminToken())); }

    private static String requireToken(String token) {
        SimProperties.requireSecret("SIM_ADMIN_TOKEN", token);
        return token;
    }
}
