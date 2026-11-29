package com.platform.cicd.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.MutablePropertySources;
import org.springframework.core.env.StandardEnvironment;

import java.util.Map;

/**
 * Spring Boot EnvironmentPostProcessor that automatically loads {@code .env}
 * variables into Spring's {@link ConfigurableEnvironment} before application
 * configuration files ({@code application.yml}) are processed.
 *
 * <p>Registered in {@code META-INF/spring/org.springframework.boot.env.EnvironmentPostProcessor.imports}
 * and {@code META-INF/spring.factories} for automatic discovery.
 */
public class DotenvEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    private static final Logger log = LoggerFactory.getLogger(DotenvEnvironmentPostProcessor.class);
    public static final String PROPERTY_SOURCE_NAME = "dotenvProperties";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        Map<String, Object> dotenvProps = DotenvLoader.load();
        if (dotenvProps.isEmpty()) {
            return;
        }

        MutablePropertySources propertySources = environment.getPropertySources();
        if (propertySources.contains(PROPERTY_SOURCE_NAME)) {
            return;
        }

        MapPropertySource dotenvPropertySource = new MapPropertySource(PROPERTY_SOURCE_NAME, dotenvProps);

        // Add dotenv properties right before systemEnvironment so OS env variables can still override if set
        if (propertySources.contains(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME)) {
            propertySources.addAfter(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME, dotenvPropertySource);
        } else {
            propertySources.addLast(dotenvPropertySource);
        }

        log.debug("Registered dotenv property source with {} entries into Spring Environment", dotenvProps.size());
    }

    @Override
    public int getOrder() {
        // Run before ConfigDataEnvironmentPostProcessor so application.yml can resolve placeholders from .env
        return Ordered.HIGHEST_PRECEDENCE + 5;
    }
}

