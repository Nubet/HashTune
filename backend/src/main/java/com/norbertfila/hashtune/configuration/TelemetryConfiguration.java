package com.norbertfila.hashtune.configuration;

import com.norbertfila.hashtune.telemetry.PipelineTelemetry;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class TelemetryConfiguration {
    @Bean
    @ConditionalOnProperty(name = "app.telemetry.enabled", havingValue = "false")
    PipelineTelemetry disabledPipelineTelemetry() {
        return PipelineTelemetry.NOOP;
    }
}
