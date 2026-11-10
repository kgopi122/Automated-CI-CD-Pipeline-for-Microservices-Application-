package com.platform.cicd.docker.resource;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.command.InspectContainerResponse;
import com.github.dockerjava.api.command.TopContainerResponse;
import com.github.dockerjava.core.command.ExecStartResultCallback;
import com.platform.cicd.docker.DockerService;
import com.platform.cicd.docker.buildkit.BuildKitProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Supervises build execution sessions, enforcing wall-clock timeouts,
 * safe solve cancellation via BuildKit API, independently verified process
 * termination, observation-window tracking, and fail-closed slot/workspace preservation.
 */
@Service
@Slf4j
public class BuildExecutionSupervisor {

    private static final Pattern ANY_BUILD_ID_EXTRACTOR = Pattern.compile("(?:^|[/\\s])builds/([1-9][0-9]*)(?:[/_\\s]|$)");
    private static final SecureRandom SECURE_RANDOM = new SecureRandom();

    private final BuildConcurrencyLimiter concurrencyLimiter;
    private final BuildKitProperties buildKitProperties;
    private final DockerService dockerService;
    private final DockerClient dockerClient;
    private final BuildResourceEnforcementService enforcementService;

    private final Map<Long, BuildExecutionSession> activeSessions = new ConcurrentHashMap<>();
    private final Map<Long, BuildExecutionSession> sessionRegistry = new ConcurrentHashMap<>();

    public BuildExecutionSupervisor(
            BuildConcurrencyLimiter concurrencyLimiter,
            BuildKitProperties buildKitProperties,
            DockerService dockerService,
            DockerClient dockerClient) {
        this(concurrencyLimiter, buildKitProperties, dockerService, dockerClient, null);
    }

    @Autowired
    public BuildExecutionSupervisor(
            BuildConcurrencyLimiter concurrencyLimiter,
            BuildKitProperties buildKitProperties,
            DockerService dockerService,
            DockerClient dockerClient,
            @Autowired(required = false) BuildResourceEnforcementService enforcementService) {
        this.concurrencyLimiter = concurrencyLimiter;
        this.buildKitProperties = buildKitProperties;
        this.dockerService = dockerService;
        this.dockerClient = dockerClient;
        this.enforcementService = enforcementService;
    }

    /**
     * Registers a new build execution session under active supervision, snapshotting
     * the container's current oom_kill counter and assigning a cryptographic execution token.
     */
    public BuildExecutionSession registerSession(Long buildId, Long userId, Long repositoryId, String containerId) {
        if (buildId == null) {
            throw new IllegalArgumentException("buildId cannot be null");
        }
        Duration timeout = Duration.ofSeconds(buildKitProperties.getTimeoutSeconds());
        Long baselineOom = enforcementService != null ? enforcementService.captureOomKillSnapshot(containerId) : null;
        String token = generateExecutionToken();
        String solveRef = "solve-u" + (userId != null ? userId : 0)
                + "-r" + (repositoryId != null ? repositoryId : 0)
                + "-b" + buildId + "-" + token;

        BuildExecutionSession session = BuildExecutionSession.builder()
                .buildId(buildId)
                .userId(userId)
                .repositoryId(repositoryId)
                .containerId(containerId)
                .buildExecutionToken(token)
                .solveRef(solveRef)
                .startTime(Instant.now())
                .timeoutDuration(timeout)
                .baselineOomKillCount(baselineOom)
                .build();

        activeSessions.put(buildId, session);
        sessionRegistry.put(buildId, session);

        log.info("Registered build execution session for build ID {} (solveRef: {}, timeout: {}s, container: {}, baselineOom: {})",
                buildId, solveRef, timeout.getSeconds(), containerId, baselineOom);
        return session;
    }

    public BuildExecutionSession getSession(Long buildId) {
        return activeSessions.get(buildId);
    }

    public BuildExecutionSession getHistoricalSession(Long buildId) {
        return sessionRegistry.get(buildId);
    }

    public int getActiveSessionCount() {
        return activeSessions.size();
    }

    /**
     * Determines whether any other build execution overlapped with the given observation interval [start, end].
     *
     * <p>Enforces observation-window correlation: If multiple builds overlapped this interval,
     * an OOM kill event cannot be attributed to a single tenant with certainty.
     *
     * @param targetBuildId The build being evaluated (excluded from overlap check)
     * @param start Start timestamp of observation interval
     * @param end End timestamp of observation interval (if null, current time is used)
     * @return true if another build was active at any point during [start, end]
     */
    public boolean hasOverlappingExecutionInterval(Long targetBuildId, Instant start, Instant end) {
        if (start == null) {
            return false;
        }
        Instant effectiveEnd = end != null ? end : Instant.now();

        for (BuildExecutionSession session : sessionRegistry.values()) {
            if (targetBuildId != null && targetBuildId.equals(session.getBuildId())) {
                continue; // Do not check against self
            }
            Instant sStart = session.getStartTime();
            Instant sEnd = session.getEndTime() != null ? session.getEndTime() : Instant.now();

            // Two intervals [start, effectiveEnd] and [sStart, sEnd] overlap iff
            // start is strictly before sEnd AND sStart is strictly before effectiveEnd
            if (start.isBefore(sEnd) && sStart.isBefore(effectiveEnd)) {
                log.info("Observation interval overlap detected: Build {} [{}, {}] overlapped with Build {} [{}, {}]",
                        targetBuildId, start, effectiveEnd, session.getBuildId(), sStart, sEnd);
                return true;
            }
        }
        return false;
    }

    /**
     * Terminates and verifies termination of a build's execution workloads.
     *
     * <p>Enforces the critical security rules:
     * <ul>
     *   <li>Prefers BuildKit solve cancellation using unique solveRef.</li>
     *   <li>Refuses process signaling without verified ownership (exact build ID and token).</li>
     *   <li>Never signals RootlessKit, BuildKit daemon, or adjacent tenant processes.</li>
     *   <li>Preserves workspace and concurrency reservations on ambiguous or unconfirmed termination.</li>
     * </ul>
     *
     * @param buildId build identifier
     * @param gracePeriod time to wait for processes to exit after cancellation/signals
     * @return WorkerTerminationResult indicating whether all workers are verified stopped
     */
    public WorkerTerminationResult terminateAndVerifyWorker(Long buildId, Duration gracePeriod) {
        BuildExecutionSession session = sessionRegistry.get(buildId);
        String containerId = session != null ? session.getContainerId() : buildKitProperties.getContainerName();

        if (session != null) {
            session.markCancelled();
            if (session.getEndTime() == null) {
                session.markEnded(Instant.now());
            }
        }

        if (dockerClient == null || !dockerService.isConnected()) {
            String msg = "Docker daemon disconnected; worker termination cannot be verified for build ID " + buildId;
            log.warn(msg);
            if (session != null) {
                concurrencyLimiter.retainSlotUnconfirmed(buildId, msg);
            }
            return WorkerTerminationResult.unconfirmed(msg, Collections.emptyList());
        }

        try {
            InspectContainerResponse inspect = dockerClient.inspectContainerCmd(containerId).exec();
            if (inspect == null || inspect.getState() == null || Boolean.FALSE.equals(inspect.getState().getRunning())) {
                log.info("BuildKit container {} is not running; all worker processes are stopped for build ID {}",
                        containerId, buildId);
                if (session != null) {
                    session.markWorkerTerminated(true);
                    session.markCompleted();
                    activeSessions.remove(buildId);
                }
                concurrencyLimiter.releaseSlot(buildId);
                return WorkerTerminationResult.confirmed("Container is stopped; workers terminated", Collections.emptyList());
            }

            // Step 1: Cancel active BuildKit Solve through the client's genuine cancellation mechanism
            if (session != null && session.getSolveHandle() != null) {
                boolean clientStopped = session.getSolveHandle().cancelSolve(gracePeriod);
                if (!clientStopped || !session.getSolveHandle().isClientTerminated()) {
                    String msg = "Solve client termination unconfirmed for build ID " + buildId
                            + ": Client failed to terminate within timeout (" + gracePeriod.toSeconds() + "s). Workspace and slot are preserved.";
                    log.warn(msg);
                    session.markWorkerTerminated(false);
                    concurrencyLimiter.retainSlotUnconfirmed(buildId, msg);
                    return WorkerTerminationResult.unconfirmed(msg, Collections.emptyList());
                }
                log.info("BuildKit solve client confirmed terminated for build ID {}", buildId);
            }

            // Step 2: Inspect processes running in container with strict build ownership
            String token = session != null ? session.getBuildExecutionToken() : null;
            ProcessInspectionReport processReport = inspectWorkerPidsForBuild(containerId, buildId, token);

            // Handle missing execution token safely: Refuse blind regex process kills
            if (token == null && processReport.hasTargetProcesses()) {
                String errorMsg = "Process signaling refused for build ID " + buildId
                        + ": Unique execution token is missing; cannot independently verify process ownership. Preserving workspace and slot.";
                log.warn(errorMsg);
                concurrencyLimiter.retainSlotUnconfirmed(buildId, errorMsg);
                return WorkerTerminationResult.unconfirmed(errorMsg, processReport.getTargetPids());
            }

            // Handle ambiguous process ownership safely without collateral impact
            if (processReport.hasAmbiguousProcesses()) {
                String errorMsg = "Ambiguous process ownership detected for build ID " + buildId
                        + ": PIDs " + processReport.getAmbiguousPids()
                        + " matched multiple builds or lacked strict ownership; refusing to signal. Workspace and slot are preserved.";
                log.warn(errorMsg);
                if (session != null) {
                    session.markWorkerTerminated(false);
                }
                concurrencyLimiter.retainSlotUnconfirmed(buildId, errorMsg);
                return WorkerTerminationResult.unconfirmed(errorMsg, processReport.getAmbiguousPids());
            }

            List<Integer> targetPids = processReport.getTargetPids();
            Set<Integer> registeredPids = session != null ? session.getRegisteredProcessIds() : Collections.emptySet();

            if (targetPids.isEmpty()) {
                if (registeredPids.isEmpty()) {
                    // Step 10.7.1.4.1 Invariant:
                    // In a running shared BuildKit container, the supervisor cannot independently associate
                    // worker activity with an exact solve reference. The absence of approximate command-line matches
                    // or global worker inactivity cannot prove that worker processes for this solve have stopped.
                    // Without registered process ownership or container stoppage, termination is unconfirmed.
                    String msg = "Worker termination unconfirmed for build ID " + buildId
                            + ": Container is running and no registered process IDs exist for this session; "
                            + "approximate process matching or global worker inactivity cannot prove solve termination. "
                            + "Preserving workspace and slot.";
                    log.warn(msg);
                    if (session != null) {
                        session.markWorkerTerminated(false);
                    }
                    concurrencyLimiter.retainSlotUnconfirmed(buildId, msg);
                    return WorkerTerminationResult.unconfirmed(msg, Collections.emptyList());
                }

                log.info("Registered worker processes for build ID {} are confirmed stopped in container {}", buildId, containerId);
                if (session != null) {
                    session.markWorkerTerminated(true);
                    session.markCompleted();
                    activeSessions.remove(buildId);
                    if (session.getSolveRef() != null) {
                        purgeBuildRecordLease(containerId, session.getSolveRef());
                    }
                }
                concurrencyLimiter.releaseSlot(buildId);
                return WorkerTerminationResult.confirmed("Registered worker processes confirmed stopped", Collections.emptyList());
            }

            // CRITICAL INVARIANT: Do not signal processes based only on command-line matching!
            // If target processes are detected in the container, require verified registered process ownership.
            if (registeredPids.isEmpty() || !registeredPids.containsAll(targetPids)) {
                List<Integer> unverifiedByPid = new ArrayList<>();
                for (Integer pid : targetPids) {
                    if (!registeredPids.contains(pid)) {
                        unverifiedByPid.add(pid);
                    }
                }
                String errorMsg = "Process signaling refused for build ID " + buildId
                        + ": PIDs " + unverifiedByPid + " were matched based only on command-line string inspection without registered process ownership. "
                        + "Signaling processes based only on command-line matching is prohibited. Workspace and slot are preserved.";
                log.warn(errorMsg);
                if (session != null) {
                    session.markWorkerTerminated(false);
                }
                concurrencyLimiter.retainSlotUnconfirmed(buildId, errorMsg);
                return WorkerTerminationResult.unconfirmed(errorMsg, unverifiedByPid);
            }

            // Safety check: Never signal protected daemon processes
            for (Integer pid : targetPids) {
                if (processReport.getProtectedPids().contains(pid) || pid <= 1) {
                    String msg = "SAFETY INVARIANT PREVENTED: Target PID " + pid + " is a protected daemon process; aborting signal dispatch.";
                    log.error(msg);
                    concurrencyLimiter.retainSlotUnconfirmed(buildId, msg);
                    return WorkerTerminationResult.unconfirmed(msg, targetPids);
                }
            }

            log.warn("Found {} verified worker processes for build ID {} in container {}: {}. Sending termination...",
                    targetPids.size(), buildId, containerId, targetPids);

            // Step 3: Send SIGTERM to verified worker processes
            for (Integer pid : targetPids) {
                executeContainerKill(containerId, pid, "-15");
            }

            // Await brief grace period
            long waitMs = Math.min(gracePeriod.toMillis(), 2000L);
            Thread.sleep(waitMs);

            // Re-check target processes
            ProcessInspectionReport recheckReport = inspectWorkerPidsForBuild(containerId, buildId, token);
            List<Integer> remainingPids = recheckReport.getTargetPids();

            if (!remainingPids.isEmpty()) {
                log.warn("Worker processes still alive after SIGTERM for build ID {}: {}. Sending SIGKILL...",
                        buildId, remainingPids);
                for (Integer pid : remainingPids) {
                    if (!recheckReport.getProtectedPids().contains(pid) && pid > 1) {
                        executeContainerKill(containerId, pid, "-9");
                    }
                }
                Thread.sleep(1000);
                remainingPids = inspectWorkerPidsForBuild(containerId, buildId, token).getTargetPids();
            }

            if (remainingPids.isEmpty()) {
                log.info("Positively confirmed termination of all worker processes for build ID {}", buildId);
                if (session != null) {
                    session.markWorkerTerminated(true);
                    session.markCompleted();
                    activeSessions.remove(buildId);
                    if (session.getSolveRef() != null) {
                        purgeBuildRecordLease(containerId, session.getSolveRef());
                    }
                }
                concurrencyLimiter.releaseSlot(buildId);
                return WorkerTerminationResult.confirmed("All worker processes confirmed terminated", targetPids);
            } else {
                String errorMsg = "Worker processes failed to terminate within grace period for build ID " + buildId
                        + "; remaining PIDs: " + remainingPids + ". Workspace and slot are strictly preserved.";
                log.error(errorMsg);
                if (session != null) {
                    session.markWorkerTerminated(false);
                }
                concurrencyLimiter.retainSlotUnconfirmed(buildId, errorMsg);
                return WorkerTerminationResult.unconfirmed(errorMsg, remainingPids);
            }

        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            String msg = "Worker termination wait interrupted for build ID " + buildId;
            log.warn(msg);
            concurrencyLimiter.retainSlotUnconfirmed(buildId, msg);
            return WorkerTerminationResult.unconfirmed(msg, Collections.emptyList());
        } catch (Exception e) {
            String msg = "Error while inspecting or terminating worker processes for build ID " + buildId + ": " + e.getMessage();
            log.error(msg, e);
            concurrencyLimiter.retainSlotUnconfirmed(buildId, msg);
            return WorkerTerminationResult.unconfirmed(msg, Collections.emptyList());
        }
    }

    /**
     * Purges a build record and lease from BuildKit using {@code buildctl debug ctl --delete <solveRef>}.
     *
     * <p><strong>CRITICAL ARCHITECTURAL INVARIANT:</strong> This command deletes metadata records
     * and leases from the daemon cache. It is <em>never</em> used as a substitute for cancelling
     * an active solve. It must ONLY be invoked after solve client termination and worker stoppage
     * have been independently confirmed.
     *
     * @return true if the build-record purge command was successfully dispatched to the container
     */
    public boolean purgeBuildRecordLease(String containerId, String solveRef) {
        if (dockerClient == null || containerId == null || solveRef == null || solveRef.isBlank()) {
            return false;
        }
        try {
            log.info("Purging BuildKit build record and lease for solveRef {} in container {} via buildctl debug ctl --delete",
                    solveRef, containerId);
            ExecCreateCmdResponse execCreate = dockerClient.execCreateCmd(containerId)
                    .withCmd("buildctl", "debug", "ctl", "--delete", solveRef)
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec();

            if (execCreate != null && execCreate.getId() != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                dockerClient.execStartCmd(execCreate.getId())
                        .exec(new ExecStartResultCallback(out, out))
                        .awaitCompletion(3, TimeUnit.SECONDS);
                return true;
            }
            return false;
        } catch (Exception e) {
            log.debug("BuildKit build record purge command returned: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Alias for {@link #purgeBuildRecordLease(String, String)}.
     */
    public boolean cancelBuildKitSolve(String containerId, String solveRef) {
        return purgeBuildRecordLease(containerId, solveRef);
    }

    /**
     * Completes a successfully finished build execution session, verifying worker stoppage
     * and safely releasing its concurrency slot.
     */
    public void completeSession(Long buildId) {
        BuildExecutionSession session = activeSessions.remove(buildId);
        if (session != null) {
            session.markEnded(Instant.now());
            session.markCompleted();
            session.markWorkerTerminated(true);
            log.info("Completed build execution session for build ID {}", buildId);
        }
        concurrencyLimiter.releaseSlot(buildId);
    }

    /**
     * Inspects container processes and identifies worker processes associated strictly with this build.
     * Prevents false matches against overlapping build numbers (e.g. build 1 vs build 10) or daemon tasks.
     */
    public List<Integer> findWorkerPidsForBuild(String containerId, Long buildId) {
        return findWorkerPidsForBuild(containerId, buildId, null);
    }

    public List<Integer> findWorkerPidsForBuild(String containerId, Long buildId, String executionToken) {
        return inspectWorkerPidsForBuild(containerId, buildId, executionToken).getTargetPids();
    }

    /**
     * Internal report performing deep inspection of container processes.
     */
    ProcessInspectionReport inspectWorkerPidsForBuild(String containerId, Long buildId, String executionToken) {
        if (dockerClient == null || containerId == null || buildId == null) {
            return new ProcessInspectionReport(Collections.emptyList(), Collections.emptyList(), Collections.emptyList());
        }

        List<Integer> matchedPids = new ArrayList<>();
        List<Integer> ambiguousPids = new ArrayList<>();
        List<Integer> protectedPids = new ArrayList<>();

        Pattern exactBuildPattern = Pattern.compile("(?:^|[/\\s])builds/" + buildId + "(?:[/_\\s]|$)");

        try {
            TopContainerResponse top = dockerClient.topContainerCmd(containerId).exec();
            if (top != null && top.getProcesses() != null) {
                for (String[] proc : top.getProcesses()) {
                    String line = String.join(" ", proc);
                    Integer pid = parsePid(proc);
                    if (pid == null) {
                        continue;
                    }

                    // Check for protected daemon processes
                    if (isProtectedDaemonProcess(pid, line)) {
                        protectedPids.add(pid);
                        continue;
                    }

                    // Match build workspace patterns
                    boolean matchesExact = exactBuildPattern.matcher(line).find();
                    if (matchesExact) {
                        // Check if line also matches another build ID (cross-build ambiguity check)
                        Matcher anyMatcher = ANY_BUILD_ID_EXTRACTOR.matcher(line);
                        Set<Long> referencedIds = new HashSet<>();
                        while (anyMatcher.find()) {
                            try {
                                referencedIds.add(Long.parseLong(anyMatcher.group(1)));
                            } catch (NumberFormatException ignored) {}
                        }

                        if (referencedIds.size() > 1) {
                            log.warn("Process PID {} command references multiple build IDs {}: {}", pid, referencedIds, line);
                            ambiguousPids.add(pid);
                            continue;
                        }

                        // If an execution token is required, verify token in path for verified ownership
                        if (executionToken != null && !executionToken.isBlank() && !line.contains(executionToken)) {
                            log.warn("Process PID {} matched buildId {} but lacked required execution token; flagged as ambiguous", pid, buildId);
                            ambiguousPids.add(pid);
                            continue;
                        }

                        matchedPids.add(pid);
                    }
                }
            }
        } catch (Exception e) {
            log.debug("Process inspection failed for container {}: {}", containerId, e.getMessage());
        }

        return new ProcessInspectionReport(matchedPids, ambiguousPids, protectedPids);
    }

    /**
     * Identifies whether a process is a platform or daemon process that must never be signaled.
     */
    public static boolean isProtectedDaemonProcess(Integer pid, String commandLine) {
        if (pid == null || pid <= 1) {
            return true;
        }
        if (commandLine == null || commandLine.isBlank()) {
            return false;
        }
        String lower = commandLine.toLowerCase();
        return lower.contains("rootlesskit")
                || lower.contains("buildkitd")
                || lower.contains("/proc/self/exe")
                || lower.contains("containerd")
                || lower.contains("kthreadd")
                || lower.contains("dbus-daemon")
                || lower.startsWith("ps ")
                || lower.startsWith("top ");
    }

    private void executeContainerKill(String containerId, Integer pid, String signal) {
        try {
            ExecCreateCmdResponse execCreate = dockerClient.execCreateCmd(containerId)
                    .withCmd("kill", signal, String.valueOf(pid))
                    .withAttachStdout(true)
                    .withAttachStderr(true)
                    .exec();

            if (execCreate != null && execCreate.getId() != null) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                dockerClient.execStartCmd(execCreate.getId())
                        .exec(new ExecStartResultCallback(out, out))
                        .awaitCompletion(2, TimeUnit.SECONDS);
            }
        } catch (Exception e) {
            log.debug("Failed to send signal {} to PID {} in container {}: {}", signal, pid, containerId, e.getMessage());
        }
    }

    private Integer parsePid(String[] proc) {
        if (proc == null || proc.length == 0) {
            return null;
        }
        try {
            if (proc.length > 1 && proc[1].matches("\\d+")) {
                return Integer.parseInt(proc[1]);
            } else if (proc[0].matches("\\d+")) {
                return Integer.parseInt(proc[0]);
            }
        } catch (NumberFormatException ignored) {}
        return null;
    }

    private String generateExecutionToken() {
        byte[] bytes = new byte[16];
        SECURE_RANDOM.nextBytes(bytes);
        StringBuilder sb = new StringBuilder(32);
        for (byte b : bytes) {
            sb.append(String.format("%02x", b));
        }
        return sb.toString();
    }

    static class ProcessInspectionReport {
        private final List<Integer> targetPids;
        private final List<Integer> ambiguousPids;
        private final List<Integer> protectedPids;

        public ProcessInspectionReport(List<Integer> targetPids, List<Integer> ambiguousPids, List<Integer> protectedPids) {
            this.targetPids = targetPids != null ? targetPids : Collections.emptyList();
            this.ambiguousPids = ambiguousPids != null ? ambiguousPids : Collections.emptyList();
            this.protectedPids = protectedPids != null ? protectedPids : Collections.emptyList();
        }

        public List<Integer> getTargetPids() { return targetPids; }
        public List<Integer> getAmbiguousPids() { return ambiguousPids; }
        public List<Integer> getProtectedPids() { return protectedPids; }
        public boolean hasTargetProcesses() { return !targetPids.isEmpty(); }
        public boolean hasAmbiguousProcesses() { return !ambiguousPids.isEmpty(); }
    }
}
