package com.payshield.common.web;

import org.slf4j.MDC;
import org.springframework.boot.restclient.RestClientCustomizer;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

/** Sends the current correlation id to the provider, so app and simulator logs of one payment line up. */
@Component
class CorrelationRestClientCustomizer implements RestClientCustomizer {
    @Override
    public void customize(RestClient.Builder builder) {
        builder.requestInterceptor((req, body, exec) -> {
            String cid = MDC.get(CorrelationIds.MDC_KEY);
            if (CorrelationIds.valid(cid)) req.getHeaders().set(CorrelationIds.HEADER, cid);
            return exec.execute(req, body);
        });
    }
}
