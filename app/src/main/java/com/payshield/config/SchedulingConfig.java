package com.payshield.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

/** Tests set payshield.scheduling.enabled=false and drive jobs directly. */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "payshield.scheduling.enabled", havingValue = "true", matchIfMissing = true)
class SchedulingConfig {}
