package com.example.accounting.shared.json;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** Jackson 2 for persisted application JSON; HTTP JSON uses its separate Jackson 3 configuration. */
@Configuration(proxyBeanMethods = false)
public class ApplicationJsonConfiguration {

    public static final String MAPPER_BEAN = "applicationJsonMapper";

    @Bean(name = MAPPER_BEAN)
    ObjectMapper applicationJsonMapper() {
        return newMapper();
    }

    /** Uses the same configuration for callers that construct components without Spring. */
    public static ObjectMapper newMapper() {
        return new ObjectMapper().findAndRegisterModules();
    }
}
