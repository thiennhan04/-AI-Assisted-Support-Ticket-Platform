package com.portfolio.ai.infrastructure.config;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.core.StreamReadConstraints;
import java.time.Clock;
import java.time.ZoneOffset;
import org.springframework.boot.autoconfigure.jackson.Jackson2ObjectMapperBuilderCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class AiConfiguration {
    @Bean
    Clock clock() {
        return Clock.tickMillis(ZoneOffset.UTC);
    }

    @Bean
    Jackson2ObjectMapperBuilderCustomizer boundedJson() {
        return builder -> {
            builder.featuresToEnable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION);
            builder.postConfigurer(
                    mapper -> {
                        var limits =
                                StreamReadConstraints.builder()
                                        .maxNestingDepth(32)
                                        .maxDocumentLength(131072)
                                        .maxStringLength(65536)
                                        .maxNumberLength(128)
                                        .build();
                        mapper.getFactory().setStreamReadConstraints(limits);
                    });
        };
    }
}
