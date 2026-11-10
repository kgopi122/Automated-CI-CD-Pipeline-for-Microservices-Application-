package com.platform.cicd.jenkins;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.lang.reflect.Method;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Integration test verifying HTTP transport-level redirect behavior and security controls
 * against real local HTTP servers (com.sun.net.httpserver.HttpServer) using the actual configured
 * SimpleClientHttpRequestFactory and real RestTemplate.
 *
 * Verifies:
 * 1. HttpURLConnection.setInstanceFollowRedirects(false) is strictly applied to every request.
 * 2. Automatic transport-level redirects are disabled.
 * 3. Safe same-origin GET redirects are validated and followed with authentication.
 * 4. Cross-origin host, port, and scheme redirects are rejected before credentials or crumbs can leak.
 * 5. Mutation requests (followRedirects=false) never follow redirects.
 * 6. Malformed locations, redirect loops, and hop limits are cleanly handled.
 */
class JenkinsHttpTransportRedirectIntegrationTest {

    private HttpServer jenkinsServer;
    private HttpServer untrustedServer;
    private int jenkinsPort;
    private int untrustedPort;

    private final List<String> untrustedRequests = new CopyOnWriteArrayList<>();
    private final List<String> jenkinsRequests = new CopyOnWriteArrayList<>();

    private JenkinsConfiguration config;
    private JenkinsApiClient client;

    @BeforeEach
    void setUp() throws IOException {
        untrustedRequests.clear();
        jenkinsRequests.clear();

        // 1. Authoritative local Jenkins server on ephemeral port
        jenkinsServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        jenkinsPort = jenkinsServer.getAddress().getPort();
        jenkinsServer.setExecutor(null);
        jenkinsServer.start();

        // 2. Untrusted secondary server on distinct ephemeral port
        untrustedServer = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        untrustedPort = untrustedServer.getAddress().getPort();
        untrustedServer.setExecutor(null);
        untrustedServer.createContext("/", exchange -> {
            untrustedRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI() + " (Auth: " + exchange.getRequestHeaders().getFirst("Authorization") + ")");
            byte[] resp = "{\"untrusted\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });
        untrustedServer.start();

        // Configure client pointing to authoritative Jenkins server
        config = new JenkinsConfiguration();
        config.setUrl("http://127.0.0.1:" + jenkinsPort);
        config.setUsername("ci-admin");
        config.setApiToken("ci-secret-token");
        config.setConnectTimeoutMs(2000);
        config.setReadTimeoutMs(2000);

        client = new JenkinsApiClient(config);
    }

    @AfterEach
    void tearDown() {
        if (jenkinsServer != null) {
            jenkinsServer.stop(0);
        }
        if (untrustedServer != null) {
            untrustedServer.stop(0);
        }
    }

    @Test
    @DisplayName("1. Transport-level HttpURLConnection has setInstanceFollowRedirects(false) configured")
    void testTransportFactory_DisablesInstanceFollowRedirects() throws Exception {
        SimpleClientHttpRequestFactory factory = JenkinsApiClient.createClientHttpRequestFactory(config);

        Method prepareMethod = SimpleClientHttpRequestFactory.class.getDeclaredMethod("prepareConnection", HttpURLConnection.class, String.class);
        prepareMethod.setAccessible(true);

        HttpURLConnection mockConn = (HttpURLConnection) new URI("http://127.0.0.1:" + jenkinsPort + "/test").toURL().openConnection();
        try {
            prepareMethod.invoke(factory, mockConn, "GET");
            assertFalse(mockConn.getInstanceFollowRedirects(), "HttpURLConnection must have instanceFollowRedirects set to false");
        } finally {
            mockConn.disconnect();
        }
    }

    @Test
    @DisplayName("2. Same-origin GET redirect: client intercepts 302, validates origin, and follows with authentication")
    void testSameOriginGetRedirect_ValidatedAndFollowedWithAuth() {
        AtomicInteger targetHits = new AtomicInteger(0);
        List<String> targetAuthHeaders = new ArrayList<>();

        jenkinsServer.createContext("/api/json", exchange -> {
            jenkinsRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getResponseHeaders().set("Location", "/api/json/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        jenkinsServer.createContext("/api/json/target", exchange -> {
            targetHits.incrementAndGet();
            targetAuthHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] resp = "{\"_class\":\"hudson.model.Hudson\",\"nodeDescription\":\"Jenkins Transport Test\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });

        JenkinsSystemInfo info = client.getSystemInfo();

        assertNotNull(info);
        assertEquals("Jenkins Transport Test", info.getNodeDescription());
        assertEquals(1, targetHits.get(), "Target URL should have been fetched exactly once");
        assertFalse(targetAuthHeaders.isEmpty());
        assertTrue(targetAuthHeaders.get(0).startsWith("Basic "), "Authorization header must be forwarded to valid same-origin target");
    }

    @Test
    @DisplayName("3. Cross-origin port redirect: rejected with SecurityException before sending credentials")
    void testCrossOriginPortRedirect_ThrowsSecurityException_ZeroRequestsToUntrustedServer() {
        jenkinsServer.createContext("/api/json", exchange -> {
            jenkinsRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            // Redirect to untrusted server running on different port
            exchange.getResponseHeaders().set("Location", "http://127.0.0.1:" + untrustedPort + "/evil");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        SecurityException ex = assertThrows(SecurityException.class, () -> client.getSystemInfo());
        assertTrue(ex.getMessage().contains("Untrusted cross-origin redirect port"), "Must reject port mismatch: " + ex.getMessage());

        // Prove untrusted server received ZERO requests (no credential leakage)
        assertEquals(0, untrustedRequests.size(), "Untrusted server must receive 0 requests; credentials never leak across ports");
    }

    @Test
    @DisplayName("4. Cross-origin host redirect: rejected with SecurityException")
    void testCrossOriginHostRedirect_ThrowsSecurityException() {
        jenkinsServer.createContext("/api/json", exchange -> {
            jenkinsRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getResponseHeaders().set("Location", "http://evil-attacker.com:" + jenkinsPort + "/leak");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        SecurityException ex = assertThrows(SecurityException.class, () -> client.getSystemInfo());
        assertTrue(ex.getMessage().contains("Untrusted cross-origin redirect host"), "Must reject host mismatch: " + ex.getMessage());
    }

    @Test
    @DisplayName("5. Scheme change redirect (http to https): rejected with SecurityException")
    void testSchemeChangeRedirect_ThrowsSecurityException() {
        jenkinsServer.createContext("/api/json", exchange -> {
            jenkinsRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getResponseHeaders().set("Location", "https://127.0.0.1:" + jenkinsPort + "/api/json");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        SecurityException ex = assertThrows(SecurityException.class, () -> client.getSystemInfo());
        assertTrue(ex.getMessage().contains("Untrusted redirect scheme"), "Must reject scheme mismatch: " + ex.getMessage());
    }

    @Test
    @DisplayName("6. Mutation requests (followRedirects=false): validate origin and never follow redirect")
    void testMutationRequest_ValidatesOriginAndNeverFollows() {
        AtomicInteger targetHits = new AtomicInteger(0);

        jenkinsServer.createContext("/crumbIssuer/api/json", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });

        jenkinsServer.createContext("/mutation/doSomething", exchange -> {
            jenkinsRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getResponseHeaders().set("Location", "/mutation/target");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        jenkinsServer.createContext("/mutation/target", exchange -> {
            targetHits.incrementAndGet();
            exchange.sendResponseHeaders(200, -1);
            exchange.close();
        });

        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_FORM_URLENCODED);

        ResponseEntity<Void> response = client.executeWithRedirectHandling(
                "http://127.0.0.1:" + jenkinsPort + "/mutation/doSomething",
                HttpMethod.POST,
                new HttpEntity<>(headers),
                Void.class,
                false
        );

        assertNotNull(response);
        assertEquals(HttpStatus.FOUND, response.getStatusCode());
        assertEquals(0, targetHits.get(), "Target endpoint must never be invoked for mutation redirect");
    }

    @Test
    @DisplayName("7. Malformed Location header: throws SecurityException")
    void testMalformedLocationHeader_ThrowsSecurityException() {
        jenkinsServer.createContext("/api/json", exchange -> {
            jenkinsRequests.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
            exchange.getResponseHeaders().set("Location", "://invalid uri with spaces");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        assertThrows(SecurityException.class, () -> client.getSystemInfo());
    }

    @Test
    @DisplayName("8. Redirect loop: throws JenkinsServerException")
    void testRedirectLoop_ThrowsJenkinsServerException() {
        jenkinsServer.createContext("/loop1", exchange -> {
            exchange.getResponseHeaders().set("Location", "/loop2");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        jenkinsServer.createContext("/loop2", exchange -> {
            exchange.getResponseHeaders().set("Location", "/loop1");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });

        JenkinsServerException ex = assertThrows(JenkinsServerException.class, () ->
                client.executeWithRedirectHandling(
                        "http://127.0.0.1:" + jenkinsPort + "/loop1",
                        HttpMethod.GET,
                        new HttpEntity<>(new HttpHeaders()),
                        String.class,
                        true
                )
        );

        assertTrue(ex.getMessage().contains("Redirect loop detected"), "Must detect loop: " + ex.getMessage());
    }

    @Test
    @DisplayName("9. Exceeded maximum hop limit (> 3 hops): throws JenkinsServerException")
    void testExceededMaxHops_ThrowsJenkinsServerException() {
        jenkinsServer.createContext("/hop0", exchange -> {
            exchange.getResponseHeaders().set("Location", "/hop1");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        jenkinsServer.createContext("/hop1", exchange -> {
            exchange.getResponseHeaders().set("Location", "/hop2");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        jenkinsServer.createContext("/hop2", exchange -> {
            exchange.getResponseHeaders().set("Location", "/hop3");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        jenkinsServer.createContext("/hop3", exchange -> {
            exchange.getResponseHeaders().set("Location", "/hop4");
            exchange.sendResponseHeaders(302, -1);
            exchange.close();
        });
        jenkinsServer.createContext("/hop4", exchange -> {
            byte[] resp = "final".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, resp.length);
            try (OutputStream os = exchange.getResponseBody()) {
                os.write(resp);
            }
        });

        JenkinsServerException ex = assertThrows(JenkinsServerException.class, () ->
                client.executeWithRedirectHandling(
                        "http://127.0.0.1:" + jenkinsPort + "/hop0",
                        HttpMethod.GET,
                        new HttpEntity<>(new HttpHeaders()),
                        String.class,
                        true
                )
        );

        assertTrue(ex.getMessage().contains("exceeded maximum hop limit"), "Must enforce max hops: " + ex.getMessage());
    }
}
