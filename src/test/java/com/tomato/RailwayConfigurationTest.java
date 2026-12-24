package com.tomato;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.mock.env.MockEnvironment;

class RailwayConfigurationTest {
    @Test
    void serverPortUsesRailwayPortWhenProvided() throws IOException {
        assertEquals("8123", configuredPort(Map.of("PORT", "8123")));
    }

    @Test
    void serverPortDefaultsToLocalPortWhenPlatformPortIsMissing() throws IOException {
        assertEquals("8080", configuredPort(Map.of()));
    }

    @Test
    void scheduledJobsUseAtLeastFiveThreads() throws IOException {
        assertEquals("5", configuredProperty("spring.task.scheduling.pool.size"));
    }

    private String configuredPort(Map<String, Object> overrides) throws IOException {
        MockEnvironment environment = new MockEnvironment();
        environment.getPropertySources().addFirst(new MapPropertySource("test-overrides", overrides));
        List<PropertySource<?>> applicationProperties = new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
        applicationProperties.forEach(environment.getPropertySources()::addLast);

        return environment.resolveRequiredPlaceholders(environment.getRequiredProperty("server.port"));
    }

    private String configuredProperty(String name) throws IOException {
        MockEnvironment environment = new MockEnvironment();
        List<PropertySource<?>> applicationProperties = new YamlPropertySourceLoader()
            .load("application", new ClassPathResource("application.yml"));
        applicationProperties.forEach(environment.getPropertySources()::addLast);
        return environment.getRequiredProperty(name);
    }
}
