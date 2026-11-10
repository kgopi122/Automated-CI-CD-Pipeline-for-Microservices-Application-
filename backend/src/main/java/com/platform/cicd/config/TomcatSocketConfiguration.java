package com.platform.cicd.config;

import org.apache.coyote.http11.Http11NioProtocol;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.web.embedded.tomcat.TomcatProtocolHandlerCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Hardens embedded Tomcat socket-write timeouts for Server-Sent Events (SSE) and slow-client resilience.
 *
 * <h3>Background & Connector Architecture</h3>
 * <p>In Apache Tomcat 10.1.x (NIO connector {@link Http11NioProtocol}), {@code NioEndpoint.setSocketOptions()}
 * initializes each accepted connection's socket wrapper timeouts directly from its connector
 * {@code connectionTimeout} property:
 * <pre>{@code
 *   wrapper.setReadTimeout(getConnectionTimeout());
 *   wrapper.setWriteTimeout(getConnectionTimeout());
 * }</pre>
 *
 * <p>During blocking socket writes in {@code NioEndpoint$NioSocketWrapper.doWrite()}, Tomcat reads
 * {@code getWriteTimeout()} and awaits write interest using {@code writeLock.wait(writeTimeout)}.
 * If TCP send buffers remain saturated beyond this duration (e.g., when a client ceases reading),
 * Tomcat throws a {@link java.net.SocketTimeoutException}.
 *
 * <h3>Configuration Binding</h3>
 * <p>This customizer ensures that embedded Tomcat's {@link Http11NioProtocol} connection/write timeout
 * is explicitly bound to a finite duration consistent with {@code app.build.sse.delivery-timeout-ms},
 * preventing slow or stalled clients from indefinitely occupying Tomcat request threads or blocking
 * Spring MVC {@code SseEmitter} monitor locks.
 */
@Configuration
public class TomcatSocketConfiguration {

    private static final Logger log = LoggerFactory.getLogger(TomcatSocketConfiguration.class);

    @Bean
    public TomcatProtocolHandlerCustomizer<Http11NioProtocol> tomcatSocketWriteTimeoutCustomizer(
            @Value("${app.build.sse.delivery-timeout-ms:3000}") long deliveryTimeoutMs) {
        return protocolHandler -> {
            int writeTimeoutMillis = (int) Math.max(1000, deliveryTimeoutMs);
            protocolHandler.setConnectionTimeout(writeTimeoutMillis);
            log.info("Configured embedded Tomcat Http11NioProtocol socket write/connection timeout to {} ms",
                    writeTimeoutMillis);
        };
    }
}

