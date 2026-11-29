package com.payshield;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class PayShieldApplication {
    public static void main(String[] args) { SpringApplication.run(PayShieldApplication.class, args); }
}
