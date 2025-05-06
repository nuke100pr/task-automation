package com.tap.config;

import com.tap.common.Json;
import com.tap.core.conditions.ConditionEvaluator;
import com.tap.core.net.SsrfGuard;
import com.tap.core.template.TemplateRenderer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.net.InetAddress;
import java.time.Clock;
import java.util.Set;

/** Wires the framework-free core components into Spring. */
@Configuration
public class CoreBeans {

    @Bean
    ConditionEvaluator conditionEvaluator() {
        return new ConditionEvaluator();
    }

    @Bean
    TemplateRenderer templateRenderer(Json json) {
        return new TemplateRenderer(json::write);
    }

    @Bean
    SsrfGuard ssrfGuard(AppProperties props) {
        if (!props.httpAction().allowPrivateNetworks()) {
            return SsrfGuard.strict();
        }
        return new SsrfGuard(InetAddress::getAllByName, true, Set.of());
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }
}
