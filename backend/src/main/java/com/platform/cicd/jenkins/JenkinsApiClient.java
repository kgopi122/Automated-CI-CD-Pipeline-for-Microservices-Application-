package com.platform.cicd.jenkins;

import com.platform.cicd.common.ResourceConflictException;
import com.platform.cicd.common.ResourceNotFoundException;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.LinkedMultiValueMap;
import org.springframework.util.MultiValueMap;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.HttpStatusCodeException;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
@Slf4j
public class JenkinsApiClient {

    private final JenkinsConfiguration config;
    private final RestTemplate restTemplate;

    @Autowired
    public JenkinsApiClient(JenkinsConfiguration config,
                            @Autowired(required = false) RestTemplate restTemplate) {
        this.config = config;
        this.restTemplate = restTemplate != null ? restTemplate : createDefaultRestTemplate(config);
    }

    public JenkinsApiClient(JenkinsConfiguration config) {
        this(config, null);
    }

    public static SimpleClientHttpRequestFactory createClientHttpRequestFactory(JenkinsConfiguration config) {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory() {
            @Override
            protected void prepareConnection(java.net.HttpURLConnection connection, String httpMethod) throws java.io.IOException {
                super.prepareConnection(connection, httpMethod);
                // Strict HTTP client security: disable automatic redirect following at the transport layer
                connection.setInstanceFollowRedirects(false);
            }
        };
        factory.setConnectTimeout(Duration.ofMillis(config.getConnectTimeoutMs()));
        factory.setReadTimeout(Duration.ofMillis(config.getReadTimeoutMs()));
        return factory;
    }

    private static RestTemplate createDefaultRestTemplate(JenkinsConfiguration config) {
        return new RestTemplate(createClientHttpRequestFactory(config));
    }

    private HttpHeaders createJsonHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(config.getUsername(), config.getApiToken(), StandardCharsets.UTF_8);
        headers.setAccept(List.of(MediaType.APPLICATION_JSON));
        return headers;
    }

    private HttpHeaders createTextHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(config.getUsername(), config.getApiToken(), StandardCharsets.UTF_8);
        headers.setAccept(List.of(MediaType.TEXT_PLAIN, MediaType.ALL));
        return headers;
    }

    private HttpHeaders createXmlMutationHeaders() {
        return createMutationHeaders(MediaType.APPLICATION_XML);
    }

    private HttpHeaders createMutationHeaders(MediaType mediaType) {
        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(config.getUsername(), config.getApiToken(), StandardCharsets.UTF_8);
        if (mediaType != null) {
            headers.setContentType(mediaType);
        }
        headers.setAccept(List.of(MediaType.APPLICATION_JSON, MediaType.APPLICATION_XML, MediaType.TEXT_PLAIN, MediaType.ALL));

        // Attach Jenkins CSRF crumb header if CSRF protection is active
        fetchCrumb().ifPresent(crumb -> {
            if (crumb.getCrumbRequestField() != null && crumb.getCrumb() != null) {
                headers.set(crumb.getCrumbRequestField(), crumb.getCrumb());
            }
        });

        return headers;
    }

    /**
     * Validates that the provided queue location belongs exclusively to the configured Jenkins controller.
     * Prevents SSRF and unauthorized redirects by never following arbitrary URLs.
     */
    public String validateAndNormalizeQueueUrl(String rawLocation) {
        if (rawLocation == null || rawLocation.isBlank()) {
            throw new IllegalArgumentException("Queue location cannot be null or blank");
        }

        String location = rawLocation.trim();
        URI locationUri;
        try {
            locationUri = URI.create(location);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid queue location URI syntax: " + location, e);
        }

        URI baseUri = URI.create(config.getCleanBaseUrl());

        if (locationUri.isAbsolute()) {
            if (!locationUri.getScheme().equalsIgnoreCase(baseUri.getScheme())) {
                throw new SecurityException("Untrusted queue URL scheme: " + locationUri.getScheme() + ". Expected: " + baseUri.getScheme());
            }
            if (!locationUri.getHost().equalsIgnoreCase(baseUri.getHost())) {
                throw new SecurityException("Untrusted queue URL host: " + locationUri.getHost() + ". Expected: " + baseUri.getHost());
            }
            int locationPort = locationUri.getPort() != -1 ? locationUri.getPort() : ("https".equalsIgnoreCase(locationUri.getScheme()) ? 443 : 80);
            int basePort = baseUri.getPort() != -1 ? baseUri.getPort() : ("https".equalsIgnoreCase(baseUri.getScheme()) ? 443 : 80);
            if (locationPort != basePort) {
                throw new SecurityException("Untrusted queue URL port: " + locationPort + ". Expected: " + basePort);
            }
        }

        String path = locationUri.getPath();
        if (path == null || !path.contains("/queue/item/")) {
            throw new IllegalArgumentException("Location header does not point to a Jenkins queue item: " + location);
        }

        if (!path.startsWith("/")) {
            path = "/" + path;
        }
        if (!path.endsWith("/")) {
            path = path + "/";
        }
        return config.getCleanBaseUrl() + path;
    }

    /**
     * Extracts the numeric queue ID from a validated queue location string.
     */
    public Long extractQueueId(String queueLocation) {
        String normalized = validateAndNormalizeQueueUrl(queueLocation);
        Matcher matcher = Pattern.compile("/queue/item/(\\d+)/?").matcher(normalized);
        if (matcher.find()) {
            return Long.parseLong(matcher.group(1));
        }
        throw new IllegalArgumentException("Unable to extract numeric queue ID from queue URL: " + queueLocation);
    }

    /**
     * Retrieves the Jenkins CSRF crumb token when CSRF protection is enabled.
     */
    public Optional<JenkinsCrumb> fetchCrumb() {
        try {
            String url = config.getCleanBaseUrl() + "/crumbIssuer/api/json";
            ResponseEntity<JenkinsCrumb> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsCrumb.class,
                    true
            );
            return Optional.ofNullable(response.getBody());
        } catch (Exception e) {
            log.debug("Jenkins CSRF crumb issuer not available or disabled: {}", e.getMessage());
            return Optional.empty();
        }
    }

    /**
     * Checks if the Jenkins controller is reachable and responds successfully.
     */
    public boolean checkHealth() {
        try {
            String url = config.getCleanBaseUrl() + "/api/json";
            ResponseEntity<JenkinsSystemInfo> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsSystemInfo.class,
                    true
            );
            return response.getStatusCode().is2xxSuccessful();
        } catch (Exception e) {
            log.warn("Jenkins health check failed for URL [{}]: {}", config.getCleanBaseUrl(), e.getMessage());
            return false;
        }
    }

    /**
     * Retrieves Jenkins controller metadata and status.
     */
    public JenkinsSystemInfo getSystemInfo() {
        String url = config.getCleanBaseUrl() + "/api/json";
        try {
            ResponseEntity<JenkinsSystemInfo> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsSystemInfo.class,
                    true
            );
            return response.getBody();
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching system info");
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching system info: {}", e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching system info", e.getStatusCode().value());
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Checks if a specified job exists on the Jenkins controller.
     */
    public boolean jobExists(String jobName) {
        validateJobName(jobName);

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/api/json";

        try {
            ResponseEntity<JenkinsJobDetails> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsJobDetails.class,
                    true
            );
            return response != null && response.getStatusCode().is2xxSuccessful();
        } catch (HttpClientErrorException.NotFound e) {
            return false;
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when checking job existence for [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when checking job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when checking job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves details for a specific Jenkins job.
     */
    public JenkinsJobDetails getJobDetails(String jobName) {
        validateJobName(jobName);

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/api/json";

        try {
            ResponseEntity<JenkinsJobDetails> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsJobDetails.class,
                    true
            );
            return response.getBody();
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins job not found: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching job details for [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching job details for [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching job details for [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Creates a new Jenkins job using its XML definition.
     */
    public void createJob(String jobName, String jobXml) {
        validateJobName(jobName);
        if (jobXml == null || jobXml.isBlank()) {
            throw new IllegalArgumentException("Job XML configuration cannot be null or blank");
        }

        if (jobExists(jobName)) {
            throw new ResourceConflictException("Jenkins job already exists: " + jobName);
        }

        String encodedJobName = UriUtils.encodeQueryParam(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/createItem?name=" + encodedJobName;

        try {
            executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(jobXml, createXmlMutationHeaders()),
                    Void.class,
                    false
            );
        } catch (HttpClientErrorException.BadRequest e) {
            String error = e.getResponseBodyAsString();
            if (error != null && error.toLowerCase().contains("already exists")) {
                throw new ResourceConflictException("Jenkins job already exists: " + jobName);
            }
            throw new JenkinsServerException("Failed to create Jenkins job [" + jobName + "]: " + e.getMessage(), e);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when creating job [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when creating job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error [{}] when creating job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves the XML configuration for a specific Jenkins job.
     */
    public String getJobConfigXml(String jobName) {
        validateJobName(jobName);

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/config.xml";

        HttpHeaders headers = new HttpHeaders();
        headers.setBasicAuth(config.getUsername(), config.getApiToken(), StandardCharsets.UTF_8);
        headers.setAccept(List.of(MediaType.APPLICATION_XML, MediaType.TEXT_PLAIN, MediaType.ALL));

        try {
            ResponseEntity<String> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(headers),
                    String.class,
                    true
            );
            return response.getBody() != null ? response.getBody() : "";
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins job not found: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching config for job [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching config for job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error [{}] when fetching config for job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Updates an existing Jenkins job configuration XML.
     */
    public void updateJob(String jobName, String jobXml) {
        validateJobName(jobName);
        if (jobXml == null || jobXml.isBlank()) {
            throw new IllegalArgumentException("Job XML configuration cannot be null or blank");
        }

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/config.xml";

        try {
            executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(jobXml, createXmlMutationHeaders()),
                    Void.class,
                    false
            );
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins job not found: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when updating job [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when updating job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error [{}] when updating job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Deletes an existing Jenkins job.
     */
    public void deleteJob(String jobName) {
        validateJobName(jobName);

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/doDelete";

        try {
            executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(createXmlMutationHeaders()),
                    Void.class,
                    false
            );
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins job not found: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when deleting job [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when deleting job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error [{}] when deleting job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Triggers a build for the specified Jenkins job.
     * Attaches CSRF crumb header and returns the validated queue item URL from the Location header.
     *
     * @param jobName Name of the Jenkins job to trigger
     * @return Validated full URL of the queued execution on the configured controller
     */
    public String triggerBuild(String jobName) {
        validateJobName(jobName);

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/build";

        try {
            ResponseEntity<Void> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(createMutationHeaders(null)),
                    Void.class,
                    false
            );

            return extractAndValidateQueueUrl(response, jobName);
        } catch (HttpClientErrorException.NotFound e) {
            log.error("Jenkins job not found when triggering build for [{}]", jobName);
            throw new ResourceNotFoundException("Jenkins job not found: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication or CSRF failed when triggering build for [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed or insufficient permissions for Jenkins job: " + jobName);
        } catch (HttpClientErrorException.BadRequest e) {
            log.error("Jenkins rejected build trigger for job [{}]: {}", jobName, e.getResponseBodyAsString());
            throw new JenkinsServerException("Jenkins rejected build trigger for job [" + jobName + "] (400 Bad Request): " + e.getMessage(), e);
        } catch (ResourceAccessException e) {
            if (isTimeout(e)) {
                log.error("Jenkins build trigger timed out for job [{}]. Outcome on controller is UNCERTAIN.", jobName);
                throw new JenkinsTimeoutException("Build trigger timed out for job [" + jobName + "]. Jenkins may still have queued the build.", jobName, e);
            }
            log.error("Jenkins connection error when triggering job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when triggering job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Triggers a parameterized build for the specified Jenkins job.
     * Parameters are passed as form-urlencoded data with CSRF protection.
     *
     * @param jobName Name of the Jenkins job
     * @param parameters Key-value build parameters
     * @return Validated full URL of the queued execution
     */
    public String triggerBuildWithParameters(String jobName, Map<String, String> parameters) {
        if (parameters == null || parameters.isEmpty()) {
            return triggerBuild(jobName);
        }
        validateJobName(jobName);

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/buildWithParameters";

        MultiValueMap<String, String> formBody = new LinkedMultiValueMap<>();
        parameters.forEach(formBody::add);

        try {
            ResponseEntity<Void> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(formBody, createMutationHeaders(MediaType.APPLICATION_FORM_URLENCODED)),
                    Void.class,
                    false
            );

            return extractAndValidateQueueUrl(response, jobName);
        } catch (HttpClientErrorException.NotFound e) {
            log.error("Jenkins job not found when triggering parameterized build for [{}]", jobName);
            throw new ResourceNotFoundException("Jenkins job not found: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication or CSRF failed when triggering parameterized build for [{}]", jobName);
            throw new JenkinsAuthenticationException("Authentication failed or insufficient permissions for Jenkins job: " + jobName);
        } catch (HttpClientErrorException.BadRequest e) {
            log.error("Jenkins rejected parameterized build trigger for job [{}]: {}", jobName, e.getResponseBodyAsString());
            throw new JenkinsServerException("Jenkins rejected parameterized build trigger for job [" + jobName + "] (400 Bad Request): " + e.getMessage(), e);
        } catch (ResourceAccessException e) {
            if (isTimeout(e)) {
                log.error("Jenkins parameterized build trigger timed out for job [{}]. Outcome on controller is UNCERTAIN.", jobName);
                throw new JenkinsTimeoutException("Build trigger timed out for job [" + jobName + "]. Jenkins may still have queued the build.", jobName, e);
            }
            log.error("Jenkins connection error when triggering parameterized job [{}]: {}", jobName, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when triggering parameterized job [{}]", e.getStatusCode().value(), jobName);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves queue item details by numeric queue ID.
     */
    public JenkinsQueueItem getQueueItem(Long queueId) {
        if (queueId == null || queueId <= 0) {
            throw new IllegalArgumentException("Queue ID must be a positive integer");
        }

        String url = config.getCleanBaseUrl() + "/queue/item/" + queueId + "/api/json";

        try {
            ResponseEntity<JenkinsQueueItem> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsQueueItem.class,
                    true
            );
            return response.getBody();
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins queue item not found: " + queueId);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching queue item [{}]", queueId);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching queue item [{}]: {}", queueId, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching queue item [{}]", e.getStatusCode().value(), queueId);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves queue item details using a validated queue item URL.
     */
    public JenkinsQueueItem getQueueItemByUrl(String queueUrl) {
        Long queueId = extractQueueId(queueUrl);
        return getQueueItem(queueId);
    }

    /**
     * Retrieves the resulting Jenkins build number once the queue item has started execution.
     * Returns null if the item is still queued and not yet executable.
     */
    public Integer getBuildNumberFromQueue(Long queueId) {
        JenkinsQueueItem queueItem = getQueueItem(queueId);
        return (queueItem != null && queueItem.isExecutable()) ? queueItem.getBuildNumber() : null;
    }

    /**
     * Retrieves the resulting Jenkins build number by queue URL once executable.
     */
    public Integer getBuildNumberFromQueueUrl(String queueUrl) {
        JenkinsQueueItem queueItem = getQueueItemByUrl(queueUrl);
        return (queueItem != null && queueItem.isExecutable()) ? queueItem.getBuildNumber() : null;
    }

    /**
     * Retrieves build parameters for a specific Jenkins queue item.
     */
    public Map<String, String> getQueueItemParameters(Long queueId) {
        JenkinsQueueItem item = getQueueItem(queueId);
        return item != null ? item.getParameters() : java.util.Collections.emptyMap();
    }

    private String extractAndValidateQueueUrl(ResponseEntity<?> response, String jobName) {
        String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
        if (location == null || location.isBlank()) {
            throw new JenkinsServerException("Jenkins accepted trigger for job [" + jobName + "] but did not return a Location header");
        }
        return validateAndNormalizeQueueUrl(location);
    }

    private boolean isTimeout(ResourceAccessException e) {
        if (e.getCause() instanceof java.net.SocketTimeoutException) {
            return true;
        }
        String msg = e.getMessage();
        return msg != null && (msg.toLowerCase().contains("timed out") || msg.toLowerCase().contains("timeout"));
    }

    /**
     * Retrieves details and status for a specific Jenkins build.
     */
    public JenkinsBuildDetails getBuildDetails(String jobName, int buildNumber) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/" + buildNumber + "/api/json";

        try {
            ResponseEntity<JenkinsBuildDetails> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsBuildDetails.class,
                    true
            );
            return response.getBody();
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins build #" + buildNumber + " not found for job: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching build details for [{}] #{}", jobName, buildNumber);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching build [{}] #{}: {}", jobName, buildNumber, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching build [{}] #{}", e.getStatusCode().value(), jobName, buildNumber);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves build parameters for a specific Jenkins build.
     */
    public Map<String, String> getBuildParameters(String jobName, int buildNumber) {
        JenkinsBuildDetails details = getBuildDetails(jobName, buildNumber);
        return details != null ? details.getParameters() : java.util.Collections.emptyMap();
    }

    /**
     * Retrieves console text output for a specific build.
     */
    public String getConsoleOutput(String jobName, int buildNumber) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/" + buildNumber + "/consoleText";

        try {
            ResponseEntity<String> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createTextHeaders()),
                    String.class,
                    true
            );
            return response.getBody() != null ? response.getBody() : "";
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins build #" + buildNumber + " not found for job: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching console output for [{}] #{}", jobName, buildNumber);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching console output for [{}] #{}: {}", jobName, buildNumber, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching console output for [{}] #{}", e.getStatusCode().value(), jobName, buildNumber);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves progressive console output chunk starting from a specific byte offset.
     *
     * @param jobName Name of the Jenkins job
     * @param buildNumber Execution build number
     * @param startOffset Byte offset from which to stream logs (0-based)
     * @return JenkinsProgressiveLog containing byte slice, headers, and offsets
     */
    public JenkinsProgressiveLog getProgressiveLog(String jobName, int buildNumber, long startOffset) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }
        if (startOffset < 0) {
            throw new IllegalArgumentException("Start offset must be non-negative");
        }

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/" + buildNumber + "/logText/progressiveText?start=" + startOffset;

        try {
            ResponseEntity<byte[]> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createTextHeaders()),
                    byte[].class,
                    true
            );

            byte[] body = response.getBody() != null ? response.getBody() : new byte[0];
            HttpHeaders headers = response.getHeaders();

            String textSizeHeader = headers.getFirst("X-Text-Size");
            String moreDataHeader = headers.getFirst("X-More-Data");
            boolean hasMoreData = Boolean.parseBoolean(moreDataHeader);

            long textSize = startOffset + body.length;
            if (textSizeHeader != null && !textSizeHeader.isBlank()) {
                try {
                    textSize = Long.parseLong(textSizeHeader.trim());
                } catch (NumberFormatException ignored) {
                }
            }

            return JenkinsProgressiveLog.builder()
                    .rawBytes(body)
                    .startOffset(startOffset)
                    .nextByteOffset(textSize)
                    .hasMoreData(hasMoreData)
                    .bytesRead(body.length)
                    .build();
        } catch (HttpClientErrorException.NotFound e) {
            throw new ResourceNotFoundException("Jenkins build #" + buildNumber + " not found for job: " + jobName);
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching progressive log for [{}] #{}", jobName, buildNumber);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching progressive log for [{}] #{}: {}", jobName, buildNumber, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching progressive log for [{}] #{}", e.getStatusCode().value(), jobName, buildNumber);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Retrieves current build queue information.
     */
    public JenkinsQueueInfo getQueue() {
        String url = config.getCleanBaseUrl() + "/queue/api/json";
        try {
            ResponseEntity<JenkinsQueueInfo> response = executeWithRedirectHandling(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    JenkinsQueueInfo.class,
                    true
            );
            return response.getBody();
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication failed when fetching build queue");
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            log.error("Jenkins connection error when fetching build queue: {}", e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when fetching build queue", e.getStatusCode().value());
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    private static final int MAX_REDIRECT_HOPS = 3;

    /**
     * Validates that an HTTP redirect Location points exclusively to the configured Jenkins controller origin.
     * Rejects cross-origin host, port, scheme changes, and malformed locations.
     * Resolves relative paths against the current URI or clean base URL.
     *
     * @param currentUri The current request URI (can be null)
     * @param redirectLocation The Location header value
     * @return Validated same-origin absolute URI
     */
    public URI validateAndResolveRedirectUri(URI currentUri, String redirectLocation) {
        if (redirectLocation == null || redirectLocation.isBlank()) {
            throw new JenkinsServerException("Redirect response missing Location header");
        }

        URI resolved;
        try {
            URI rawLocationUri = URI.create(redirectLocation.trim());
            if (rawLocationUri.isAbsolute()) {
                resolved = rawLocationUri;
            } else {
                URI base = (currentUri != null) ? currentUri : URI.create(config.getCleanBaseUrl());
                resolved = base.resolve(rawLocationUri);
            }
        } catch (IllegalArgumentException e) {
            throw new SecurityException("Malformed redirect location URI: " + redirectLocation, e);
        }

        URI baseUri = URI.create(config.getCleanBaseUrl());

        if (resolved.getScheme() == null || !resolved.getScheme().equalsIgnoreCase(baseUri.getScheme())) {
            throw new SecurityException("Untrusted redirect scheme: " + resolved.getScheme() + ". Expected: " + baseUri.getScheme());
        }

        if (resolved.getHost() == null || !resolved.getHost().equalsIgnoreCase(baseUri.getHost())) {
            throw new SecurityException("Untrusted cross-origin redirect host: " + resolved.getHost() + ". Expected: " + baseUri.getHost());
        }

        int redirectPort = resolved.getPort() != -1 ? resolved.getPort() : ("https".equalsIgnoreCase(resolved.getScheme()) ? 443 : 80);
        int basePort = baseUri.getPort() != -1 ? baseUri.getPort() : ("https".equalsIgnoreCase(baseUri.getScheme()) ? 443 : 80);
        if (redirectPort != basePort) {
            throw new SecurityException("Untrusted cross-origin redirect port: " + redirectPort + ". Expected: " + basePort);
        }

        return resolved;
    }

    /**
     * Validates that an HTTP redirect location header points exclusively to the configured Jenkins controller origin.
     * Prevents SSRF attacks via malicious external redirects.
     */
    public void validateRedirectOrigin(String redirectLocation) {
        if (redirectLocation == null || redirectLocation.isBlank()) {
            return;
        }
        validateAndResolveRedirectUri(null, redirectLocation);
    }

    /**
     * Centralized execution pipeline with strict HTTP redirect handling:
     * - Automatic redirect following is disabled at the HTTP-client transport layer.
     * - Every 3xx response is intercepted and its Location header validated against the configured Jenkins origin.
     * - Cross-origin host, port, and scheme changes are rejected with SecurityException before any follow-up request.
     * - Jenkins credentials and crumb headers are strictly preserved and never sent to an untrusted origin.
     * - Loop detection and maximum hop limits prevent infinite redirect loops.
     * - Mutation requests (followRedirects=false) validate origin and never perform follow-up requests.
     */
    public <T> ResponseEntity<T> executeWithRedirectHandling(
            String initialUrl,
            HttpMethod method,
            HttpEntity<?> requestEntity,
            Class<T> responseType,
            boolean followRedirects) {

        URI currentUri = URI.create(initialUrl);
        HttpMethod currentMethod = method;
        HttpEntity<?> currentEntity = requestEntity;
        java.util.Set<String> visitedUris = new java.util.HashSet<>();
        visitedUris.add(currentUri.toString());

        for (int hop = 0; hop <= MAX_REDIRECT_HOPS; hop++) {
            ResponseEntity<T> response = restTemplate.exchange(
                    currentUri.toString(),
                    currentMethod,
                    currentEntity,
                    responseType
            );

            if (!response.getStatusCode().is3xxRedirection()) {
                return response;
            }

            // Received 3xx redirection: inspect and strictly validate Location
            String location = response.getHeaders().getFirst(HttpHeaders.LOCATION);
            if (location == null || location.isBlank()) {
                if (!followRedirects) {
                    // For mutations: if response returns 302 without Location, mutation is completed on server
                    return response;
                }
                throw new JenkinsServerException("Redirect response missing Location header");
            }
            URI nextUri = validateAndResolveRedirectUri(currentUri, location);

            if (!followRedirects) {
                // For mutations: validate origin and do not perform follow-up request
                return response;
            }

            if (hop == MAX_REDIRECT_HOPS) {
                throw new JenkinsServerException("Too many redirects: exceeded maximum hop limit of " + MAX_REDIRECT_HOPS);
            }

            if (!visitedUris.add(nextUri.toString())) {
                throw new JenkinsServerException("Redirect loop detected for URI: " + nextUri);
            }

            // Safe same-origin redirect: prepare follow-up request preserving credentials
            currentUri = nextUri;
            if (response.getStatusCode() == HttpStatus.SEE_OTHER ||
                response.getStatusCode() == HttpStatus.FOUND ||
                response.getStatusCode() == HttpStatus.MOVED_PERMANENTLY) {
                currentMethod = HttpMethod.GET;
                currentEntity = new HttpEntity<>(currentEntity.getHeaders());
            }
        }

        throw new JenkinsServerException("Redirect processing failed for URI: " + initialUrl);
    }

    /**
     * Verifies that a queue item was removed from the Jenkins build queue or cancelled.
     * Does not assume the cancelItem POST status code alone guarantees queue removal.
     */
    public boolean verifyQueueItemRemoved(Long queueId) {
        try {
            JenkinsQueueItem item = getQueueItem(queueId);
            if (item == null || Boolean.TRUE.equals(item.getCancelled())) {
                return true;
            }
            if (item.isExecutable() || item.getBuildNumber() != null) {
                log.warn("Queue item [{}] transitioned to executable build #{} before cancellation took effect",
                        queueId, item.getBuildNumber());
                return false;
            }
            // If still queued, poll briefly up to 3 times (100ms interval) to allow Jenkins to remove it
            for (int i = 0; i < 3; i++) {
                try {
                    Thread.sleep(100);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    break;
                }
                try {
                    JenkinsQueueItem polled = getQueueItem(queueId);
                    if (polled == null || Boolean.TRUE.equals(polled.getCancelled())) {
                        return true;
                    }
                    if (polled.isExecutable() || polled.getBuildNumber() != null) {
                        return false;
                    }
                } catch (ResourceNotFoundException e) {
                    return true;
                }
            }
            return false;
        } catch (ResourceNotFoundException e) {
            return true;
        } catch (JenkinsTimeoutException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Error while verifying queue removal for item [{}]: {}", queueId, e.getMessage());
            return false;
        }
    }

    /**
     * Verifies that a running Jenkins build has reached a terminal state following a stop request.
     * Does not assume the stop POST status code alone guarantees build termination.
     */
    public boolean verifyBuildStopped(String jobName, int buildNumber) {
        try {
            for (int i = 0; i < 4; i++) {
                try {
                    JenkinsBuildDetails details = getBuildDetails(jobName, buildNumber);
                    if (details != null && Boolean.FALSE.equals(details.getBuilding())) {
                        log.info("Verified Jenkins build [{}] #{} terminated with result: {}", jobName, buildNumber, details.getResult());
                        return true;
                    }
                } catch (ResourceNotFoundException e) {
                    return true;
                }

                if (i < 3) {
                    try {
                        Thread.sleep(100);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                }
            }
            log.warn("Jenkins build [{}] #{} remained in building state after stop verification attempts", jobName, buildNumber);
            return false;
        } catch (JenkinsTimeoutException e) {
            throw e;
        } catch (Exception e) {
            log.warn("Error while verifying build stop for [{}] #{}: {}", jobName, buildNumber, e.getMessage());
            return false;
        }
    }

    /**
     * Cancels a queued build item on the Jenkins controller using its numeric queue ID.
     * Verifies queue removal via subsequent API read to confirm cancellation.
     *
     * @param queueId Positive numeric Jenkins queue ID
     * @return true if Jenkins accepted the cancellation and verified queue removal, false otherwise
     */
    public boolean cancelQueueItem(Long queueId) {
        if (queueId == null || queueId <= 0) {
            throw new IllegalArgumentException("Queue ID must be a positive integer");
        }

        String url = config.getCleanBaseUrl() + "/queue/cancelItem?id=" + queueId;

        try {
            executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(createMutationHeaders(null)),
                    Void.class,
                    false
            );

            return verifyQueueItemRemoved(queueId);
        } catch (HttpClientErrorException.NotFound e) {
            log.info("Queue item [{}] not found on Jenkins controller during cancellation (may have started or already departed)", queueId);
            return false;
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication or CSRF failed when cancelling queue item [{}]", queueId);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            if (isTimeout(e)) {
                log.error("Jenkins queue item cancellation timed out for item [{}]. Outcome is UNCERTAIN.", queueId);
                throw new JenkinsTimeoutException("Queue item cancellation timed out for item [" + queueId + "]. Jenkins state is UNCERTAIN.", "queue-" + queueId, e);
            }
            log.error("Jenkins connection error when cancelling queue item [{}]: {}", queueId, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when cancelling queue item [{}]", e.getStatusCode().value(), queueId);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Cancels a queued build item using its validated queue URL.
     * Performs strict host, scheme, and origin validation to prevent SSRF before extracting the ID.
     */
    public boolean cancelQueueItemByUrl(String queueUrl) {
        Long queueId = extractQueueId(queueUrl);
        return cancelQueueItem(queueId);
    }

    /**
     * Gracefully stops a running build on the Jenkins controller.
     * Verifies build termination via subsequent API read to confirm stop.
     *
     * @param jobName Name of the Jenkins job
     * @param buildNumber Execution build number on the controller
     * @return true if stop request was accepted by Jenkins and verified stopped, false if build was not found (already finished)
     */
    public boolean stopBuild(String jobName, int buildNumber) {
        validateJobName(jobName);
        if (buildNumber <= 0) {
            throw new IllegalArgumentException("Build number must be a positive integer");
        }

        String encodedJobName = UriUtils.encodePathSegment(jobName.trim(), StandardCharsets.UTF_8);
        String url = config.getCleanBaseUrl() + "/job/" + encodedJobName + "/" + buildNumber + "/stop";

        try {
            executeWithRedirectHandling(
                    url,
                    HttpMethod.POST,
                    new HttpEntity<>(createMutationHeaders(null)),
                    Void.class,
                    false
            );

            return verifyBuildStopped(jobName, buildNumber);
        } catch (HttpClientErrorException.NotFound e) {
            log.info("Jenkins build [{}] #{} not found during stop request (may have already completed)", jobName, buildNumber);
            return false;
        } catch (HttpClientErrorException.Unauthorized | HttpClientErrorException.Forbidden e) {
            log.error("Jenkins authentication or CSRF failed when stopping build [{}] #{}", jobName, buildNumber);
            throw new JenkinsAuthenticationException("Authentication failed for Jenkins controller at: " + config.getCleanBaseUrl());
        } catch (ResourceAccessException e) {
            if (isTimeout(e)) {
                log.error("Jenkins build stop timed out for [{}] #{}. Outcome is UNCERTAIN.", jobName, buildNumber);
                throw new JenkinsTimeoutException("Build stop timed out for [" + jobName + "] #" + buildNumber + ". Jenkins state is UNCERTAIN.", jobName, e);
            }
            log.error("Jenkins connection error when stopping build [{}] #{}: {}", jobName, buildNumber, e.getMessage());
            throw new JenkinsServerException("Failed to connect to Jenkins controller at " + config.getCleanBaseUrl() + ": " + e.getMessage(), e);
        } catch (HttpStatusCodeException e) {
            log.error("Jenkins server returned error status [{}] when stopping build [{}] #{}", e.getStatusCode().value(), jobName, buildNumber);
            throw new JenkinsServerException("Jenkins server error (" + e.getStatusCode().value() + "): " + e.getStatusText(), e);
        }
    }

    /**
     * Queries the Jenkins controller's `/computer/api/json` endpoint to detect the actual
     * operating system of the Jenkins execution node(s).
     * Never infers OS from the Spring Boot server's own JVM/OS and never defaults UNKNOWN to LINUX.
     */
    @SuppressWarnings("unchecked")
    public JenkinsNodeInfo detectExecutionEnvironment() {
        String url = config.getCleanBaseUrl()
                + "/computer/api/json?tree=computer[displayName,offline,idle,monitorData[hudson.node_monitors.ArchitectureMonitor]]";
        try {
            ResponseEntity<Map> response = restTemplate.exchange(
                    url,
                    HttpMethod.GET,
                    new HttpEntity<>(createJsonHeaders()),
                    Map.class
            );
            Map<String, Object> body = response.getBody();
            if (body == null || !(body.get("computer") instanceof List<?> computers) || computers.isEmpty()) {
                return JenkinsNodeInfo.builder()
                        .environment(JenkinsExecutionEnvironment.UNKNOWN)
                        .online(false)
                        .detectionSource("JENKINS_COMPUTER_API")
                        .diagnosticMessage("Jenkins /computer/api/json returned no execution nodes.")
                        .build();
            }

            Map<String, Object> selectedNode = null;
            for (Object item : computers) {
                if (item instanceof Map<?, ?> raw) {
                    Map<String, Object> node = (Map<String, Object>) raw;
                    if (!Boolean.TRUE.equals(node.get("offline"))) {
                        selectedNode = node;
                        break;
                    }
                    if (selectedNode == null) {
                        selectedNode = node;
                    }
                }
            }

            if (selectedNode == null) {
                return JenkinsNodeInfo.builder()
                        .environment(JenkinsExecutionEnvironment.UNKNOWN)
                        .online(false)
                        .detectionSource("JENKINS_COMPUTER_API")
                        .diagnosticMessage("No valid Jenkins node metadata found.")
                        .build();
            }

            String displayName = selectedNode.get("displayName") != null
                    ? String.valueOf(selectedNode.get("displayName"))
                    : "Built-In Node";
            boolean online = !Boolean.TRUE.equals(selectedNode.get("offline"));
            String archMonitor = null;
            if (selectedNode.get("monitorData") instanceof Map<?, ?> monitorData) {
                Object rawArch = monitorData.get("hudson.node_monitors.ArchitectureMonitor");
                if (rawArch != null) {
                    archMonitor = String.valueOf(rawArch);
                }
            }

            JenkinsExecutionEnvironment env = classifyOsArchitecture(displayName, archMonitor);
            String diag = env == JenkinsExecutionEnvironment.UNKNOWN
                    ? "Jenkins node '" + displayName + "' did not report ArchitectureMonitor OS metadata (online=" + online + "). Select execution environment manually."
                    : "Detected Jenkins node '" + displayName + "' (" + archMonitor + ")";

            return JenkinsNodeInfo.builder()
                    .environment(env)
                    .nodeName(displayName)
                    .osDescription(archMonitor)
                    .architecture(archMonitor)
                    .online(online)
                    .detectionSource("JENKINS_COMPUTER_API")
                    .diagnosticMessage(diag)
                    .build();
        } catch (Exception e) {
            log.warn("Failed to detect Jenkins agent OS from {}: {}", url, e.getMessage());
            return JenkinsNodeInfo.builder()
                    .environment(JenkinsExecutionEnvironment.UNKNOWN)
                    .online(false)
                    .detectionSource("JENKINS_COMPUTER_API")
                    .diagnosticMessage("Unable to query Jenkins node OS: " + e.getMessage())
                    .build();
        }
    }

    public static JenkinsExecutionEnvironment classifyOsArchitecture(String displayName, String archMonitor) {
        if (archMonitor == null || archMonitor.isBlank()) {
            return JenkinsExecutionEnvironment.UNKNOWN;
        }
        String lowerArch = archMonitor.toLowerCase(java.util.Locale.ROOT);
        String lowerName = displayName != null ? displayName.toLowerCase(java.util.Locale.ROOT) : "";
        if (lowerArch.contains("windows")) {
            return JenkinsExecutionEnvironment.WINDOWS;
        }
        if (lowerArch.contains("linux") || lowerArch.contains("mac") || lowerArch.contains("darwin")) {
            if (lowerName.contains("docker") || lowerName.contains("container")) {
                return JenkinsExecutionEnvironment.DOCKER_LINUX;
            }
            return JenkinsExecutionEnvironment.LINUX;
        }
        return JenkinsExecutionEnvironment.UNKNOWN;
    }

    private void validateJobName(String jobName) {
        if (jobName == null || jobName.isBlank()) {
            throw new IllegalArgumentException("Job name cannot be null or blank");
        }
        String trimmed = jobName.trim();
        if (trimmed.contains("..") || trimmed.contains("/") || trimmed.contains("\\")) {
            throw new IllegalArgumentException("Invalid job name: path traversal and slash characters not permitted");
        }
    }
}
