package com.aneto.billing_service.config;


import lombok.Getter;
import lombok.Setter;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.context.annotation.Configuration;

import java.util.HashMap;
import java.util.Map;

@Getter
@Setter
@Configuration
@ConfigurationProperties(prefix = "stripe")
public class StripePriceProperties {
    private java.util.UUID testUserId;
    private String testPriceId;
    private String testModule;
    private Map<String, String> yearlyPrices = new HashMap<>();
    private Map<String, String> prices = new HashMap<>();
}