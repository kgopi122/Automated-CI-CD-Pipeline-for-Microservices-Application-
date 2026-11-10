package com.platform.cicd.jenkins;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;

import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JenkinsApiClientTest {

    @Mock
    private RestTemplate restTemplate;

    private JenkinsConfiguration config;
    private JenkinsApiClient client;

    @BeforeEach
    void setUp() {
        config = new JenkinsConfiguration();
        config.setUrl("http://localhost:8081");
        config.setUsername("test-admin");
        config.setApiToken("test-api-token-12345");
        config.setConnectTimeoutMs(2000);
        config.setReadTimeoutMs(4000);

        client = new JenkinsApiClient(config, restTemplate);
    }

    @Test
    @DisplayName("Should successfully perform health check when Jenkins returns 200 OK")
    void checkHealth_Success() {
        JenkinsSystemInfo info = JenkinsSystemInfo.builder().mode("NORMAL").numExecutors(2).build();
        when(restTemplate.exchange(eq("http://localhost:8081/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsSystemInfo.class)))
                .thenReturn(new ResponseEntity<>(info, HttpStatus.OK));

        boolean healthy = client.checkHealth();
        assertTrue(healthy);
    }

    @Test
    @DisplayName("Should return false on health check when Jenkins is unreachable or errors")
    void checkHealth_Failure() {
        when(restTemplate.exchange(eq("http://localhost:8081/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsSystemInfo.class)))
                .thenThrow(new ResourceAccessException("Connection refused"));

        boolean healthy = client.checkHealth();
        assertFalse(healthy);
    }

    @Test
    @DisplayName("Should retrieve controller system info with Basic auth header")
    void getSystemInfo_Success() {
        JenkinsSystemInfo expected = JenkinsSystemInfo.builder()
                .mode("NORMAL")
                .nodeDescription("Jenkins controller")
                .numExecutors(4)
                .quietingDown(false)
                .build();

        ArgumentCaptor<HttpEntity<?>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq("http://localhost:8081/api/json"), eq(HttpMethod.GET), entityCaptor.capture(), eq(JenkinsSystemInfo.class)))
                .thenReturn(new ResponseEntity<>(expected, HttpStatus.OK));

        JenkinsSystemInfo actual = client.getSystemInfo();
        assertNotNull(actual);
        assertEquals("NORMAL", actual.getMode());
        assertEquals(4, actual.getNumExecutors());

        // Verify Basic Auth header
        HttpHeaders headers = entityCaptor.getValue().getHeaders();
        String authHeader = headers.getFirst(HttpHeaders.AUTHORIZATION);
        assertNotNull(authHeader);
        assertTrue(authHeader.startsWith("Basic "));
        String credentials = new String(Base64.getDecoder().decode(authHeader.substring(6)), StandardCharsets.UTF_8);
        assertEquals("test-admin:test-api-token-12345", credentials);
    }

    @Test
    @DisplayName("Should throw JenkinsAuthenticationException on 401 Unauthorized")
    void getSystemInfo_AuthenticationFailure() {
        when(restTemplate.exchange(eq("http://localhost:8081/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsSystemInfo.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.UNAUTHORIZED, "Unauthorized", HttpHeaders.EMPTY, null, null));

        assertThrows(JenkinsAuthenticationException.class, () -> client.getSystemInfo());
    }

    @Test
    @DisplayName("Should throw JenkinsServerException on connection timeout")
    void getSystemInfo_Timeout() {
        when(restTemplate.exchange(eq("http://localhost:8081/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsSystemInfo.class)))
                .thenThrow(new ResourceAccessException("Read timed out"));

        assertThrows(JenkinsServerException.class, () -> client.getSystemInfo());
    }

    @Test
    @DisplayName("Should return true when job exists")
    void jobExists_True() {
        JenkinsJobDetails jobDetails = JenkinsJobDetails.builder().name("my-ci-pipeline").build();
        when(restTemplate.exchange(eq("http://localhost:8081/job/my-ci-pipeline/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenReturn(new ResponseEntity<>(jobDetails, HttpStatus.OK));

        assertTrue(client.jobExists("my-ci-pipeline"));
    }

    @Test
    @DisplayName("Should return false when job does not exist (404 Not Found)")
    void jobExists_False() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/non-existent-job/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertFalse(client.jobExists("non-existent-job"));
    }

    @Test
    @DisplayName("Should retrieve job details successfully")
    void getJobDetails_Success() {
        JenkinsJobDetails expected = JenkinsJobDetails.builder()
                .name("frontend-pipeline")
                .color("blue")
                .buildable(true)
                .nextBuildNumber(15)
                .build();

        when(restTemplate.exchange(eq("http://localhost:8081/job/frontend-pipeline/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenReturn(new ResponseEntity<>(expected, HttpStatus.OK));

        JenkinsJobDetails details = client.getJobDetails("frontend-pipeline");
        assertNotNull(details);
        assertEquals("frontend-pipeline", details.getName());
        assertEquals("blue", details.getColor());
        assertEquals(15, details.getNextBuildNumber());
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when retrieving non-existent job details")
    void getJobDetails_NotFound() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/missing/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertThrows(ResourceNotFoundException.class, () -> client.getJobDetails("missing"));
    }

    @Test
    @DisplayName("Should retrieve build details and status successfully")
    void getBuildDetails_Success() {
        JenkinsBuildDetails expected = JenkinsBuildDetails.builder()
                .number(42)
                .building(false)
                .result("SUCCESS")
                .duration(45000L)
                .timestamp(1700000000000L)
                .build();

        when(restTemplate.exchange(eq("http://localhost:8081/job/my-app/42/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsBuildDetails.class)))
                .thenReturn(new ResponseEntity<>(expected, HttpStatus.OK));

        JenkinsBuildDetails details = client.getBuildDetails("my-app", 42);
        assertNotNull(details);
        assertEquals(42, details.getNumber());
        assertEquals("SUCCESS", details.getResult());
        assertFalse(details.getBuilding());
        assertEquals(45000L, details.getDuration());
    }

    @Test
    @DisplayName("Should retrieve console output for a build")
    void getConsoleOutput_Success() {
        String consoleText = "[INFO] Scanning for projects...\n[INFO] BUILD SUCCESS\n";

        when(restTemplate.exchange(eq("http://localhost:8081/job/backend-service/10/consoleText"), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>(consoleText, HttpStatus.OK));

        String output = client.getConsoleOutput("backend-service", 10);
        assertEquals(consoleText, output);
    }

    @Test
    @DisplayName("Should retrieve current build queue information")
    void getQueue_Success() {
        JenkinsQueueItem item = JenkinsQueueItem.builder()
                .id(999L)
                .blocked(false)
                .buildable(true)
                .stuck(false)
                .why("Waiting for next available executor")
                .task(JenkinsNamedObject.builder().name("long-running-job").build())
                .build();

        JenkinsQueueInfo queue = JenkinsQueueInfo.builder()
                .items(List.of(item))
                .build();

        when(restTemplate.exchange(eq("http://localhost:8081/queue/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueInfo.class)))
                .thenReturn(new ResponseEntity<>(queue, HttpStatus.OK));

        JenkinsQueueInfo actual = client.getQueue();
        assertNotNull(actual);
        assertEquals(1, actual.getItems().size());
        assertEquals(999L, actual.getItems().get(0).getId());
        assertEquals("long-running-job", actual.getItems().get(0).getTask().getName());
    }

    @Test
    @DisplayName("Should successfully create a Jenkins job and attach CSRF crumb")
    void createJob_Success() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-abc").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        when(restTemplate.exchange(eq("http://localhost:8081/job/test-job/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        ArgumentCaptor<HttpEntity<String>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq("http://localhost:8081/createItem?name=test-job"), eq(HttpMethod.POST), entityCaptor.capture(), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.OK));

        client.createJob("test-job", "<flow-definition plugin=\"workflow-job\"/>");

        HttpEntity<String> capturedEntity = entityCaptor.getValue();
        assertEquals("<flow-definition plugin=\"workflow-job\"/>", capturedEntity.getBody());
        assertEquals(MediaType.APPLICATION_XML, capturedEntity.getHeaders().getContentType());
        assertEquals("crumb-abc", capturedEntity.getHeaders().getFirst("Jenkins-Crumb"));
    }

    @Test
    @DisplayName("Should throw ResourceConflictException when job already exists prior to creation")
    void createJob_AlreadyExists() {
        JenkinsJobDetails jobDetails = JenkinsJobDetails.builder().name("existing-job").build();
        when(restTemplate.exchange(eq("http://localhost:8081/job/existing-job/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenReturn(new ResponseEntity<>(jobDetails, HttpStatus.OK));

        assertThrows(ResourceConflictException.class, () -> client.createJob("existing-job", "<xml/>"));
    }

    @Test
    @DisplayName("Should throw ResourceConflictException when Jenkins responds 400 Bad Request indicating duplicate")
    void createJob_DuplicateResponseFromJenkins() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-abc").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        when(restTemplate.exchange(eq("http://localhost:8081/job/existing-job/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsJobDetails.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        when(restTemplate.exchange(eq("http://localhost:8081/createItem?name=existing-job"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "A job by this name already exists", HttpHeaders.EMPTY, "A job by this name already exists".getBytes(), null));

        assertThrows(ResourceConflictException.class, () -> client.createJob("existing-job", "<xml/>"));
    }

    @Test
    @DisplayName("Should validate job name and xml parameters on createJob")
    void createJob_InvalidParameters() {
        assertThrows(IllegalArgumentException.class, () -> client.createJob("", "<xml/>"));
        assertThrows(IllegalArgumentException.class, () -> client.createJob("job/bad", "<xml/>"));
        assertThrows(IllegalArgumentException.class, () -> client.createJob("valid-job", null));
        assertThrows(IllegalArgumentException.class, () -> client.createJob("valid-job", "   "));
    }

    @Test
    @DisplayName("Should successfully retrieve job config XML")
    void getJobConfigXml_Success() {
        String xml = "<flow-definition plugin=\"workflow-job\"><description>Test</description></flow-definition>";
        when(restTemplate.exchange(eq("http://localhost:8081/job/my-job/config.xml"), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenReturn(new ResponseEntity<>(xml, HttpStatus.OK));

        String result = client.getJobConfigXml("my-job");
        assertEquals(xml, result);
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when job config XML is not found")
    void getJobConfigXml_NotFound() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/missing/config.xml"), eq(HttpMethod.GET), any(HttpEntity.class), eq(String.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertThrows(ResourceNotFoundException.class, () -> client.getJobConfigXml("missing"));
    }

    @Test
    @DisplayName("Should successfully update job config XML with CSRF crumb")
    void updateJob_Success() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-xyz").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        ArgumentCaptor<HttpEntity<String>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq("http://localhost:8081/job/my-job/config.xml"), eq(HttpMethod.POST), entityCaptor.capture(), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.OK));

        client.updateJob("my-job", "<flow-definition plugin=\"workflow-job\"/>");

        HttpEntity<String> capturedEntity = entityCaptor.getValue();
        assertEquals("<flow-definition plugin=\"workflow-job\"/>", capturedEntity.getBody());
        assertEquals("crumb-xyz", capturedEntity.getHeaders().getFirst("Jenkins-Crumb"));
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when updating non-existent job")
    void updateJob_NotFound() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-xyz").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        when(restTemplate.exchange(eq("http://localhost:8081/job/missing/config.xml"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertThrows(ResourceNotFoundException.class, () -> client.updateJob("missing", "<xml/>"));
    }

    @Test
    @DisplayName("Should successfully delete job with CSRF crumb")
    void deleteJob_Success() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-123").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        ArgumentCaptor<HttpEntity<Void>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq("http://localhost:8081/job/my-job/doDelete"), eq(HttpMethod.POST), entityCaptor.capture(), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.FOUND));

        client.deleteJob("my-job");

        HttpEntity<Void> capturedEntity = entityCaptor.getValue();
        assertEquals("crumb-123", capturedEntity.getHeaders().getFirst("Jenkins-Crumb"));
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when deleting non-existent job")
    void deleteJob_NotFound() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-123").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        when(restTemplate.exchange(eq("http://localhost:8081/job/missing/doDelete"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertThrows(ResourceNotFoundException.class, () -> client.deleteJob("missing"));
    }

    @Test
    @DisplayName("Should trigger build with CSRF crumb and extract validated queue URL from 201 Created")
    void triggerBuild_Success() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-trigger").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setLocation(URI.create("http://localhost:8081/queue/item/77/"));
        ArgumentCaptor<HttpEntity<?>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq("http://localhost:8081/job/ci-job/build"), eq(HttpMethod.POST), entityCaptor.capture(), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(responseHeaders, HttpStatus.CREATED));

        String queueUrl = client.triggerBuild("ci-job");
        assertEquals("http://localhost:8081/queue/item/77/", queueUrl);

        HttpHeaders sentHeaders = entityCaptor.getValue().getHeaders();
        assertEquals("crumb-trigger", sentHeaders.getFirst("Jenkins-Crumb"));
    }

    @Test
    @DisplayName("Should trigger build and resolve relative Location header on 302 Found")
    void triggerBuild_Redirect302_Success() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-trigger").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.set(HttpHeaders.LOCATION, "/queue/item/88/");
        when(restTemplate.exchange(eq("http://localhost:8081/job/ci-job/build"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(responseHeaders, HttpStatus.FOUND));

        String queueUrl = client.triggerBuild("ci-job");
        assertEquals("http://localhost:8081/queue/item/88/", queueUrl);
    }

    @Test
    @DisplayName("Should throw JenkinsServerException when trigger succeeds but Location header is omitted")
    void triggerBuild_MissingLocationHeader() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/ci-job/build"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.CREATED));

        assertThrows(JenkinsServerException.class, () -> client.triggerBuild("ci-job"));
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when triggering non-existent job")
    void triggerBuild_NotFound() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/missing/build"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertThrows(ResourceNotFoundException.class, () -> client.triggerBuild("missing"));
    }

    @Test
    @DisplayName("Should throw JenkinsAuthenticationException when trigger returns 403 Forbidden")
    void triggerBuild_Forbidden() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/locked-job/build"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.FORBIDDEN, "Forbidden", HttpHeaders.EMPTY, null, null));

        assertThrows(JenkinsAuthenticationException.class, () -> client.triggerBuild("locked-job"));
    }

    @Test
    @DisplayName("Should throw JenkinsServerException when trigger returns 400 Bad Request")
    void triggerBuild_BadRequest() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/disabled-job/build"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.BAD_REQUEST, "Job disabled", HttpHeaders.EMPTY, null, null));

        assertThrows(JenkinsServerException.class, () -> client.triggerBuild("disabled-job"));
    }

    @Test
    @DisplayName("Should throw JenkinsTimeoutException with uncertain outcome on network timeout")
    void triggerBuild_Timeout() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/slow-job/build"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(new ResourceAccessException("Read timed out", new SocketTimeoutException("Read timed out")));

        JenkinsTimeoutException ex = assertThrows(JenkinsTimeoutException.class, () -> client.triggerBuild("slow-job"));
        assertEquals("slow-job", ex.getJobName());
        assertTrue(ex.isOutcomeUncertain());
    }

    @Test
    @DisplayName("Should trigger parameterized build with form urlencoded body and CSRF crumb")
    void triggerBuildWithParameters_Success() {
        JenkinsCrumb crumb = JenkinsCrumb.builder().crumb("crumb-param").crumbRequestField("Jenkins-Crumb").build();
        when(restTemplate.exchange(eq("http://localhost:8081/crumbIssuer/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsCrumb.class)))
                .thenReturn(new ResponseEntity<>(crumb, HttpStatus.OK));

        HttpHeaders responseHeaders = new HttpHeaders();
        responseHeaders.setLocation(URI.create("http://localhost:8081/queue/item/99/"));

        ArgumentCaptor<HttpEntity<?>> entityCaptor = ArgumentCaptor.forClass(HttpEntity.class);
        when(restTemplate.exchange(eq("http://localhost:8081/job/param-job/buildWithParameters"), eq(HttpMethod.POST), entityCaptor.capture(), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(responseHeaders, HttpStatus.CREATED));

        Map<String, String> params = Map.of("BRANCH", "main", "COMMIT", "abcdef");
        String queueUrl = client.triggerBuildWithParameters("param-job", params);

        assertEquals("http://localhost:8081/queue/item/99/", queueUrl);
        assertEquals(MediaType.APPLICATION_FORM_URLENCODED, entityCaptor.getValue().getHeaders().getContentType());
        assertEquals("crumb-param", entityCaptor.getValue().getHeaders().getFirst("Jenkins-Crumb"));
    }

    @Test
    @DisplayName("Should reject queue URLs with untrusted host, scheme, or port (SSRF protection)")
    void validateAndNormalizeQueueUrl_SecurityRejections() {
        // Untrusted host
        assertThrows(SecurityException.class, () -> client.validateAndNormalizeQueueUrl("http://attacker.com/queue/item/42/"));

        // Untrusted scheme
        assertThrows(SecurityException.class, () -> client.validateAndNormalizeQueueUrl("https://localhost:8081/queue/item/42/"));

        // Untrusted port
        assertThrows(SecurityException.class, () -> client.validateAndNormalizeQueueUrl("http://localhost:9090/queue/item/42/"));

        // Path not pointing to queue
        assertThrows(IllegalArgumentException.class, () -> client.validateAndNormalizeQueueUrl("http://localhost:8081/other/path/42"));

        // Blank/null location
        assertThrows(IllegalArgumentException.class, () -> client.validateAndNormalizeQueueUrl(""));
        assertThrows(IllegalArgumentException.class, () -> client.validateAndNormalizeQueueUrl(null));
    }

    @Test
    @DisplayName("Should extract numeric queue ID from validated URL")
    void extractQueueId_Success() {
        Long id1 = client.extractQueueId("http://localhost:8081/queue/item/123/");
        assertEquals(123L, id1);

        Long id2 = client.extractQueueId("/queue/item/456");
        assertEquals(456L, id2);
    }

    @Test
    @DisplayName("Should retrieve queue item details and handle executable build number")
    void getQueueItem_Success() {
        JenkinsExecutable executable = JenkinsExecutable.builder()
                .number(42)
                .url("http://localhost:8081/job/ci-job/42/")
                .build();

        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(15L)
                .blocked(false)
                .buildable(true)
                .executable(executable)
                .build();

        when(restTemplate.exchange(eq("http://localhost:8081/queue/item/15/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueItem.class)))
                .thenReturn(new ResponseEntity<>(queueItem, HttpStatus.OK));

        JenkinsQueueItem result = client.getQueueItem(15L);
        assertNotNull(result);
        assertEquals(15L, result.getId());
        assertTrue(result.isExecutable());
        assertEquals(42, result.getBuildNumber());

        Integer buildNumber = client.getBuildNumberFromQueue(15L);
        assertEquals(42, buildNumber);
    }

    @Test
    @DisplayName("Should return null build number when queue item is not yet executable")
    void getBuildNumberFromQueue_NotYetExecutable() {
        JenkinsQueueItem queueItem = JenkinsQueueItem.builder()
                .id(16L)
                .blocked(true)
                .executable(null)
                .build();

        when(restTemplate.exchange(eq("http://localhost:8081/queue/item/16/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueItem.class)))
                .thenReturn(new ResponseEntity<>(queueItem, HttpStatus.OK));

        Integer buildNumber = client.getBuildNumberFromQueue(16L);
        assertNull(buildNumber);
    }

    @Test
    @DisplayName("Should throw ResourceNotFoundException when queue item is not found")
    void getQueueItem_NotFound() {
        when(restTemplate.exchange(eq("http://localhost:8081/queue/item/999/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueItem.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        assertThrows(ResourceNotFoundException.class, () -> client.getQueueItem(999L));
    }

    @Test
    @DisplayName("cancelQueueItem: Should successfully cancel queued item on Jenkins and confirm queue removal")
    void cancelQueueItem_Success() {
        when(restTemplate.exchange(eq("http://localhost:8081/queue/cancelItem?id=77"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.OK));
        when(restTemplate.exchange(eq("http://localhost:8081/queue/item/77/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueItem.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        boolean result = client.cancelQueueItem(77L);
        assertTrue(result);
    }

    @Test
    @DisplayName("cancelQueueItem: Rejects cross-origin redirect to untrusted host")
    void cancelQueueItem_UntrustedRedirect_ThrowsSecurityException() {
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create("http://attacker.com/evil"));
        when(restTemplate.exchange(eq("http://localhost:8081/queue/cancelItem?id=77"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(headers, HttpStatus.FOUND));

        assertThrows(SecurityException.class, () -> client.cancelQueueItem(77L));
    }

    @Test
    @DisplayName("cancelQueueItem: Returns false when item transitioned to executable before cancellation")
    void cancelQueueItem_PromotedToExecutable_ReturnsFalse() {
        when(restTemplate.exchange(eq("http://localhost:8081/queue/cancelItem?id=77"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.OK));
        JenkinsExecutable executable = JenkinsExecutable.builder().number(15).url("http://localhost:8081/job/test/15/").build();
        JenkinsQueueItem item = JenkinsQueueItem.builder().id(77L).executable(executable).build();
        when(restTemplate.exchange(eq("http://localhost:8081/queue/item/77/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueItem.class)))
                .thenReturn(new ResponseEntity<>(item, HttpStatus.OK));

        boolean result = client.cancelQueueItem(77L);
        assertFalse(result);
    }

    @Test
    @DisplayName("cancelQueueItem: Should return false when queue item is not found (404)")
    void cancelQueueItem_NotFound() {
        when(restTemplate.exchange(eq("http://localhost:8081/queue/cancelItem?id=77"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        boolean result = client.cancelQueueItem(77L);
        assertFalse(result);
    }

    @Test
    @DisplayName("cancelQueueItem: Should throw JenkinsTimeoutException on read timeout")
    void cancelQueueItem_Timeout() {
        when(restTemplate.exchange(eq("http://localhost:8081/queue/cancelItem?id=77"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(new org.springframework.web.client.ResourceAccessException("Read timed out", new java.net.SocketTimeoutException("Read timed out")));

        JenkinsTimeoutException ex = assertThrows(JenkinsTimeoutException.class, () -> client.cancelQueueItem(77L));
        assertTrue(ex.getMessage().contains("UNCERTAIN"));
    }

    @Test
    @DisplayName("cancelQueueItem: Should validate queue ID parameter")
    void cancelQueueItem_InvalidId() {
        assertThrows(IllegalArgumentException.class, () -> client.cancelQueueItem(null));
        assertThrows(IllegalArgumentException.class, () -> client.cancelQueueItem(0L));
        assertThrows(IllegalArgumentException.class, () -> client.cancelQueueItem(-5L));
    }

    @Test
    @DisplayName("cancelQueueItemByUrl: Validates URL against origin, cancels item and confirms removal")
    void cancelQueueItemByUrl_Success() {
        when(restTemplate.exchange(eq("http://localhost:8081/queue/cancelItem?id=42"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.OK));
        when(restTemplate.exchange(eq("http://localhost:8081/queue/item/42/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsQueueItem.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        boolean result = client.cancelQueueItemByUrl("http://localhost:8081/queue/item/42/");
        assertTrue(result);
    }

    @Test
    @DisplayName("cancelQueueItemByUrl: Prevents SSRF on untrusted host")
    void cancelQueueItemByUrl_UntrustedHost_ThrowsSecurityException() {
        assertThrows(SecurityException.class, () ->
                client.cancelQueueItemByUrl("http://evil-attacker.com/queue/item/42/"));
    }

    @Test
    @DisplayName("stopBuild: Should successfully stop running build and confirm terminal state")
    void stopBuild_Success() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/test-job/14/stop"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(HttpStatus.OK));
        JenkinsBuildDetails details = JenkinsBuildDetails.builder().number(14).building(false).result("ABORTED").build();
        when(restTemplate.exchange(eq("http://localhost:8081/job/test-job/14/api/json"), eq(HttpMethod.GET), any(HttpEntity.class), eq(JenkinsBuildDetails.class)))
                .thenReturn(new ResponseEntity<>(details, HttpStatus.OK));

        boolean result = client.stopBuild("test-job", 14);
        assertTrue(result);
    }

    @Test
    @DisplayName("stopBuild: Rejects cross-origin redirect to untrusted host")
    void stopBuild_UntrustedRedirect_ThrowsSecurityException() {
        HttpHeaders headers = new HttpHeaders();
        headers.setLocation(URI.create("http://attacker.com/evil"));
        when(restTemplate.exchange(eq("http://localhost:8081/job/test-job/14/stop"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenReturn(new ResponseEntity<>(headers, HttpStatus.FOUND));

        assertThrows(SecurityException.class, () -> client.stopBuild("test-job", 14));
    }

    @Test
    @DisplayName("stopBuild: Should return false when build is not found (404)")
    void stopBuild_NotFound() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/test-job/14/stop"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(HttpClientErrorException.create(HttpStatus.NOT_FOUND, "Not Found", HttpHeaders.EMPTY, null, null));

        boolean result = client.stopBuild("test-job", 14);
        assertFalse(result);
    }

    @Test
    @DisplayName("stopBuild: Should throw JenkinsTimeoutException on timeout")
    void stopBuild_Timeout() {
        when(restTemplate.exchange(eq("http://localhost:8081/job/test-job/14/stop"), eq(HttpMethod.POST), any(HttpEntity.class), eq(Void.class)))
                .thenThrow(new org.springframework.web.client.ResourceAccessException("Read timed out", new java.net.SocketTimeoutException("Read timed out")));

        assertThrows(JenkinsTimeoutException.class, () -> client.stopBuild("test-job", 14));
    }

    @Test
    @DisplayName("stopBuild: Should validate parameters")
    void stopBuild_InvalidParameters() {
        assertThrows(IllegalArgumentException.class, () -> client.stopBuild(null, 14));
        assertThrows(IllegalArgumentException.class, () -> client.stopBuild("job/traversal", 14));
        assertThrows(IllegalArgumentException.class, () -> client.stopBuild("test-job", 0));
        assertThrows(IllegalArgumentException.class, () -> client.stopBuild("test-job", -1));
    }

    @Nested
    @DisplayName("HTTP Client Redirect Layer Tests")
    class HttpClientRedirectLayerTests {

        private RestTemplate testRestTemplate;
        private MockRestServiceServer mockServer;
        private JenkinsApiClient localClient;

        @BeforeEach
        void setUpMockServer() {
            testRestTemplate = new RestTemplate(JenkinsApiClient.createClientHttpRequestFactory(config));
            mockServer = MockRestServiceServer.createServer(testRestTemplate);
            localClient = new JenkinsApiClient(config, testRestTemplate);
        }

        @Test
        @DisplayName("HttpURLConnection: automatic redirect following is explicitly disabled on request factory")
        void testRequestFactoryDisablesInstanceFollowRedirects() throws Exception {
            SimpleClientHttpRequestFactory factory = JenkinsApiClient.createClientHttpRequestFactory(config);
            java.lang.reflect.Method method = SimpleClientHttpRequestFactory.class.getDeclaredMethod("prepareConnection", java.net.HttpURLConnection.class, String.class);
            method.setAccessible(true);
            java.net.HttpURLConnection mockConn = mock(java.net.HttpURLConnection.class);
            method.invoke(factory, mockConn, "POST");
            verify(mockConn, atLeastOnce()).setInstanceFollowRedirects(false);
        }

        @Test
        @DisplayName("1. Same-origin redirect: follows redirect to validated target preserving credentials")
        void testSameOriginRedirect_FollowsAndPreservesCredentials() {
            mockServer.expect(requestTo("http://localhost:8081/job/test-job/api/json"))
                    .andExpect(method(HttpMethod.GET))
                    .andExpect(header(HttpHeaders.AUTHORIZATION, "Basic " + Base64.getEncoder().encodeToString("test-admin:test-api-token-12345".getBytes(StandardCharsets.UTF_8))))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://localhost:8081/job/test-job-redirected/api/json"));

            mockServer.expect(requestTo("http://localhost:8081/job/test-job-redirected/api/json"))
                    .andExpect(method(HttpMethod.GET))
                    .andExpect(header(HttpHeaders.AUTHORIZATION, "Basic " + Base64.getEncoder().encodeToString("test-admin:test-api-token-12345".getBytes(StandardCharsets.UTF_8))))
                    .andRespond(withSuccess("{\"name\":\"test-job-redirected\",\"buildable\":true}", MediaType.APPLICATION_JSON));

            JenkinsJobDetails details = localClient.getJobDetails("test-job");
            assertNotNull(details);
            assertEquals("test-job-redirected", details.getName());
            mockServer.verify();
        }

        @Test
        @DisplayName("2. Cross-origin host redirect: rejects with SecurityException without making follow-up request")
        void testCrossOriginHostRedirect_RejectsWithoutFollowUp() {
            mockServer.expect(requestTo("http://localhost:8081/job/test-job/api/json"))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://attacker.com/evil/api/json"));

            assertThrows(SecurityException.class, () -> localClient.getJobDetails("test-job"));
            mockServer.verify();
        }

        @Test
        @DisplayName("3. Protocol change redirect (http to https): rejects with SecurityException")
        void testProtocolChangeRedirect_RejectsWithSecurityException() {
            mockServer.expect(requestTo("http://localhost:8081/job/test-job/api/json"))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "https://localhost:8081/job/test-job/api/json"));

            assertThrows(SecurityException.class, () -> localClient.getJobDetails("test-job"));
            mockServer.verify();
        }

        @Test
        @DisplayName("4. Port change redirect (8081 to 9090): rejects with SecurityException")
        void testPortChangeRedirect_RejectsWithSecurityException() {
            mockServer.expect(requestTo("http://localhost:8081/job/test-job/api/json"))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://localhost:9090/job/test-job/api/json"));

            assertThrows(SecurityException.class, () -> localClient.getJobDetails("test-job"));
            mockServer.verify();
        }

        @Test
        @DisplayName("5. Malformed Location header value: rejects with SecurityException")
        void testMalformedLocation_RejectsWithSecurityException() {
            mockServer.expect(requestTo("http://localhost:8081/job/test-job/api/json"))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://bad uri with spaces ://invalid"));

            assertThrows(SecurityException.class, () -> localClient.getJobDetails("test-job"));
            mockServer.verify();
        }

        @Test
        @DisplayName("6. Redirect loop: detects cycle and terminates with JenkinsServerException")
        void testRedirectLoop_TerminatesWithException() {
            mockServer.expect(requestTo("http://localhost:8081/job/test-job/api/json"))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://localhost:8081/job/step-2/api/json"));

            mockServer.expect(requestTo("http://localhost:8081/job/step-2/api/json"))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://localhost:8081/job/test-job/api/json"));

            assertThrows(JenkinsServerException.class, () -> localClient.getJobDetails("test-job"));
            mockServer.verify();
        }

        @Test
        @DisplayName("7. Mutation request receives 302: validates origin, does not follow redirect")
        void testMutationRequest_DoesNotFollowRedirect() {
            mockServer.expect(requestTo("http://localhost:8081/crumbIssuer/api/json"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withStatus(HttpStatus.NOT_FOUND));

            mockServer.expect(requestTo("http://localhost:8081/queue/cancelItem?id=99"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://localhost:8081/queue/"));

            mockServer.expect(requestTo("http://localhost:8081/queue/item/99/api/json"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withStatus(HttpStatus.NOT_FOUND));

            boolean result = localClient.cancelQueueItem(99L);
            assertTrue(result);
            mockServer.verify();
        }

        @Test
        @DisplayName("8. Mutation request receives cross-origin redirect: rejects immediately with SecurityException")
        void testMutationRequest_CrossOriginRedirect_ThrowsSecurityException() {
            mockServer.expect(requestTo("http://localhost:8081/crumbIssuer/api/json"))
                    .andExpect(method(HttpMethod.GET))
                    .andRespond(withStatus(HttpStatus.NOT_FOUND));

            mockServer.expect(requestTo("http://localhost:8081/queue/cancelItem?id=99"))
                    .andExpect(method(HttpMethod.POST))
                    .andRespond(withStatus(HttpStatus.FOUND)
                            .header(HttpHeaders.LOCATION, "http://attacker.com/evil"));

            assertThrows(SecurityException.class, () -> localClient.cancelQueueItem(99L));
            mockServer.verify();
        }
    }
}
