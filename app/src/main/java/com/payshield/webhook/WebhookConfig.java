package com.payshield.webhook;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration(proxyBeanMethods = false)
class WebhookConfig {
    @Bean WebhookSignatureVerifier webhookSignatureVerifier(WebhookProperties props) {
        return new WebhookSignatureVerifier(props.secrets(), props.tolerance());
    }
}
