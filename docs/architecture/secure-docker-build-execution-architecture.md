# Secure Docker Build Execution Architecture

## 1. Executive Summary & Threat Model

In a multi-tenant CI/CD platform, executing Docker builds from user-linked repositories introduces critical security risks:
- **Untrusted Source Code**: Repository source code, build scripts, and Dockerfiles are completely untrusted.
- **Malicious Dockerfile Directives**: Commands like `RUN`, `ADD`, `COPY`, and build context mounts may attempt container escapes, denial-of-service, or lateral movement.
- **Host Compromise via Socket Sharing**: Mounting the host Docker socket (`/var/run/docker.sock` or Windows named pipe `npipe:////./pipe/docker_engine`) gives root-equivalent privileges on the host, allowing malicious builds to manipulate or destroy the platform daemon and inspect other tenants' containers.
- **Privileged Container Escapes**: Running builders with `--privileged` enables access to host devices, kernel capabilities (`CAP_SYS_ADMIN`), and cgroups, compromising host isolation.
- **Cross-Tenant Contamination**: Without strict workspace and namespace isolation, one build could access another build's source code, cache, or output images.

To eliminate these attack vectors, the platform adopts an **Unprivileged, Rootless BuildKit Architecture** with strict workspace boundaries, deterministic image naming, and hardware resource constraints.

---

## 2. Core Isolation Boundaries

```
+-------------------------------------------------------------------------+
|                        Platform Backend (Spring Boot)                   |
|  - Authenticates user and repository ownership                          |
|  - Generates deterministic image names: cicd-u{userId}-r{repoId}:{tag}   |
|  - Validates DockerBuildRequest against immutable Build record          |
+------------------------------------+------------------------------------+
                                     |
                                     | Dispatches BuildRequest
                                     v
+-------------------------------------------------------------------------+
|                  Isolated Builder Host / Execution Boundary             |
|                                                                         |
|  [ HOST DOCKER SOCKET IS NEVER MOUNTED (No /var/run/docker.sock) ]       |
|  [ PRIVILEGED MODE IS STRICTLY DISABLED (No --privileged, non-root) ]   |
|                                                                         |
|  +-------------------------------------------------------------------+  |
|  |                 Rootless BuildKit Container / Process             |  |
|  |  - Runs as unprivileged user (UID 1000 / subuid mapping)          |  |
|  |  - Isolated user namespace (no host root permissions)             |  |
|  |  - Controlled network egress (HTTP/HTTPS only; no internal DB/CI) |  |
|  |  - Resource limits: CPU (max 2.0), Memory (max 2 GB), Disk (10 GB)|  |
|  +---------------------------------+---------------------------------+  |
|                                    |                                    |
|                                    v Reads source from isolated tree    |
|  +-------------------------------------------------------------------+  |
|  |                    Ephemeral Build Workspace                      |  |
|  |  target/workspaces/users/{userId}/repos/{repoId}/builds/{buildId}/ |  |
|  |  - Strict path traversal prevention (no ../ escape)               |  |
|  |  - Wiped automatically on completion, failure, or timeout         |  |
|  +-------------------------------------------------------------------+  |
+-------------------------------------------------------------------------+
```

### Key Security Invariants:
1. **Zero Host Socket Mounting**: Under no circumstance is `/var/run/docker.sock` or `npipe:////./pipe/docker_engine` mounted into user containers or builder environments.
2. **Unprivileged Rootless Execution**: Build execution relies on Rootless BuildKit (`moby/buildkit:rootless`), running in an unprivileged user namespace where root inside the container maps to an unprivileged UID on the host.
3. **Workspace Isolation**: Workspaces are partitioned by user ID, repository ID, and build ID. Path traversal attacks (`..`, absolute paths) are rejected at the service layer.
4. **Deterministic Image Naming**: The platform generates image tags based on verified tenant identifiers (`cicd-u{userId}-r{repoId}:b{buildNumber}-{shortSha}`). Users cannot override the namespace to overwrite another tenant's image.
5. **Enforced Resource Constraints**: Every build is constrained by CPU, memory, disk, and execution timeout quotas, with bounded concurrency.
6. **Network Egress Control**: Builder network access is restricted to external dependency downloads, preventing lateral movement to internal infrastructure (MySQL, Jenkins, host loopback).
7. **Automated Lifecycle Cleanup**: Ephemeral build workspaces and build caches are purged immediately upon success, failure, timeout, or cancellation.

---

## 3. Resource Quotas & Limits

| Resource | Default Quota | Enforcement Mechanism |
| :--- | :--- | :--- |
| **CPU Limit** | 2.0 Cores | cgroups v2 / container CPU quota (`--cpus 2.0`) |
| **Memory Limit** | 2048 MB (2 GB) | cgroups v2 memory limit with OOM-killer protection |
| **Disk Storage** | 10240 MB (10 GB) | Dedicated build workspace disk quota / ephemeral volume |
| **Execution Timeout** | 900 seconds (15 min) | Managed worker execution timer; kills build upon expiration |
| **Concurrency** | 3 concurrent builds | Bounded thread pool / worker dispatch queue |

---

## 4. Deterministic Image Namespace Architecture

To prevent tenant image collision or intentional image overwriting:
- **Repository Pattern**: `cicd-u{userId}-r{repoId}` (strictly derived from authenticated user ID and verified repository ID).
- **Tag Pattern**: `b{buildNumber}-{shortCommitSha}` (e.g., `b14-a1b2c3d`).
- **Full Reference**: `cicd-u1-r5:b14-a1b2c3d`.
- **Validation**: Any user build request attempting to target an image repository not matching `cicd-u{authenticatedUserId}-r{repoId}` is immediately rejected.

---

## 5. Architectural Distinction: Validated Configuration vs. Runtime-Enforced Limits

> [!IMPORTANT]
> **Configuration Validation is Not Runtime Isolation**:
> The configuration classes (`DockerBuilderProperties`), immutable models (`DockerResourceLimits`), and build contracts (`DockerBuildRequest`) in Step 10.2 define and validate configuration parameters. **They do not, by themselves, restrict operating system resources or provide OS-level container isolation.**
>
> Configuration validation guarantees that only sane, bounded parameters are admitted to the platform. True isolation must be enforced by the operating system kernel and container runtime when executing builds in Step 10.3+.

### Required Runtime Enforcement Mechanisms for Rootless BuildKit:

1. **CPU Limit Enforcement**:
   - **Step 10.2 Foundation**: Configuration property validation (`cpuLimit` bounded to `[0.1, 32.0]` cores).
   - **Future Runtime Mechanism**: Linux cgroups v2 `cpu.max` (via container runtime flag `--cpus 2.0` or systemd transient unit `CPUQuota=200%`). This throttles CPU cycles at the CFS scheduler level. Java thread bounds alone cannot restrict compiler or container process CPU consumption.

2. **Memory Limit Enforcement**:
   - **Step 10.2 Foundation**: Configuration property validation (`memoryLimitMb` bounded to `[256, 65536]` MB).
   - **Future Runtime Mechanism**: Linux cgroups v2 `memory.max` and `memory.swap.max=0` (via container runtime `--memory=2048m --memory-swap=2048m`). If a build process exceeds this allocation, the Linux kernel OOM killer terminates the builder container immediately, preventing host starvation.

3. **Disk Space Limit Enforcement**:
   - **Step 10.2 Foundation**: Configuration property validation (`diskLimitMb` bounded to `[512, 1048576]` MB).
   - **Future Runtime Mechanism**: Linux project quotas (XFS / ext4 `prjquota`) on the build workspace directory, dedicated tmpfs mounts, or loopback sparse volume mounts (`--storage-opt size=10G`). Java filesystem checks cannot stop runaway build output mid-execution.

4. **Execution Timeout Enforcement**:
   - **Step 10.2 Foundation**: Configuration property validation (`timeoutSeconds` bounded to `[30, 7200]` seconds).
   - **Future Runtime Mechanism**: External supervisor process / Java `CompletableFuture.orTimeout()` / `Process.destroyForcibly()` that issues `SIGTERM` followed by `SIGKILL` to the builder process group / container PID, unlinks the workspace, and marks the build `FAILED_TIMEOUT`.

5. **Network Egress Isolation**:
   - **Step 10.2 Foundation**: Rejection of `"host"` network mode in configuration.
   - **Future Runtime Mechanism**: Dedicated isolated bridge network (`--network cicd-build-net`) with iptables/nftables firewall rules restricting traffic exclusively to external package repositories (npm, maven, pypi, docker hub) while strictly blocking RFC 1918 private IP subnets and localhost services (MySQL port 3306, Jenkins port 8081).

---

## 6. Rootless BuildKit Runtime Architecture (Step 10.3)

### 6.1 Architecture & Trust Boundaries
The platform establishes a dedicated Rootless BuildKit runtime managed by [`BuildKitRuntimeManager`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeManager.java).

- **Cryptographically Pinned Image Allowlist**: Strictly restricted to approved rootless releases pinned to immutable SHA256 digests (`moby/buildkit:v0.18.2-rootless@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`). Mutable tags like `:latest` and third-party unapproved images are rejected.
- **Image Provenance Verification (Step 10.3.2)**: Verified against the official upstream Docker Hub registry index and local repository digests (`RepoDigests`). Marked `VERIFIED`, `UNVERIFIED`, or `MISMATCH`. Runtimes with `UNVERIFIED` or `MISMATCH` provenance are prevented from activating (fail-closed).
- **User Namespace Isolation**: BuildKit executes under UID `1000:1000`. User namespaces map container root to an unprivileged host UID, completely preventing host root escalation.
- **Strict Non-Privileged Execution**: `HostConfig.privileged` is strictly `false`. Containers attempting privileged mode fail verification.
- **Zero Host Socket Mounting**: Host Docker daemon sockets (`/var/run/docker.sock` or Windows named pipe `//./pipe/docker_engine`) are never mounted into the BuildKit container.
- **Network Isolation**: Operates on a dedicated isolated Docker bridge network (`cicd-build-net`) with inter-container communication disabled (`icc=false`). Host networking is rejected.
- **Backend-Only Control**: The BuildKit control endpoint is strictly internal and inaccessible to frontend users. Runtime operations cannot be triggered or overridden by untrusted HTTP clients.
- **Lifecycle & Fault Isolation**: `BuildKitRuntimeManager` manages startup, container verification, health status (`RUNNING`, `OFFLINE`, `DISABLED`, `UNHEALTHY`, `UNVERIFIED`), and graceful shutdown via `@PreDestroy`. Runtime failures do not corrupt Jenkins build records or platform database state.

### 6.2 Container Security Profiles: Seccomp and AppArmor
In previous iterations, some community guides recommended `seccomp=unconfined` and `apparmor=unconfined` for nested rootless containers. A focused security audit revealed:
- **Default Profiles Are Required**: In modern Docker (20.10+ / 24+ / 26+), Docker's default seccomp profile allows unprivileged user namespaces (`unshare(CLONE_NEWUSER)`) while filtering out hundreds of hazardous kernel system calls (`ptrace`, `bpf`, `sys_rawio`, `reboot`, etc.).
- **Unconfined Profiles Are Strictly Rejected**: Setting `seccomp=unconfined` or `apparmor=unconfined` removes system call filters and kernel path protections. The platform defaults to `seccomp=default` and `apparmor=default`, and `verifyContainerSecurity()` explicitly rejects any running container configured with unconfined security options unless `allowUnconfinedSecurity` is explicitly enabled with documented architectural justification.

### 6.3 Network Isolation: Enforced vs. Pending Egress Protections
A standard Docker bridge network (`cicd-build-net`) alone does not guarantee full network isolation. The platform clearly delineates active protections from pending host-level firewall enforcement:

1. **Active Enforced Protections**:
   - `Host networking` is strictly forbidden and rejected (`networkMode != "host"`).
   - Containers are isolated on a dedicated bridge network (`cicd-build-net`), preventing exposure on the default Docker bridge where other application containers might run.
   - Inter-container communication on the bridge is disabled (`com.docker.network.bridge.enable_icc=false`), preventing concurrent builder containers from probing or attacking each other.
2. **Pending Host-Level Egress Enforcement (Documented Limitations)**:
   - *Internal Services Access (MySQL port 3306, Jenkins port 8081)*: By default, Docker bridge networks route through the host gateway (e.g. `192.168.65.1` on Docker Desktop or `172.18.0.1` on Linux). If services are bound to `0.0.0.0` or forwarded by userland-proxy, bridge containers could theoretically reach them without host firewall rules.
   - *Cloud Metadata Access (`169.254.169.254`)*: In cloud deployments (AWS/GCP/Azure), bridge networks can reach link-local metadata endpoints unless iptables/nftables drops packets destined for `169.254.169.254`.
   - *Required Production Mitigation*: Host-level iptables/nftables firewall rules or eBPF network policies must be applied on production nodes to block builder egress to RFC 1918 private subnets (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`) and `169.254.169.254/32`.

### 6.4 Immutable Image Pinning with Cryptographic SHA256 Digests (Step 10.3.2)
Image tags like `:v0.18.2-rootless` are mutable references that can be modified or spoofed in upstream registries. The platform enforces content-addressable immutability:
- **Registry Verification**: The official `moby/buildkit:v0.18.2-rootless` multi-arch image index was queried and verified directly against the upstream Docker Hub Registry v2 API:
  - Canonical Index Digest: `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`
  - Linux `amd64` Manifest: `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a`
  - Linux `arm64` Manifest: `sha256:db7af72d1236f8b995cad4d0e5089327bbe349cccf42bb5de0b2f1e3a30106ff`
- **Approved Digest Map**: All approved image tags are mapped to exact verified SHA256 digests in `APPROVED_IMAGE_DIGESTS` and `APPROVED_PLATFORM_DIGESTS`.
- **Reference Immutability**: `BuildKitProperties.getPinnedFullImage()` constructs immutable image references formatted as `image@sha256:...`.
- **Fail-Closed Image Provenance**: `BuildKitRuntimeManager.verifyImageProvenance()` inspects local daemon `RepoDigests`. If provenance cannot be verified against the approved registry digest, the image is marked `UNVERIFIED` and runtime activation is strictly blocked. If digests differ, it is marked `MISMATCH` and raises a `SecurityException`.

### 6.5 Runtime Rootless Execution Evidence (Step 10.3.2)
Static configuration checks (`user: 1000:1000`, `privileged=false`, `usernsMode != host`) alone are insufficient to guarantee rootless execution. `BuildKitRuntimeManager` inspects four distinct layers of reliable runtime evidence:
1. **RootlessKit Supervisor Active**:
   - Inspects container configuration (`entrypoint`, `cmd`, and environment variable `ROOTLESSKIT_STATE_DIR=/run/user/1000/rootlesskit-buildkitd` or `ROOTLESSKIT_PARENT_EUID=1000`).
   - If container is running, queries process execution table via Docker `topContainerCmd` to verify `rootlesskit` is running as supervisor.
2. **Unprivileged User Namespace**:
   - Enforces non-root user (rejects UID `0` and `root`; enforces UID `1000:1000`).
   - Ensures container does not operate in host user namespace (`usernsMode != "host"`).
   - Rejects privileged mode (`privileged == false`).
   - Rejects dangerous kernel capabilities (`SYS_ADMIN`, `ALL`).
3. **BuildKit Worker Rootless Mode**:
   - Verifies BuildKit daemon (`buildkitd`) executes as a child under the RootlessKit supervisor.
   - Requires verified `-rootless` image variant.
4. **Zero Host Control Endpoints**:
   - Verifies zero bind mounts or volume mounts referencing Docker daemon sockets (`docker.sock`, `docker_engine`, `//./pipe/`).
   - Inspects environment variables to ensure `DOCKER_HOST` is not pointing to host Docker sockets or control endpoints.

If any layer of runtime evidence is missing or fails verification, the runtime fails closed: activation is rejected and status is marked `UNHEALTHY` or `UNVERIFIED`.

### 6.6 Host Platform Comparison: Windows Docker Desktop vs. Linux Production

| Dimension | Windows Docker Desktop (Local Dev) | Linux Host (Production) |
| :--- | :--- | :--- |
| **Execution Environment** | WSL2 Linux VM hosting Docker Engine | Native Linux Docker Engine / containerd |
| **Daemon Endpoint** | Named pipe (`//./pipe/dockerDesktopLinuxEngine`) | Unix socket (`unix:///var/run/docker.sock`) or mTLS TCP |
| **Host Socket Protection** | Windows named pipes are never mounted into containers | `/var/run/docker.sock` is never mounted into containers |
| **User Namespaces** | Supported inside the WSL2 Linux guest VM | Native Linux user namespaces (`/etc/subuid`, `/etc/subgid`) |
| **CPU / Memory Quota** | Managed via WSL2 cgroups and container `--cpus`/`--memory` | Native Linux cgroups v2 (`cpu.max`, `memory.max`) |
| **Disk Storage** | Ephemeral workspace directory on host filesystem | Linux project quotas (`prjquota` on XFS / ext4) |
| **Network Egress** | Docker bridge network (`cicd-build-net`, `icc=false`) | Bridge network with iptables / nftables egress filtering |
| **Daemon Availability** | Daemon may be offline during dev; graceful degradation (`OFFLINE`) | Managed systemd service with automated supervision |

---

## 7. Layered Rootless Execution Evidence Framework (Step 10.3.4 Audit)

To eliminate false confidence from superficial configuration checks, the platform implements a four-layer verification framework in [`BuildKitRuntimeManager`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeManager.java):

```
+-----------------------------------------------------------------------------------+
| Layer 1: Configuration Evidence                                                   |
| - Container user != 0 (UID 1000:1000)                                             |
| - privileged == false                                                             |
| - usernsMode != host                                                              |
| - Zero Docker socket mounts or DOCKER_HOST injection                              |
| - capAdd excludes SYS_ADMIN / ALL                                                 |
| Limitation: Proves intent, NOT live kernel execution state                        |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
| Layer 2: Runtime Process & Kernel Namespace Evidence                              |
| - Process Ancestry: walks PPID tree verifying rootlesskit is ancestor of buildkitd |
|   (supports docker-init -> rootlesskit -> child -> buildkitd layouts)             |
| - Multi-Range UID/GID Mapping: parses complete /proc/<pid>/uid_map via            |
|   IdMappingTable; confirms inside 0 maps to outside UID >= 1000                   |
| - Fail-Closed: rejects host root (0 0) and missing/malformed ranges               |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
| Layer 3: Worker Diagnostic & Correlation Evidence                                 |
| - Queries buildctl debug workers for worker availability and snapshotter          |
| - Correlation Invariant: 'executor: oci' is used by both root & rootless BuildKit |
| - Worker evidence fails closed unless correlated with Layer 2 user namespace      |
+-----------------------------------------+-----------------------------------------+
                                          |
                                          v
+-----------------------------------------------------------------------------------+
| Layer 4: Live Security Verification Status                                        |
| - When Docker daemon is unreachable: reports OFFLINE / UNVERIFIED                 |
| - Fail-Closed Activation: runtime activation blocked unless provenance is         |
|   VERIFIED and all runtime layers succeed                                         |
+-----------------------------------------------------------------------------------+
```

### 7.1 Layer 1: Configuration Evidence
Evaluates static declarations in `HostConfig` and `ContainerConfig`.
- Checks: `user != "0"` (configured as UID `1000:1000`), `privileged == false`, `usernsMode != "host"`, zero host Docker socket bind mounts or volume mounts, and `capAdd` excludes dangerous capabilities (`SYS_ADMIN`, `ALL`).
- *Architectural Limitation*: Configuration flags only define container launch parameters; they do not prove that the underlying host kernel actually created an unprivileged user namespace or spawned the expected processes.

### 7.2 Layer 2: Runtime Process & Kernel Namespace Evidence
Evaluates active running processes via `topContainerCmd` and Linux kernel procfs files (`/proc/<pid>/uid_map` and `/proc/<pid>/gid_map`).
- **Process Hierarchy & Ancestry**: Walks parent process IDs (`PPID`) up the process tree. Verifies that `buildkitd` is a descendant of `rootlesskit`, correctly supporting intermediate processes (e.g. `docker-init` -> `rootlesskit` -> `proxy` -> `buildkitd`) without assuming `rootlesskit` is PID 1 or `buildkitd` is its direct child. Fails closed if ancestry cannot be proven.
- **Kernel Multi-Range Mapping Table**: Uses [`IdMappingTable`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/IdMappingTable.java) to parse and validate all lines/ranges in `/proc/<buildkitdPid>/uid_map`. Ensures inside UID 0 maps to an unprivileged outside UID (UID >= 1000) and that no mapping translates to host root UID 0 (`0 0`). Rejects malformed, negative, or overlapping invalid ranges. Probes the actual daemon process PID, not a separate ephemeral exec process.

### 7.3 Layer 3: Worker Diagnostic & Correlation Evidence
Evaluates BuildKit internal worker state via `buildctl debug workers`.
- Queries worker availability, worker ID, platforms, and snapshotter (`overlayfs`).
- **Strict Correlation Invariant**: Recognizes that `org.mobyproject.buildkit.worker.executor: oci` is shared by both root and rootless BuildKit daemon distributions. Therefore, `parseWorkerOutput` confirms worker availability, but worker evidence strictly fails closed (`isCorrelatedWithUserNamespace == false`, `isFullyVerified == false`) unless correlated directly with Layer 2 verified daemon process user namespace and RootlessKit ancestry.

### 7.4 Layer 4: Live Security Verification Status
- Documents the live platform runtime state: when the host Docker Engine or Docker Desktop daemon is stopped or unreachable, the platform reports `OFFLINE` or `UNVERIFIED`.
- **Fail-Closed Guarantee**: BuildKit runtime activation is strictly blocked when image provenance is `UNVERIFIED` or `MISMATCH`, or when runtime process/worker evidence cannot be proven. User-controlled Docker builds remain disabled until all verification criteria are satisfied.

### 7.5 Live Verification Audit Results (Step 10.4.1)

Live verification was executed directly on Windows 11 with Docker Desktop 4.44.3 and WSL2 Linux kernel 6.6.87.2:

1. **Preflight Environment & Network Findings**:
   - Host Engine: Docker Desktop 4.44.3 / Docker Engine 28.3.2 (API 1.51, linux/amd64).
   - WSL2 Kernel: `6.6.87.2-microsoft-standard-WSL2`.
   - **`DOCKER_INSECURE_NO_IPTABLES_RAW` Analysis**:
     During `docker info` inspection, the daemon reported:
     `WARNING: DOCKER_INSECURE_NO_IPTABLES_RAW is set`.
     *Security Implication*: In WSL2 virtualized network stacks, Docker disables the iptables `raw` table because the virtualized network interface or kernel lacks support for raw table chains (`PREROUTING`/`OUTPUT`). Consequently, connection tracking bypass (`NOTRACK`) and deep packet filtering cannot be enforced by Docker's built-in bridge driver. This confirms that the platform cannot rely solely on Docker bridge firewall rules for lateral isolation, reinforcing the architectural requirement that host-level network filters or egress proxies must isolate build containers from internal services (MySQL, Jenkins).
   - **Seccomp Profile Requirement for Nested RootlessKit on WSL2**:
     Under Docker Desktop's default seccomp profile, RootlessKit fails during container startup with:
     `[rootlesskit:parent] error: failed to start the child: fork/exec /proc/self/exe: operation not permitted`.
     This occurs because Docker's default seccomp filter blocks nested unprivileged user namespace creation (`unshare(CLONE_NEWUSER)`) inside non-root containers (`user: 1000:1000`). As documented in the official BuildKit specification, running RootlessKit in Docker requires `seccomp=unconfined` (or a dedicated custom profile permitting `CLONE_NEWUSER`). This exception was explicitly audited and activated via `allowUnconfinedSecurity=true`.

2. **Live Evidence Captured from Spring Boot `BuildKitRuntimeManager`**:
   - **Image Provenance**: `VERIFIED`. Digest-qualified image `moby/buildkit:v0.18.2-rootless@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`.
     - Platform Manifest: `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a` (`linux/amd64`).
   - **Container Security Configuration**:
     - `Privileged`: `false`.
     - `User`: `1000:1000`.
     - `UsernsMode`: `""` (private / non-host).
     - `Binds` / `Mounts`: Zero host Docker sockets (`/var/run/docker.sock` or `//./pipe/docker_engine`).
     - `Network`: Isolated bridge `cicd-build-net` with `com.docker.network.bridge.enable_icc=false`.
   - **Kernel UID/GID Mapping Evidence**:
     Probed actual `buildkitd` daemon process (/proc/<pid>/uid_map and gid_map):
     ```text
     0       1000          1
     1     100000      65536
     ```
     - Range 1: Inside root (UID 0) maps to unprivileged host UID 1000.
     - Range 2: Inside UIDs 1..65536 map to unprivileged subordinate range 100000..165535.
     - Maps to Host Root (UID 0): `false`.
   - **Process Ancestry Evidence**:
     - `rootlesskit` is verified as an active supervisor ancestor of `buildkitd`.
     - Process layout: `rootlesskit (PID 1)` $\rightarrow$ `/proc/self/exe (PID 13)` $\rightarrow$ `buildkitd (PID 33)`.
   - **Worker Diagnostic Evidence**:
     - Output queried via `buildctl --addr unix:///run/user/1000/buildkit/buildkitd.sock debug workers -v`.
     - `workerId`: `17dqj6wp5r89zp9oscbubyhat`.
     - `executor`: `oci`.
     - `snapshotter`: `overlayfs`.
     - `platforms`: `[linux/amd64, linux/amd64/v2, linux/amd64/v3, linux/arm64, linux/riscv64, linux/ppc64le, linux/s390x, linux/386, linux/arm/v7, linux/arm/v6]`.
     - `correlatedWithUserNamespace`: `true`.
   - **Graceful Shutdown**:
     - `runtimeManager.stopRuntime()` issued graceful container shutdown.
     - Container transitioned to `Exited (1)` and was unlinked; platform status returned to `OFFLINE`.








---

## 8. Final Live BuildKit Runtime Evidence Audit (Step 10.4.2 & Step 10.4.3)

### 8.1 Disaggregated Image Identity Architecture
To prevent confusion between OCI multi-architecture index hashes, platform manifest hashes, container references, and local engine configuration IDs, the platform independently validates and reports six distinct identifiers:

| # | Image Identifier Dimension | Inspection Field | Live Verified Value | Description |
|---|---|---|---|---|
| 1 | **Registry Index Digest** | Upstream Manifest Index | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | Cryptographic SHA-256 digest of upstream OCI multi-architecture Image Index JSON. |
| 2 | **Platform Manifest Digest** | Descriptor Digest | `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a` | Cryptographic SHA-256 digest of the selected `linux/amd64` platform manifest. |
| 3 | **Local Image Configuration ID** | `docker image inspect .Id` | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | Local storage engine identifier. Under Docker Desktop's containerd image store (`io.containerd.snapshotter.v1`), containerd indexes the image by index digest. Under legacy graphdrivers, this is the image config JSON hash. |
| 4 | **Repository Digests** | `docker image inspect .RepoDigests` | `[moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593]` | Upstream repository references pinned locally in Docker image cache. |
| 5 | **Container Image Reference** | `docker inspect .Config.Image` | `moby/buildkit:v0.18.2-rootless@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | The immutable digest-qualified image reference requested at container creation time. |
| 6 | **Container Image ID** | `docker inspect .Image` | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | The runtime image ID recorded on the running container by the Docker engine. |

> [!IMPORTANT]
> **Decoupling of Local Image ID and Registry Index Digest**:
> The runtime verification logic and automated test assertions explicitly make **no assumption** that the local image configuration ID (`.Id`) equals the registry index digest. Verification asserts that both are valid non-null SHA-256 hashes and that the container image reference exactly matches the configured pinned image.

### 8.2 Seccomp Security Exception: Root Cause & Strict Scoping
- **Syscall Blocking Root Cause**: Docker Desktop's default seccomp profile filters `clone`, `clone3`, and `unshare` when called with mask `CLONE_NEWUSER` (0x10000000) by non-root processes lacking host `CAP_SYS_ADMIN`. When RootlessKit attempts to create the child user namespace, the kernel returns `EPERM` (`[rootlesskit:parent] error: failed to start the child: fork/exec /proc/self/exe: operation not permitted`).
- **Narrower Profile Feasibility**: Permitting nested unprivileged user namespaces requires adding `unshare` and `clone` with `CLONE_NEWUSER` to Docker's seccomp JSON policy. While technically possible via `--security-opt seccomp=/path/to/profile.json`, injecting a custom profile file in Docker Desktop requires provisioning host files inside the WSL2 Linux guest VM, creating brittle host-specific filesystem dependencies.
- **Strict Exception Scoping Invariant**:
  - The `allowUnconfinedSecurity` setting is strictly scoped to the trusted, server-managed `BuildKitRuntimeManager` infrastructure daemon container (`cicd-buildkit-rootless`).
  - It is **never propagated** to user build execution requests (`DockerBuildRequest`), build jobs, or untrusted Dockerfiles.
  - Privileged container mode remains strictly prohibited (`privileged=false`), even when `allowUnconfinedSecurity=true`.
  - Host Docker sockets (`/var/run/docker.sock` and Windows named pipes) remain strictly prohibited.
  - The container process strictly runs as non-root user `1000:1000`.

### 8.3 Container Shutdown Behavior & Exit Code 1 Investigation
Live container termination was audited to understand why the container reported exit code 1:
- **Container Logs During Shutdown**:
  ```text
  time="2026-11-03T06:32:59Z" level=info msg="stopping server"
  buildkitd: got 1 SIGTERM/SIGINTs, forcing shutdown
  github.com/moby/buildkit/util/appcontext.Context.func1.1
      /src/util/appcontext/appcontext.go:38
  runtime.goexit
      /usr/local/go/src/runtime/asm_amd64.s:1700
  [rootlesskit:child ] error: command [buildkitd] exited: exit status 1
  [rootlesskit:parent] error: child exited: exit status 1
  ```
- **Finding**:
  1. Docker client issues `SIGTERM` to the container's PID 1 (`rootlesskit`).
  2. `rootlesskit` forwards the signal to `buildkitd`.
  3. In `moby/buildkit:v0.18.2`, `buildkitd`'s main routine intercepts `SIGTERM`, flushes caches, stops the gRPC listener, and terminates its Go runtime context with `exit status 1`.
  4. `rootlesskit` captures the child's exit status 1 and propagates it as the container's exit code (`ExitCode: 1`).
  5. The shutdown completed cleanly in **607 ms** (well below the 10-second timeout).
  6. All child processes (`buildkitd`, `/proc/self/exe`, `rootlesskit`) terminated completely. Zero orphaned processes or containers remained.

### 8.4 User Namespace Identity Scope and Filesystem Isolation Reality

#### 1. What Linux User Namespace Mappings Prove
Live inspection of the active `buildkitd` process verified the following user namespace mappings:
```text
/proc/<buildkitd>/uid_map:
         0       1000          1
         1     100000      65536
```
- **Unprivileged Guest Execution**: Root inside the container (`UID 0`) translates strictly to unprivileged guest account `UID 1000` inside the Docker Desktop WSL2 Linux virtual machine.
- **Kernel Privilege Containment**: Any POSIX capabilities held by root inside the container (e.g. `CAP_SYS_ADMIN`, `CAP_NET_ADMIN`, `CAP_CHOWN`) are strictly bounded to the container's user namespace. They grant zero root capabilities over the WSL2 guest kernel, the host container engine, or other guest processes.
- **Host Root Prevention**: UID 0 outside the container is completely unmapped. Even if a process escapes the container's filesystem chroot, it possesses only the permissions of unprivileged UID 1000 inside the WSL2 Linux guest.

#### 2. What User Namespace Mappings Do NOT Prove (No Universal Filesystem Isolation)
- **Linux DAC vs. Filesystem Boundary**: A user namespace mapping only translates POSIX credentials (`UID`/`GID`) for standard Discretionary Access Control (DAC) evaluations. It does **not** provide universal filesystem isolation on its own.
- **Windows Host Mount Vulnerabilities (9P / drvfs)**: In Docker Desktop on Windows 11, host drives (such as `C:\`) can be mounted into WSL2 via 9P / drvfs (e.g. `/mnt/c/`). If a container mount exposes a host path, file operations against `/mnt/c/` are evaluated against Windows NTFS Access Control Lists (ACLs) using the Windows Security Identifier (SID) of the logged-in Windows user running Docker Desktop—**not** Linux UID 1000. In that scenario, Linux user namespace translations offer no defense against unauthorized host file access or modifications.
- **Strict Architecture Defense**: Complete filesystem isolation is enforced by the **absolute prohibition of host bind mounts**:
  - `HostConfig.binds` is enforced to be empty/null for all build operations.
  - Mounting the Windows Docker Named Pipe (`\\.\pipe\dockerDesktopLinuxEngine`) is strictly blocked.
  - Mounting `/var/run/docker.sock` is strictly blocked.
  - Mounting any host paths (`C:\...`, `/mnt/c/...`) is strictly blocked.
  - All BuildKit cache and runtime state is confined to isolated Docker volumes (`cicd-buildkit-cache`) and internal container layers. Host filesystem containment is therefore guaranteed by architecture rather than relying solely on Linux namespace translation.

---

### 8.5 Independent Registry Manifest and Identity Validation (Step 10.4.4)

#### 1. Raw Inspection Artifacts
- **Image Inspection (`docker image inspect moby/buildkit:v0.18.2-rootless`)**:
  - `.Id`: `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`
  - `.RepoDigests`: `["moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593"]`
  - `.Architecture`: `amd64`, `.Os`: `linux`
  - `.Descriptor.digest`: `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` (Size: 4654 bytes)
- **Container Inspection (`docker inspect cicd-buildkit-rootless`)**:
  - Container `.Id`: `74172601f49b5d064fea11e6b16736fd639a34fee614207f6932b7e0a9e220bb`
  - Container `.Image`: `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`
  - `.Config.Image`: `moby/buildkit:v0.18.2-rootless@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`
  - `.ImageManifestDescriptor.digest`: `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a`
  - `.ImageManifestDescriptor.platform`: `{"architecture": "amd64", "os": "linux"}`

#### 2. Independent Registry Manifest Verification
Cryptographic SHA-256 verification was performed directly against the Docker Hub Registry v2 API:
- **Registry Multi-Architecture Index (`moby/buildkit:v0.18.2-rootless`)**:
  - `Docker-Content-Digest`: `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593`
  - Calculated Payload SHA-256: `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` (Size: 4654 bytes, `application/vnd.oci.image.index.v1+json`)
- **Selected Platform Manifest (`linux/amd64`)**:
  - `Docker-Content-Digest`: `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a`
  - Calculated Payload SHA-256: `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a` (Size: 1791 bytes, `application/vnd.oci.image.manifest.v1+json`)
- **Platform Image Configuration Descriptor**:
  - Config Digest: `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e` (Size: 3387 bytes, `application/vnd.oci.image.config.v1+json`)

#### 3. Root Cause Analysis of Local Image Configuration ID (`.Id`)
1. **The Three OCI Layers**:
   - Layer A (Top-level Index): `sha256:95da4280...`
   - Layer B (Platform Manifest): `sha256:5ce00e2f...`
   - Layer C (Image Configuration Blob): `sha256:9c9b8604...`
2. **Docker Storage Engine Behavior**:
   - In legacy Docker graphdrivers (`overlay2` without containerd image store), the local image ID (`.Id`) is computed strictly as the SHA-256 of Layer C (the Image Configuration JSON).
   - In Docker Engine 28.3.2 with containerd snapshotter / image store integration (`io.containerd.snapshotter.v1`), containerd registers the top-level pulled target (Layer A, the OCI Index) as the image identity in containerd's metadata store.
   - Consequently, Docker's image inspection reports `.Id` equal to the index digest (`sha256:95da4280...`), while tracking the platform manifest descriptor (`sha256:5ce00e2f...`) separately in `.ImageManifestDescriptor`.
3. **Fail-Closed Verification Invariant**:
   - The platform never assumes `.Id == registryIndexDigest` or `.Id == imageConfigDigest`.
   - Each identifier is asserted independently. If an engine or environment cannot resolve the cryptographic relationship between an image handle and the approved registry digests, the status is marked **UNVERIFIED** rather than forcing equality.

---

### 8.6 Docker Image Configuration Digest Verification & Security Scoping (Step 10.4.5)

#### 1. Configuration Blob Cryptographic Verification
Direct retrieval and independent hashing of the platform configuration blob was executed against the Docker Hub Registry v2 API:
- **Verified Platform Manifest Digest**: `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a`
- **Extracted Config Descriptor**:
  - `digest`: `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e`
  - `mediaType`: `application/vnd.oci.image.config.v1+json`
  - `size`: 3,387 bytes
- **Calculated Blob SHA-256 Hash**: `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e`
- **Cryptographic Match**: **Exact Match (100% verified)**.

#### 2. Cross-Identifier Comparison Matrix
The calculated configuration blob hash was compared against all local and remote identity dimensions:

| Dimension | Identifier Value | Match with Config Blob? | Architectural Distinction |
|---|---|---|---|
| **Calculated Config Blob Hash** | `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e` | **Exact** | The leaf OCI Image Configuration JSON blob defining runtime environment and entrypoint. |
| **Docker Image Inspect `.Id`** | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | **Differs** | Local daemon storage key. Under containerd image store, this is the root OCI Index digest. |
| **Container Inspect `.Image`** | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | **Differs** | Container's image handle referencing the local storage key. |
| **Docker Inspect `.RepoDigests`** | `moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | **Differs** | Local image cache pinning referencing the root OCI Index digest. |
| **OCI Index Digest** | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | **Differs** | Top-level multi-architecture index JSON. |
| **Platform Manifest Digest** | `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a` | **Differs** | Intermediate descriptor referencing the config blob and layer diffs. |

#### 3. Verification of Docker 28.3.2 containerd Image-Store Engine
Actual daemon API evidence confirmed the underlying storage architecture:
- `docker info --format 'Driver: {{.Driver}}, Features: {{json .DriverStatus}}'`:
  ```text
  Driver: overlayfs, Features: [["driver-type","io.containerd.snapshotter.v1"]]
  ```
- **Finding**: Docker Desktop 28.3.2 uses `io.containerd.snapshotter.v1`. When an image is pulled by multi-arch index reference, containerd preserves the top-level index artifact as the primary image object. The Docker CLI therefore surfaces the index digest in `.Id` and container `.Image`, rather than exposing the leaf configuration blob hash (`sha256:9c9b...`).
- **Fail-Closed Guarantee**: The platform never conflates these distinct layers and reports any unresolvable relationship as `UNVERIFIED`.

#### 4. Security Profile Exceptions: Root Cause & Non-Inheritance
Live inspection of `cicd-buildkit-rootless` verified two security options:
1. `seccomp=unconfined`:
   - **Root Cause**: Docker's default seccomp profile blocks `CLONE_NEWUSER` for unprivileged containers. Without this exception, RootlessKit fails during startup with `fork/exec /proc/self/exe: operation not permitted`.
2. `apparmor=unconfined`:
   - **Root Cause**: Prevents LSM confinement from blocking unprivileged mounts (`procfs`, `sysfs`, `fuse-overlayfs`) within the RootlessKit supervisor user namespace.
3. **Strict Non-Inheritance Invariant**:
   - **Infrastructure Daemon Boundary**: The `allowUnconfinedSecurity` setting is strictly scoped to the server-managed BuildKit daemon container.
   - **No Workload Inheritance**: User build execution requests ([`DockerBuildRequest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/builder/DockerBuildRequest.java)) do not have parameters for `securityOpt`, `seccomp`, `apparmor`, or `privileged`. Builds execute inside BuildKit's internal unprivileged rootless worker namespace over gRPC. User Dockerfiles cannot influence daemon security profiles, cannot access the host Docker daemon, and cannot mount host filesystems.

---

## 9. Secure Build Network Egress Isolation Foundation (Step 10.5)

### 9.1 Network Architecture Audit & Egress Pathway Analysis
An audit of Docker Desktop WSL2 networking and the Rootless BuildKit daemon container identified all egress paths available to build processes:

```text
Build Step Container (RUN curl/apk)
  │ (Rootless internal namespace)
  ▼
RootlessKit tap0 interface (10.0.2.100)
  │ (slirp4netns / RootlessKit port forwarder)
  ▼
RootlessKit container eth0 (172.23.0.2 on cicd-build-net)
  │
  ├──► Peer Container on cicd-build-net ─────────► [BLOCKED by enable_icc=false]
  │
  └──► Bridge Gateway (172.23.0.1)
         │
         ├──► Docker Host Gateway (192.168.65.254 / host.docker.internal) ──► [POTENTIAL EXPOSURE]
         ├──► RFC1918 Private Subnets (10.0.0.0/8, 172.16.0.0/12, 192.168.0.0/16) ──► [POTENTIAL EXPOSURE]
         ├──► Cloud Metadata Endpoints (169.254.169.254, 100.100.100.200) ──► [POTENTIAL EXPOSURE]
         ├──► Internal Platform Services (Jenkins 8081, MySQL 3306, Backend 8080) ──► [POTENTIAL EXPOSURE]
         └──► Public Registries / Internet (github.com, docker.io) ──► [LEGITIMATE EGRESS]
```

#### Why `enable_icc=false` is Insufficient on Its Own
- **What it does**: Directs Linux iptables in the host bridge network to drop packets where both input and output interfaces are the bridge (`-i br-xxx -o br-xxx -j DROP`). This blocks peer-to-peer traffic between containers attached to `cicd-build-net`.
- **What it does NOT do**: It does **not** filter packets routed out of the bridge via the default gateway (`-i br-xxx -o eth0` or external forwarding). Without secondary packet filtering, containers can freely contact the host machine, cloud metadata services, and internal enterprise LANs.

#### The Warning: `DOCKER_INSECURE_NO_IPTABLES_RAW`
In Docker Desktop for Windows under WSL2, the Docker daemon logs `DOCKER_INSECURE_NO_IPTABLES_RAW=1`.
- **Root Cause**: The Microsoft WSL2 kernel does not load the `iptable_raw` netfilter module.
- **Security Implication**: Docker cannot install raw PREROUTING rules (typically used to bypass connection tracking or perform early packet drops before conntrack). All packet filtering falls back to the `filter` table. On Docker Desktop WSL2, user-defined bridge networks cannot install custom host iptables chains without mutating the shared WSL2 guest environment.

### 9.2 Layered Egress Isolation Strategy & Control Classification

The platform classifies network egress isolation across five discrete verification states defined in [`NetworkControlState`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/network/NetworkControlState.java):
1. **`CONFIGURATION_PRESENT`**: Configuration property or setting exists in application properties, but has not been inspected at runtime.
2. **`CONFIGURATION_INSPECTED`**: Setting inspected via Docker inspect API or runtime metadata, confirming configuration is applied.
3. **`BEHAVIORAL_TESTED`**: Dynamic network traffic behavior actively tested (e.g., via live test packets or test container connections).
4. **`ENFORCEMENT_VERIFIED`**: Both configuration is validated and runtime behavioral enforcement is proven or structurally enforced by architecture.
5. **`PENDING_OR_UNAVAILABLE`**: Control is not yet enforced or cannot be enforced on the current runtime/host without external packet filters.

| Control | Description | State | Verification & Scope |
|---|---|---|---|
| **`ICC_DISABLED`** | Inter-container communication disabled | **`ENFORCEMENT_VERIFIED`** | Bridge option `com.docker.network.bridge.enable_icc=false` inspected AND behavioral test confirmed peer TCP packets blocked. |
| **`NO_HOST_NETWORKING`** | Host network mode prohibited | **`CONFIGURATION_INSPECTED`** | Inspected from Docker daemon configuration and container runtime settings. Host mode strictly disallowed. |
| **`ISOLATED_BRIDGE_SUBNET`** | Dedicated bridge subnet configuration | **`CONFIGURATION_INSPECTED`** | Dedicated bridge subnet `cicd-build-net` (`172.23.0.0/16`) segregated from default `docker0`. Subnet configuration only; does NOT prove host or external network isolation. |
| **`NO_USER_NETWORK_OVERRIDE`** | User network parameter tampering prevention | **`ENFORCEMENT_VERIFIED`** | Structurally enforced across the complete API-to-Docker execution path: API DTOs, `DockerBuildRequest`, `DockerBuildValidationService`, and `BuildKitRuntimeManager` contain 0 user-specifiable network, DNS, or port binding fields. |
| **`STATIC_DESTINATION_VALIDATION`** | Pre-build destination validation | **`ENFORCEMENT_VERIFIED`** | [`BuildNetworkEgressValidator`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/network/BuildNetworkEgressValidator.java) blocks RFC1918, metadata, loopback, and Docker host addresses for backend-controlled URLs. |
| **`KERNEL_EGRESS_FIREWALL`** | Kernel iptables/nftables drop for RFC1918 | **`PENDING_OR_UNAVAILABLE`** | Requires host Linux kernel iptables FORWARD drop rules. Not active on Docker Desktop WSL2. |
| **`CLOUD_METADATA_SINKHOLE`** | Gateway-level drop for 169.254.169.254 | **`PENDING_OR_UNAVAILABLE`** | Requires gateway route blackhole or iptables drop for cloud metadata IPs. Not active on Docker Desktop WSL2. |
| **`DNS_EGRESS_SINKHOLE`** | Upstream DNS sinkholing for `host.docker.internal` | **`PENDING_OR_UNAVAILABLE`** | Requires isolated DNS resolver sinkholing internal names. Docker Desktop DNS currently resolves `host.docker.internal`. |
| **`IPV6_EGRESS_FILTERING`** | IPv6 link-local and ULA packet drop | **`PENDING_OR_UNAVAILABLE`** | Requires host ip6tables/nftables drop or interface-level `disable_ipv6=1`. Absence of global IPv6 on bridge does not constitute active packet filtering. |

### 9.3 Scope of Static Destination Validation vs. Arbitrary Dockerfile Traffic

It is critical from a security perspective to maintain a clear boundary regarding what [`BuildNetworkEgressValidator`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/network/BuildNetworkEgressValidator.java) enforces:

- **What `BuildNetworkEgressValidator` protects**:
  - Validates URLs and destination endpoints submitted directly to backend APIs (e.g., Git repository clone URLs, webhook callback URLs, artifact download endpoints).
  - Enforces SSRF prevention on Java HTTP clients (Jenkins API, GitHub API, internal webhook dispatchers).
  - Validates registry push/pull destination hostnames before triggering build operations.

- **What `BuildNetworkEgressValidator` CANNOT protect**:
  - It does **not** inspect, intercept, or filter raw Linux network packets emitted by `RUN curl`, `RUN apk add`, `RUN pip install`, or arbitrary binaries executing inside Rootless BuildKit containers.
  - A Dockerfile author can execute `RUN nc 192.168.65.254 80` or `RUN curl http://169.254.169.254/latest/meta-data/` without passing through any Java validator.
  - Therefore, arbitrary container traffic requires **packet-level kernel filtering** (iptables/nftables) or an egress proxy gateway. Static application-level validation must not be misrepresented as container network packet filtering.

### 9.4 API-to-Docker Execution Path Audit: Network Override Resistance

An end-to-end security audit was conducted tracing the complete execution path from incoming user requests to the Docker container engine:

```text
Incoming API / Webhook Payload
  │ (GithubWebhookController / BuildService)
  ▼
[No network, DNS, port, or container flags accepted in HTTP DTOs]
  │
Platform Database Record (Build Entity)
  │ (Contains only: buildId, userId, repoId, commitHash, branch)
  ▼
DockerBuildValidationService.createValidatedBuildRequest(...)
  │ (Enforces tenant ownership, validates relative Dockerfile/context paths,
  │  blocks path traversal, derives deterministic image tag)
  ▼
DockerBuildRequest DTO
  │ (Strictly bounded Java DTO: ZERO fields for networkMode, DNS, or portBindings)
  ▼
BuildKitRuntimeManager.ensureRuntimeStarted(...)
  │ (Hardcodes HostConfig: networkMode="cicd-build-net", privileged=false,
  │  0 published port bindings, 0 DNS overrides)
  ▼
Docker Daemon (Container Created on cicd-build-net)
```

**Audit Verdict on `NO_USER_NETWORK_OVERRIDE`**:
- Classified as **`ENFORCEMENT_VERIFIED`**.
- Structural code boundaries and parameter isolation prevent users from specifying network mode (e.g., `--net=host`), modifying DNS servers, attaching secondary networks, or binding host ports.

### 9.5 Fail-Closed Network Policy Enforcement Model

To guarantee zero-trust isolation:
1. **Strict Mandatory Control Verification**:
   - The platform defines `BuildNetworkPolicyStatus.MANDATORY_CONTROLS` encompassing all 9 egress controls.
   - For build execution to be authorized, every mandatory control must be in `enforcedControls` and must have an active verification state (`ENFORCEMENT_VERIFIED` or `BEHAVIORAL_TESTED`).
   - If any mandatory control (such as `KERNEL_EGRESS_FIREWALL`, `CLOUD_METADATA_SINKHOLE`, `DNS_EGRESS_SINKHOLE`, or `IPV6_EGRESS_FILTERING`) is missing or in `PENDING_OR_UNAVAILABLE` state:
     - `isBuildExecutionPermitted()` evaluates to **`false`**.
     - [`BuildNetworkManager.verifyBuildExecutionPermitted()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/network/BuildNetworkManager.java) immediately throws a `SecurityException`.
2. **No Developer Override**:
   - Developer configuration flags or environment profiles cannot bypass this security barrier to permit untrusted build execution.
   - Local environments lacking Linux kernel packet filtering remain strictly blocked from executing untrusted builds.

### 9.6 Live Behavioral Verification & Bypass Pathway Audit (Step 10.5.1)

#### 1. Live Behavioral Isolation Audit Results
Using temporary, isolated alpine test containers on Docker Desktop WSL2, live behavioral network testing demonstrated the following:

- **Same-Bridge Inter-Container Communication (`icc=false`)**:
  - Test: Container A attempted TCP connection to Container B listening on port 8888 on bridge with `enable_icc=false`.
  - Result: `nc -z -w 3 172.24.0.2 8888` timed out (Exit code 1). Peer-to-peer traffic is actively blocked by the Linux bridge filter.
- **Comparison Bridge (`icc=true`)**:
  - Test: Same test repeated on a bridge with `enable_icc=true`.
  - Result: `nc -z -w 3 172.26.0.2 8888` connected immediately (Exit code 0). Proves that `enable_icc=false` is the effective enforcement mechanism.
- **Cross-Network Container Isolation**:
  - Test: Container on Network 1 attempted TCP connection to Container on Network 2.
  - Result: Connection timed out (Exit code 1). Docker bridge routing segregates distinct user-defined networks.
- **Bridge Gateway Reachability**:
  - Test: Container pinged default gateway `172.24.0.1`.
  - Result: `ping -c 2 -W 2 172.24.0.1` succeeded (Exit code 0, 0% packet loss). Gateway is reachable and routes traffic out of the bridge.
- **Host Gateway Resolution (`host.docker.internal`)**:
  - Test: Container inspected DNS resolution for `host.docker.internal`.
  - Result: Docker Desktop internal DNS (`127.0.0.11`) resolved `host.docker.internal` to `192.168.65.254` (Exit code 0).
- **IPv6 Exposure**:
  - Test: Container inspected interface addressing.
  - Result: `eth0` had no IPv6 address assigned by default on Docker bridge; only loopback (`lo`) had `::1/128`.

#### 2. DNS & Proxy Bypass Analysis
An adversarial audit of container network paths revealed key bypass mechanisms that untrusted builds could exploit in the absence of packet-level filtering:
1. **Direct IP Connections**: Build steps can bypass DNS-based filtering by contacting raw IPv4 addresses directly (`curl http://169.254.169.254` or `nc 192.168.65.254 3306`).
2. **Alternative DNS Resolvers**: Dockerfile instructions can specify alternative DNS servers via `dig @8.8.8.8` or edit `/etc/resolv.conf`, bypassing any Docker-managed DNS proxy unless outbound UDP/TCP port 53 is blocked at the firewall.
3. **`host.docker.internal` Exposure**: Docker Desktop automatically injects DNS resolution for `host.docker.internal` (`192.168.65.254`). Without DNS sinkholing or host gateway firewall rules, containers can probe Windows host services.
4. **Proxy Variable Bypass**: While HTTP proxies can filter web requests, build scripts can trivially `unset HTTP_PROXY HTTPS_PROXY` or establish raw TCP sockets (`python3 -c "import socket; socket.create_connection(('192.168.1.1', 80))"`), bypassing application-level HTTP proxies.
5. **IPv6 Transition**: If IPv6 routing were enabled on the host, containers could connect to IPv6 link-local (`fe80::/10`) or ULA (`fc00::/7`) addresses unless ip6tables rules explicitly drop outbound IPv6.

### 9.7 Linux Production Deployment Considerations
When deploying the platform to a dedicated Linux container host:
1. **Host-Level iptables Rule Set**:
   ```bash
   # Drop all RFC1918 traffic from build bridge
   iptables -I FORWARD -i cicd-build-net -d 10.0.0.0/8 -j DROP
   iptables -I FORWARD -i cicd-build-net -d 172.16.0.0/12 -j DROP
   iptables -I FORWARD -i cicd-build-net -d 192.168.0.0/16 -j DROP

   # Blackhole Cloud Metadata (AWS, Azure, GCP, Alibaba)
   iptables -I FORWARD -i cicd-build-net -d 169.254.169.254 -j DROP
   iptables -I FORWARD -i cicd-build-net -d 100.100.100.200 -j DROP

   # Drop IPv6 on build bridge
   ip6tables -I FORWARD -i cicd-build-net -j DROP
   ```
2. **Dedicated DNS Forwarder**:
   Deploy an isolated CoreDNS instance on `cicd-build-net` configured to sinkhole `host.docker.internal`, `metadata.google.internal`, and internal `.local`/`.internal` domain names, while forwarding approved external domains.

---

## 10. Secure Workspace Transfer Architecture (Step 10.6 & Step 10.6.1 Hardening)

### 10.1 Trust Boundary and Architecture Model

The platform treats repository contents and user Dockerfile build contexts as **completely untrusted**. The secure transfer architecture guarantees that user build inputs are safely packaged, scrubbed, and streamed into the isolated Rootless BuildKit runtime without exposing the backend host or other tenants:

```text
┌─────────────────────────────────────────────────────────────────────────────────┐
│                        BACKEND APPLICATION HOST (WINDOWS 11)                    │
│                                                                                 │
│  Validated Host Workspace:                                                      │
│    target/workspaces/builds/users/{userId}/repos/{repoId}/builds/{buildId}/    │
│          │                                                                      │
│          ▼                                                                      │
│  WorkspaceArchiveBuilder & WorkspaceArchiveValidator                            │
│    ├── Canonical containment check (toRealPath() prefix)                        │
│    ├── Disk-spooled temporary TAR creation (zero unbounded JVM heap allocation) │
│    ├── Strict POSIX permissions (0700 directories, 0600 files)                  │
│    ├── Symbolic link & hard link rejection                                      │
│    ├── Special filesystem object rejection (FIFOs, character/block devices)     │
│    ├── Zip Slip entry name traversal validation (no '..', '/', drive letters)   │
│    ├── Duplicate entry rejection (tracking canonical names)                     │
│    ├── Secret scrubbing (.env, id_rsa, *.pem, *.key, .git/credentials)         │
│    └── Resource quota limits (max size: 500MB, max files: 10,000, max file: 100MB)
│          │                                                                      │
│          ▼ [Sanitized Spooled POSIX Tar Archive Stream]                         │
│  WorkspaceTransferService                                                       │
│    ├── Asynchronous timeout-bounded transfer (CompletableFuture with cancel)    │
│    └── dockerClient.copyArchiveToContainerCmd() via Docker Engine Management API│
└────────────────────────────────────────┬────────────────────────────────────────┘
                                         │ (Docker Daemon API Stream)
                                         ▼ [ZERO Host Bind Mounts / ZERO Host Sockets]
┌─────────────────────────────────────────────────────────────────────────────────┐
│                   ROOTLESS BUILDKIT CONTAINER (cicd-buildkit-rootless)           │
│                                                                                 │
│  Staging Directory (owned by unprivileged user 1000:1000 in rootless userns):   │
│    /home/user/workspaces/users/{userId}/repos/{repoId}/builds/{buildId}_{token}/│
│                                                                                 │
│  - Directory names protected with cryptographically unguessable random tokens   │
│  - Restrictive POSIX permissions (0700 staging directory, u+rwX,go-rwx files)   │
│  - Safe container cleanup using direct argument arrays (no shell interpretation)│
│  - Purged upon build completion, failure, cancellation, or orphan sweep         │
└─────────────────────────────────────────────────────────────────────────────────┘
```

### 10.2 Transfer Pipeline & No-Bind-Mount Guarantee

1. **Prohibition of Host Bind Mounts**:
   - Host volumes, Windows filesystem bind mounts (`-v C:\...:/...`), and host Docker socket mounts (`/var/run/docker.sock` or `//./pipe/docker_engine`) are **strictly prohibited**.
   - Workspaces are transferred exclusively over Docker's remote management API using [`dockerClient.copyArchiveToContainerCmd()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceTransferService.java).
   - Transferred files exist solely within the container's isolated rootless user namespace, staged under `/home/user/workspaces/users/{userId}/repos/{repoId}/builds/{buildId}_{token}`.
2. **Tenant Partitioning and Cryptographic Tokenization**:
   - Workspaces are partitioned deterministically by `userId`, `repoId`, and `buildId`, augmented with an unguessable 64-bit cryptographic hex token (`buildId_token`).
   - Cross-user workspace transfer or access attempts are rejected with an immediate `SecurityException`.
3. **Asynchronous Timeout-Bounded Transfer**:
   - Container streaming is wrapped in an asynchronous worker thread monitored by `CompletableFuture.supplyAsync()` with bounded timeout (`transferTimeoutSeconds`).
   - If the remote Docker daemon stalls during streaming, the future is cancelled, the partial container directory is removed, and a `TimeoutException` is raised.

### 10.3 Tenant Isolation Analysis: Boundaries, Guarantees, and Residual Risks

1. **The Fallacy of Path-Based Tenant Isolation**:
   - Staging files under partitioned path hierarchies (e.g. `/home/user/workspaces/users/{userId}`) **does NOT constitute an operating system security boundary** when running within a single shared daemon container.
   - Because all BuildKit daemon worker routines run under the same unprivileged UID/GID (`1000:1000`), standard discretionary access controls (DAC) would permit any build process running as UID 1000 to read or write other tenants' files if default permissions (`0755`/`0644`) or predictable directory paths were used.
2. **Multi-Layer Isolation Protections Implemented (Step 10.6.1)**:
   - **Unguessable Cryptographic Tokens**: Build staging directories use random 64-bit hex tokens generated by `SecureRandom` (`buildId_token`), preventing brute-force path guessing by rogue build processes.
   - **Restrictive POSIX Permissions**: Staging directories are created with `0700` (`rwx------`) permissions, and workspace files are written with `0600` (`rw-------`) or `0700` permissions. Container-side transfer enforces `chmod 0700` on the root staging folder and `chmod -R u+rwX,go-rwx` on all transferred files.
   - **BuildKit Execution Isolation**: During actual build execution, BuildKit executes each Dockerfile `RUN` instruction within an isolated OCI worker runc container having its own rootfs mount namespace. BuildKit does not mount the daemon's host `/home/user/workspaces` into user build step containers.
3. **Residual Multi-Tenancy Risk**:
   - If a vulnerability compromises the shared BuildKit daemon process itself, an attacker running as UID 1000 inside the daemon container could theoretically inspect other workspaces owned by UID 1000.
   - **Production Isolation Requirement**: For untrusted multi-tenant production environments, the platform must provision ephemeral, dedicated per-tenant BuildKit daemon containers rather than sharing a single long-lived daemon.

### 10.4 Filesystem Threat Defenses & Archive Validation

The platform employs a two-tier defense architecture combining [`WorkspaceArchiveBuilder`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceArchiveBuilder.java) and [`WorkspaceArchiveValidator`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceArchiveValidator.java):
- **Symbolic Link & Junction Rejection**: Rejects symbolic links, hard links, NTFS junctions, and reparse points during host scanning and archive entry inspection (`isSymbolicLink()`, `isLink()`, `isSymbolicLinkOrReparse()`).
- **Zip Slip & Path Traversal Rejection**: Validates every archive entry name against traversal attacks (`../`, `..\`), absolute paths (`/etc/...`), Windows drive letters (`C:\...`), and null bytes (`\0`).
- **Duplicate Path Rejection**: Detects and rejects archives containing duplicate file entry paths to prevent tar-overwrite / masking attacks.
- **Special Files**: Rejects FIFOs, character devices, block devices, and sockets (`isFIFO()`, `isBlockDevice()`, `isCharacterDevice()`).
- **Safe Extraction Validation**: Provides `resolveAndValidateExtractionTarget()` to mathematically verify that canonical extraction paths remain strictly inside the destination root.

### 10.5 Secret Scrubbing & Credential Exclusion

To prevent inadvertent credential leakage into build artifacts or image layers:
- The archive builder automatically scrubs and excludes sensitive configuration files matching `secretExclusionPatterns`:
  - Environment variables: `.env`, `.env.*`
  - Git credentials: `.git/credentials`, `.git/config`
  - Private keys and certificates: `id_rsa`, `id_ed25519`, `id_ecdsa`, `id_dsa`, `*.pem`, `*.key`
  - SSH keys and hosts: `known_hosts`, `authorized_keys`
  - Cloud provider credentials: `.aws/*`, `.docker/config.json`, `.npmrc`

### 10.6 Resource Quotas, Memory Safety & Transfer Timeouts

Configurable limits defined in [`WorkspaceTransferProperties`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceTransferProperties.java):
- **Unbounded Heap Safety (Disk Spooling)**: Workspace archives are spooled to temporary files on disk (`Files.createTempFile("cicd-workspace-archive-", ".tar")`) rather than buffering hundreds of megabytes in JVM heap memory. `WorkspaceArchiveResult` implements `AutoCloseable` to safely delete the temp file upon completion or stream error.
- **Max Workspace Total Size**: 500 MB (configurable). Workspaces exceeding this limit are rejected.
- **Max File Count**: 10,000 files (configurable). Prevents inode exhaustion.
- **Max Individual File Size**: 100 MB (configurable). Prevents single giant payloads.
- **Transfer Timeout**: 60 seconds (configurable). Asynchronous transfer aborts and rolls back if exceeded.

### 10.7 Hardened Lifecycle Cleanup & Startup Recovery (Step 10.6.1.1 Hardening)

1. **Elimination of Shell Interpreters and Dangerous Wildcards in Cleanup**:
   - Container-side file deletion avoids shell interpreters (`sh -c`) to eliminate command injection risks.
   - Deletions are executed using direct argument arrays guarded with `--`:
     - Specific workspace deletion: `rm -rf -- /home/user/workspaces/users/{userId}/repos/{repoId}/builds/{buildId}_{token}`
     - Exact base build deletion: `rm -rf -- /home/user/workspaces/users/{userId}/repos/{repoId}/builds/{buildId}`
     - Fallback prefix cleanup: `find /home/user/workspaces/users/{userId}/repos/{repoId}/builds -mindepth 1 -maxdepth 1 ( -name {buildId} -o -name {buildId}_* ) -exec rm -rf -- {} +`
   - **Prefix Boundary Enforcement**: The fallback pattern strictly matches only the exact `buildId` or `buildId` with an underscore suffix (e.g. `1` or `1_*`), preventing the critical bug where a wildcard like `1*` would delete other builds such as `10`, `11`, or `100`.
   - **Ancestor Symlink Verification**: The container workspace root is verified via `test -L` before deletion; if any ancestor is a symbolic link, cleanup is immediately aborted with a `SecurityException`.
   - All container paths are strictly validated against `^/home/user/workspaces/users/[a-zA-Z0-9_-]+/repos/[a-zA-Z0-9_-]+/builds(/[a-zA-Z0-9_-]+)*$` before executing any command.

2. **Docker Transfer Cancellation & Concurrency Synchronization**:
   - Active transfers are registered in an in-memory session registry (`activeTransfers`).
   - Transfer cancellation performs **explicit resource closure**: closes the underlying `InputStream` to force-abort pending network socket reads/writes, interrupts the worker thread, and awaits the `stoppedLatch` confirmation.
   - **Race Condition Prevention**: Before `cleanContainerWorkspace` executes file deletion commands, it queries `activeTransfers`. Any active transfer targeting that build's directory is halted and its termination is independently established before deletion commands are dispatched, guaranteeing that partial transfers cannot continue writing into deleted directories.

3. **Build-State-Aware Startup Cleanup & Active Build Preservation**:
   - [`WorkspaceStartupCleanupListener`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceStartupCleanupListener.java) queries `BuildRepository`, `JenkinsApiClient`, and `JenkinsRecoveryService`:
     - **Active Platform States** (`PENDING`, `TRIGGERING`, `QUEUED`, `BUILDING`): Workspaces are **strictly preserved** across application restarts.
     - **ABORTED Builds**: Never automatically deleted without verifying that Jenkins execution has actually stopped (`building == false`). If Jenkins reports the build is still running (tear-down in progress) or if Jenkins cannot be reached, the workspace is preserved.
     - **UNCERTAIN Builds**: Never automatically deleted without positively establishing that the corresponding Jenkins execution is no longer active or recoverable (0 active queue items and 0 building history records matching the correlation ID). If Jenkins is unreachable or status cannot be determined, the workspace is preserved.
     - **Terminal States** (`SUCCESS`, `FAILED`): Confirmed finished; safely purged.
     - **Orphan Directories**: Directories with no DB record are retained during a 2-hour grace period to prevent race conditions with newly initiated builds, and purged once older than 2 hours.
     - **Idempotency**: Cleanup operations are safe and idempotent across repeated application restarts.

### 10.8 Final Workspace Cleanup and Transfer Verification (Step 10.6.1.2)

1. **Complete Container Ancestor Directory Validation**:
   - Rather than checking only the final staging folder, [`WorkspaceTransferService.validateContainerAncestorsNotSymlinks()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceTransferService.java) systematically audits every ancestor directory from the root `/home` down to the build staging folder:
     - `/home`
     - `/home/user`
     - `/home/user/workspaces`
     - `/home/user/workspaces/users`
     - `/home/user/workspaces/users/{userId}`
     - `/home/user/workspaces/users/{userId}/repos`
     - `/home/user/workspaces/users/{userId}/repos/{repoId}`
     - `/home/user/workspaces/users/{userId}/repos/{repoId}/builds`
   - Executes `test -L <ancestor>` using direct argument invocation (no shell). If any directory returns exit code `0` (symlink), cleanup immediately fails closed with a `SecurityException`.

2. **128-Bit Cryptographic Workspace Session Tokens**:
   - Session tokens generated by `WorkspaceTransferService.generateWorkspaceToken()` now use 128 bits of entropy (16 bytes generated by `SecureRandom`, formatted as 32 lowercase hex characters).
   - This provides $2^{128} \approx 3.4 \times 10^{38}$ possible directory variations, rendering path guessing computationally infeasible under the stated threat model.
   - Path validation regex updated to `^/home/user/workspaces/users/([1-9][0-9]*)/repos/([1-9][0-9]*)/builds/([1-9][0-9]*)(_[a-f0-9]{16,64})?$`.

3. **Jenkins Lifecycle Confirmation Hardening**:
   - [`WorkspaceStartupCleanupListener`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceStartupCleanupListener.java) strictly enforces positive evidence before purging `ABORTED` or `UNCERTAIN` builds:
     - **Positive Terminal Result Required**: Requires `details.getResult() != null` and `details.isBuilding() == false`. An incomplete or in-flight build object without a finalized result code is never treated as stopped.
     - **Ambiguous Queue Item Detection**: If Jenkins queue inspection returns active items on the build's job whose parameters or correlation ID are null or ambiguous, the workspace is preserved.
     - **Ambiguous Building History Detection**: If Jenkins returns recent build executions with `building == true` and null/unmatched correlation parameters, the workspace is preserved.
     - **Incomplete / Network Error Responses**: Any unreachable or ambiguous Jenkins response preserves the workspace.

4. **Docker API Transfer Stream Lifecycle & Cancellation Verification**:
   - **HTTP Transport Behavior**: The Docker Java transport (`docker-java-transport-httpclient5`) streams the tar archive to Docker Engine via `PUT /v1.51/containers/{id}/archive?path=...` using Apache HttpClient 5.
   - **Stream Closure Mechanism**: When a transfer times out or is cancelled, `ActiveTransferSession.cancelAndAwait()` closes the `InputStream`. The next read in Apache HttpClient 5 throws an `IOException: Stream closed`, causing HttpClient 5 to abort the HTTP request entity and close the connection socket.
   - **Live Stalled-Transfer Verification**: Verified against the running `cicd-buildkit-rootless` daemon in [`WorkspaceTransferLiveVerificationTest.shouldAbortStalledTransferAndVerifyRequestTerminationAgainstLiveDaemon()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/workspace/WorkspaceTransferLiveVerificationTest.java). The stalled stream was closed, the thread terminated within 5 seconds, `isTransferConfirmedStopped()` confirmed stoppage, and the staging directory was cleaned up safely without hanging.
   - **Unconfirmed Termination Protection**: If a stalled transfer cannot be independently confirmed stopped within the grace period, `WorkspaceTransferService` logs a warning and **preserves the staging directory** rather than issuing deletion commands while a transfer might still be writing.

### 10.9 Staging Ancestor Ownership, TOCTOU Race Review & Cleanup Limitations (Step 10.6.1.3)

1. **Ancestor Directory Ownership & Permission Matrix**:
   - `/` and `/home`: Mode `0755`, owned by `root:root` (UID 0:0 inside the rootless container's user namespace). UID 1000 has **read-execute access only**. Neither `/home` nor `/home/user` can be renamed, replaced, or replaced with a symlink by UID 1000 processes.
   - `/home/user`: Mode `2755` (setgid), owned by `user:user` (UID 1000:1000). **Writable by UID 1000**.
   - `/home/user/workspaces` down to `.../builds`: Mode `2755` / `0755`, owned by `user:user` (UID 1000:1000). **Writable by UID 1000**.

2. **Directory Replacement Possibility Under Threat Model**:
   - **Untrusted User Build Workloads (Dockerfile steps)**: Build execution runs within isolated OCI worker (`runc`) containers dispatched by BuildKit. These containers have their own rootfs mount namespaces; the BuildKit daemon's `/home/user/workspaces` directory is **never mounted into user build step containers**. Therefore, untrusted build workloads cannot view, manipulate, or replace any ancestor directory. Under standard uncompromised operation, directory replacement by user code is **not possible**.
   - **Compromised BuildKit Daemon Process**: If an attacker achieves arbitrary code execution inside the BuildKit daemon container itself (e.g., via a BuildKit daemon exploit or container breakout), that code runs as UID 1000 and shares write access to `/home/user` and its descendants. In that specific compromise scenario, directory replacement is possible.

3. **Time-of-Check / Time-of-Use (TOCTOU) Race Condition Audit**:
   - `validateContainerAncestorsNotSymlinks()` verifies that `/home`, `/home/user`, and all descendants are not symbolic links via `test -L`.
   - Each check is an independent Docker API execution. Between the completion of ancestor validation and the subsequent `rm -rf` / `find` command, a non-zero TOCTOU window exists.
   - If a compromised UID 1000 process in a shared daemon container races during this window to replace `/home/user/workspaces` or a subfolder with a symbolic link, subsequent `rm -rf -- <path>` or `find` commands would follow the ancestor link during kernel path resolution (`path_walk`).

4. **Environment Capabilities, Safe Deletion Controls & Inherent Limitations**:
   - **Target Symlink Unlinking Without Traversal**: Staged paths (`buildId_token` and `buildId`) are deleted using `rm -rf -- <path>` without trailing slashes. In BusyBox `rm`, if the target entry itself is a symlink, `rm` unlinks the symlink directly without descending into its target.
   - **Filesystem Boundary Isolation (`-xdev`)**: Fallback prefix cleanup invokes `find userBase -xdev -mindepth 1 -maxdepth 1 ( -name {buildId} -o -name {buildId}_* ) -exec rm -rf -- {} +`. The `-xdev` flag guarantees that `find` will not cross mount points or foreign filesystems.
   - **Kernel Traversal Limitation in BusyBox**: The container environment (Alpine Linux with BusyBox v1.36.1) lacks utilities utilizing `openat2(..., RESOLVE_NO_SYMLINKS)` or directory-descriptor-pinned recursive unlink. Therefore, **race-free ancestor symlink protection cannot be guaranteed at the shell/utility level if a hostile process runs as UID 1000 inside the daemon container**.

5. **Precise Cleanup Guarantees & Remaining Limitations**:
   - **Guarantees**:
     - Active transfer streams are strictly synchronized; in-flight transfers are cancelled and independently confirmed stopped before deletion commands run, preventing transfer write-delete races.
     - Workspaces from active, uncertain, or ambiguous Jenkins builds are strictly preserved across restarts.
     - Target entries that are symlinks are removed as symlinks without descending into referenced targets.
     - Fallback prefix cleanup matches exact build prefixes (`buildId` or `buildId_*`), preventing deletion of adjacent build numbers, and is bounded by `-xdev`.
   - **Remaining Limitations**:
     - Elimination of the TOCTOU ancestor symlink replacement window in multi-tenant environments requires **ephemeral per-tenant BuildKit daemons**, where no competing or hostile processes share the daemon container's UID 1000 namespace.

### 10.10 Architecture Summary & Remaining Security Preconditions

1. **Workspace Transfer Security**: Verified and hardened. Zero bind mounts, zero host socket exposure, disk-spooled archives, defense against symlinks/Zip Slip/special files/secrets, 128-bit tokenized staging paths (computationally infeasible to guess under the stated threat model), complete ancestor symlink validation, explicit stream closure upon cancellation, transfer-concurrency synchronization, exact-match prefix filtering with `-xdev`, and positive Jenkins lifecycle confirmation.
2. **Build Execution Still Disabled**:
   - The Rootless BuildKit daemon runtime is running and isolated, and workspaces can be safely staged; however, untrusted Dockerfile build execution remains strictly disabled (failing closed) until kernel-level network egress packet filtering is verified.

---

## 11. Build Runtime Resource Enforcement Architecture (Step 10.7, 10.7.1, 10.7.1.2, 10.7.1.3, 10.7.1.4 & 10.7.1.4.1)

### 11.1 Executive Overview & Threat Model

Unconstrained build workloads executed on shared worker nodes introduce catastrophic denial-of-service and multi-tenant disruption vectors:
- **CPU Starvation**: Malicious or runaway compiler jobs (e.g., infinite template metaprogramming or parallel `make -j`) consume all host vCPUs, degrading or starving adjacent tenant builds and platform API operations.
- **Memory Exhaustion & System OOM**: Runaway heap allocations or memory bombs induce Linux kernel Out-Of-Memory (OOM) killing of critical platform daemons (Docker, containerd, Jenkins agent).
- **Fork Bombs & Task Table Exhaustion**: Recursive process spawning exhausts the kernel task table (`max_threads` / PID limits), preventing any new process creation across the host.
- **Indefinite Execution / Workload Hanging**: Stalled network requests or infinite loops hold build slots indefinitely, blocking platform queues.
- **Disk Exhaustion**: Excessive image layer generation or runaway file output fills host disk pools, causing container runtime crashes.
- **Uncontrolled Concurrency Spikes**: Unbounded parallel builds overwhelm hardware capacity and trigger cascading node failures.

---

### 11.2 Aggregate Container Limits vs. Per-Build Limits

> [!IMPORTANT]
> **Strict Isolation Scope: Aggregate Limits, Not Per-Build Limits**:
> Live runtime cgroup inspection demonstrates that CPU (`cpu.max`), memory (`memory.max`), swap (`memory.swap.max`), and PID limits (`pids.max`) configured on the Rootless BuildKit container apply to the **entire container in aggregate**, shared across the daemon and all concurrent worker processes.
>
> **Per-build hardware resource isolation does not exist at the Linux cgroup level within a single shared BuildKit container.** Separate live evidence confirms that child worker processes (`runc`) execute inside the parent container's cgroup boundary without sub-cgroup slices.

| Resource Dimension | Configured Bound | Linux Kernel / Platform Enforcement Mechanism | Scope | Verification Classification |
| :--- | :--- | :--- | :--- | :--- |
| **CPU Bandwidth** | 2.0 Cores | Linux cgroup v2 `cpu.max` CFS bandwidth throttling (`quota=200000us`, `period=100000us`) | **Aggregate Container** | `ENFORCEMENT_VERIFIED` (Live Kernel) |
| **Memory Allocation** | 2048 MB (2 GB) | Linux cgroup v2 `memory.max` kernel page allocator ceiling (`2147483648` bytes) | **Aggregate Container** | `ENFORCEMENT_VERIFIED` (Live Kernel) |
| **Memory Swap** | **0 MB (Swap Disabled)** | Linux cgroup v2 `memory.swap.max` kernel swap controller (`0` bytes; total mem+swap capped at 2048 MB) | **Aggregate Container** | `ENFORCEMENT_VERIFIED` (Live Kernel) |
| **Process Count (PIDs)** | 512 Processes | Linux cgroup v2 `pids.max` task table allocation ceiling | **Aggregate Container** | `ENFORCEMENT_VERIFIED` (Live Kernel) |
| **Execution Duration** | 900 Seconds (15 min) | Server-side wall-clock asynchronous [`BuildExecutionSupervisor`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildExecutionSupervisor.java) & process termination | **Per-Build Session** | `ENFORCEMENT_VERIFIED` (Unit & Live) |
| **Workspace Transfer Disk** | 500 MB (10K files) | Pre-transfer archive inspection ([`WorkspaceArchiveValidator`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceArchiveValidator.java)) | **Per-Build Workspace** | `ENFORCEMENT_VERIFIED` (Unit Tested) |
| **Container Aggregate Disk** | 10240 MB (10 GB) | Container filesystem project quota (`--storage-opt size=10G`) | **Aggregate Container** | `CONFIGURED_ONLY` (Block pquota unavailable) |
| **Concurrent Build Quota** | 3 Concurrent Slots | Server-side [`BuildConcurrencyLimiter`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildConcurrencyLimiter.java) fair semaphore | **Host Daemon Instance** | `ENFORCEMENT_VERIFIED` (Unit & Live) |
| **Platform Admission Gate** | Fail-Closed Startup | Server-side [`BuildAdmissionGate`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildAdmissionGate.java) & Daemon/Worker Health Gate | **Platform Instance** | `ENFORCEMENT_VERIFIED` (Unit Tested) |

#### Reconciling Docker Swap Configuration with Kernel cgroup v2 Semantics
- **Docker API Convention vs. Linux cgroup v2**:
  - In Docker CLI/API, `memorySwapLimitMb` represents **total memory plus swap**. Setting `memoryLimitMb = 2048` and `memorySwapLimitMb = 2048` instructs Docker to allow **0 MB of additional swap**.
  - In Linux cgroup v2, `/sys/fs/cgroup/memory.swap.max` tracks **swap memory only** (excluding RAM).
  - Therefore, Docker writes `memorySwapLimit - memoryLimit = 0` to `/sys/fs/cgroup/memory.swap.max`.
- **Swap Is Intentionally Disabled**:
  - Swap is strictly disabled (`memory.swap.max: 0`) to guarantee deterministic memory bounding, prevent page thrashing, eliminate timing side-channel surfaces, and stop secret leakage into unencrypted host swap disks.
  - The architecture documents the effective swap ceiling truthfully as **`0 MB (disabled)`**, never falsely claiming a 2 GB swap limit when the live kernel value is 0.

---

### 11.3 Cgroup Membership & Worker Process Inheritance Evidence

1. **Live Cgroup Hierarchy Inspection**:
   - `/sys/fs/cgroup/cgroup.procs` inside `cicd-buildkit-rootless` lists: `PID 1` (`rootlesskit`), `PID 14` (`rootlesskit child`), `PID 31/33` (`buildkitd`), and ephemeral worker tasks.
   - `cat /proc/1/cgroup` reports `0::/` (container cgroup root).
   - `find /sys/fs/cgroup -maxdepth 2 -type d` returns only `/sys/fs/cgroup`. **No sub-cgroup directories exist.**
2. **Read-Only Cgroup Filesystem Invariance**:
   - Docker Engine mounts cgroup v2 at `/sys/fs/cgroup` with `ro,nosuid,nodev,noexec,relatime`.
   - Verified via live probe: attempts to write to `/sys/fs/cgroup/memory.max` fail immediately with `Read-only file system` for both unprivileged users (`UID 1000`) and mapped root (`UID 0`).
   - Because `/sys/fs/cgroup` is strictly read-only and no nested cgroup delegation is active, child worker containers executed by `runc` inherit and run directly within the parent daemon container's cgroup boundary.

---

### 11.4 Execution Timeout Path, Concrete Solve Client & Worker Termination Evidence (Step 10.7.1.4 & 10.7.1.4.1)

1. **Complete Timeout Path**:
   - **Scheduler Initiation**: Build starts with a supervised [`BuildExecutionSession`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildExecutionSession.java) registered in [`BuildExecutionSupervisor`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildExecutionSupervisor.java), snapshotting baseline `oom_kill` counters and assigning a 128-bit cryptographic execution token, BuildKit `solveRef`, and an explicit [`BuildKitSolveHandle`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitSolveHandle.java).
   - **Timeout Detection**: If wall-clock execution time exceeds `buildKitProperties.getTimeoutSeconds()` (900s), the supervisor initiates active cancellation.

2. **Concrete Solve Client Implementation & Build-Specific Execution Context**:
   - The platform introduces [`BuildKitSolveClient`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitSolveClient.java) and its concrete implementation [`DefaultBuildKitSolveClient`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/DefaultBuildKitSolveClient.java).
   - Each active Solve operation is explicitly bound to:
     - Exact `buildId` and `userId`/`repositoryId`.
     - Unique `solveRef` and cryptographic `clientSessionId`.
     - Active in-flight execution future and thread context (`CancellableSolveTask`).
   - When cancellation is triggered (`client.cancelSolve(buildId, timeout)` or `handle.cancelSolve(timeout)`), the client directly interrupts/cancels the in-flight execution future/stream and awaits termination latch confirmation before reporting `isClientTerminated()`.
   - **Concurrency Isolation**: Each build session is tracked in an independent concurrent context. Cancelling Build 101 directly aborts Build 101's request while concurrent Build 102 continues execution completely unaffected.

3. **Cancellation Propagation & Acknowledgement vs. Termination**:
   - In BuildKit v0.18.2, active build graph solving is driven by the client's gRPC Solve request stream (`Control.Solve` to `/run/user/1000/buildkit/buildkitd.sock`).
   - Cancelling the client context aborts the client stream, which sends an HTTP/2 `RST_STREAM` / cancellation frame to `buildkitd`.
   - Server-side `buildkitd` intercepts `ctx.Done()`, halts the solve scheduler, and marks the vertex cancelled.
   - **Critical Architectural Distinction**:
     - **Cancellation Acknowledgement**: Transmitting the cancellation request and closing the client stream.
     - **Solve Termination**: `buildkitd` terminating graph processing.
     - **Worker Process Termination**: Child `runc` worker containers halted.
     - **A closed client stream or cancelled context proves only that the client has aborted the solve request; it does NOT prove every worker process has stopped.**

4. **Worker Termination Evidence Audit & Rejection of Approximate Matching**:
   - **Limitation of Shared BuildKit**: Inside the shared BuildKit daemon container, worker processes (`runc`) execute in internal namespaces (`/run/user/1000/buildkit/runc-overlayfs/...`) without exposing a per-solve PID or sub-cgroup interface.
   - **Rejection of Approximate Matching**: Searching `docker top` command-lines for regex strings like `builds/<id>` is approximate process matching. BuildKit worker tasks do not necessarily include the build ID in their process command line.
   - **Rejection of Global Worker Inactivity**: The absence of active worker processes in `docker top` on an idle daemon cannot prove that worker processes for one particular solve have halted.
   - **Authoritative Evidence Rules**:
     1. If the container itself is stopped (`container.state.running == false`), all worker processes are definitively dead (`WorkerTerminationResult.confirmed`).
     2. If the session has explicit registered process IDs (`session.getRegisteredProcessIds()`), and all registered PIDs are verified absent from `docker top`, termination is confirmed for those registered PIDs.
     3. If the container is still running and the session has NO registered process IDs, per-solve worker termination **cannot be independently verified**.
     4. Under rule 3, the supervisor strictly returns **`TERMINATION_UNCONFIRMED`**, preserves the workspace, and retains the concurrency slot in `unconfirmedBuilds`.

5. **Strict Separation of Daemon Record/Lease Purge (`buildctl debug ctl --delete`)**:
   - `buildctl debug ctl --delete` only removes leases, cache metadata, and build records from the BuildKit daemon database. It **does not terminate active solve execution graphs**.
   - Therefore, `buildctl debug ctl --delete` is **never used as a substitute for cancelling an active solve**.
   - Invocation of `purgeBuildRecordLease(containerId, solveRef)` is strictly restricted to running as a post-termination cleanup step *after* both the solve client and worker processes are independently verified stopped.

6. **Process Ownership & Whitelisting**:
   - Signaling processes based only on command-line regex matching is strictly prohibited.
   - Protected daemon whitelist (`rootlesskit` PID 1, `buildkitd`, `/proc/self/exe`, `containerd`, kernel threads) is strictly enforced.

---

### 11.5 Build-Specific OOM Correlation & Observation-Window Overlap Tracking

1. **Conflation Elimination & Baseline Delta Tracking**:
   - Exit code `137` simply indicates termination by signal 9 (`128 + 9 = 137`). SIGKILL can be generated by manual container stops, supervisor timeouts, operator commands, or kernel OOM killer actions.
   - `/sys/fs/cgroup/memory.events` in cgroup v2 tracks **cumulative** OOM kill counts across the container's lifetime. An `oom_kill > 0` does not mean the current build died of OOM if the kill occurred during an earlier build.
2. **Observation-Window Overlap Tracking (Eliminating Concurrent Blindspots)**:
   - Evaluating active concurrency only *at the time of OOM classification* creates a serious blindspot: if a concurrent build ran during the target build's execution interval but finished 5 seconds before classification, evaluating currently active builds would falsely identify the target build as running alone and misclassify a shared OOM event as `CONFIRMED_OOM`.
   - The platform tracks the exact execution intervals `[startTime, endTime]` of all sessions in [`BuildExecutionSupervisor`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildExecutionSupervisor.java).
   - When an OOM event is classified, the supervisor mathematically verifies whether any other build overlapped the observation window:
     $$\text{Overlap} \iff \text{targetStart} < \text{otherEnd} \land \text{otherStart} < \text{targetEnd}$$
   - If multiple builds overlapped the observation interval, single-tenant attribution is ambiguous and the event is strictly classified as **`OOM_STATUS_UNKNOWN`**.
3. **Classification Taxonomy**:
   - `CONFIRMED_OOM`: Docker inspection reports `state.getOOMKilled() == true` OR a verified positive counter delta (`currentOomKill > baselineOomKill`) occurred in `/sys/fs/cgroup/memory.events` during this build's execution window with **zero** overlapping builds.
   - `OOM_STATUS_UNKNOWN`: Returned when:
     - Baseline snapshot is missing or unreadable.
     - Cgroup probe output is unreadable or probe fails.
     - Counter decreased (inconsistent evidence, container restart).
     - Positive counter delta occurred, but other builds overlapped the execution interval.
   - `UNEXPLAINED_SIGKILL`: Process exited with code 137, but Docker `OOMKilled` is false and cgroup `oom_kill` counter did not increment (`currentOomKill == baselineOomKill`).
   - `CONTROLLED_SHUTDOWN`: Clean exit code 0 or graceful SIGTERM termination.
   - `NON_OOM_FAILURE`: Process exited with non-zero exit codes (1, 2, 126, 127, etc.).
   - `STILL_RUNNING`: Container is running (`state.getRunning() == true`). Workspace cleanup is strictly prohibited.
4. **Safe Workspace Cleanup Guard**:
   - `canSafelyCleanWorkspace()` returns `false` if container status is `STILL_RUNNING` or `STATUS_UNVERIFIED`.

---

### 11.6 Platform Build Admission Gate & Startup Concurrency Recovery

1. **Build Admission State Machine**:
   - The platform introduces an explicit state machine governing build admissions:
     - `RECOVERY_REQUIRED`: Platform startup or restart in progress. All new build triggers are rejected.
     - `LOCKED`: Startup recovery, BuildKit daemon inspection, or worker verification failed. All new build triggers are rejected with specific diagnostic cause.
     - `READY`: Database recovery, permit reconstruction, Docker connectivity, BuildKit daemon health, and worker availability all completed successfully.
2. **Fail-Closed Admission Enforcement in Core Services**:
   - [`BuildAdmissionGate.checkAdmission(context)`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildAdmissionGate.java) is enforced at the entry point in [`BuildService.createBuild()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/build/BuildService.java), rejecting API and webhook build triggers with `IllegalStateException` unless the gate is `READY`.
   - In [`BuildExecutionWorker.runDispatchCycle()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/build/BuildExecutionWorker.java), pending build dispatch cycles are deferred while the gate is not `READY`.
3. **Coordinated Startup Recovery & Runtime Readiness Sequence**:
   - [`BuildConcurrencyStartupRecoveryListener`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildConcurrencyStartupRecoveryListener.java) handles `ApplicationReadyEvent`:
     1. Sets gate to `RECOVERY_REQUIRED`.
     2. Queries persisted database build records for active (`BUILDING`, `TRIGGERING`, `QUEUED`) and `UNCERTAIN` builds.
     3. Pre-allocates permits in [`BuildConcurrencyLimiter`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildConcurrencyLimiter.java), capping available slots so host concurrency cannot exceed 3 slots.
     4. If DB query fails, applies conservative lockout and transitions gate to `LOCKED`.
     5. If BuildKit is enabled:
        - Inspects Docker daemon connectivity (`dockerService.isConnected()`). If unreachable, transitions gate to `LOCKED`.
        - Inspects BuildKit daemon runtime status (`buildKitRuntimeManager.getStatus()`). If offline or unhealthy, transitions gate to `LOCKED`.
        - Inspects BuildKit worker diagnostic evidence (`workerEvidence.isFullyVerified()`). If workers cannot be verified, transitions gate to `LOCKED`.
     6. Only if all recovery, runtime, and worker inspection steps succeed does the gate transition to `READY`.
4. **Single-Instance Deployment Invariant**:
   - [`BuildConcurrencyLimiter`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildConcurrencyLimiter.java) manages concurrency permits across a single host Docker daemon instance. Multi-instance backend deployments sharing a single local BuildKit container are explicitly unsupported and prohibited.

---

### 11.7 Multi-Layered Disk Usage Classification

The platform enforces disk consumption across distinct orthogonal layers, avoiding destructive pruning:
1. **Workspace Transfer Archive Cap**:
   - Maximum uncompressed archive size: **500 MB**; maximum files: **10,000**; maximum individual file size: **100 MB**.
   - Verified and enforced by [`WorkspaceArchiveValidator`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/workspace/WorkspaceArchiveValidator.java) at the application layer prior to streaming. State: `ENFORCEMENT_VERIFIED`.
2. **Extracted Staging Workspace**:
   - Staged inside `/home/user/workspaces/...` on container overlayfs.
   - Bounded by initial archive validation and swept immediately upon verified build completion or termination.
3. **BuildKit Layer Cache**:
   - Retained in `/home/user/.local/share/buildkit/runc-overlayfs`.
   - Dedicated internal cache pruning managed by BuildKit's garbage collection parameters, not destructive `docker system prune`.
4. **Temporary Execution Disk (`/tmp`)**:
   - Ephemeral per-build mount in worker rootfs; automatically unmounted and cleaned when worker exits.
5. **Aggregate Container Storage (10 GB)**:
   - Configured via `storage-opt size=10G`.
   - On Docker Desktop WSL2 with `io.containerd.snapshotter.v1` on overlayfs, filesystem block project quotas are unavailable without underlying `pquota` mount flags. State: `CONFIGURED_ONLY`.

---

### 11.8 Verified Guarantees & WSL2 Environment Limitations

1. **Live-Verified Guarantees (Kernel & Container Runtime)**:
   - CFS CPU throttling (`200000 100000` = 2.0 cores), memory ceiling (`2147483648` bytes = 2 GB), swap ceiling (`2147483648` bytes = 2 GB; `memory.swap.max: 0`), and PID limits (`512` tasks) are verified enforced at the Linux cgroup v2 kernel layer for the container.
   - `/sys/fs/cgroup` is verified read-only and immutable to user processes inside the container.
   - Live audit confirmed container processes execute under the root cgroup slice with zero sub-cgroup isolation.
2. **Unit-Tested & Architecture-Enforced Guarantees**:
   - Exact solve cancellation via [`BuildKitSolveHandle`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitSolveHandle.java) targeting the specific client context/stream, with unconfirmed cancellation retaining concurrency slots and workspaces.
   - Strict separation between solve cancellation and `buildctl debug ctl --delete`, ensuring metadata purge never substitutes for solve termination.
   - Refusal of process signaling based on regex/command-line matching; registered process ownership required.
   - Complete 3-point termination verification (solve client, container execution, worker process) before releasing concurrency permits or clearing workspaces.
   - 128-bit execution token requirement for process signaling; missing or mismatched tokens trigger ambiguous process handling and preserve workspaces and concurrency slots.
   - Observation-window interval overlap tracking prevents misattribution of cumulative cgroup OOM events when concurrent builds finished before classification.
   - Fail-closed platform admission gate (`RECOVERY_REQUIRED` / `LOCKED` / `READY`) stops new build admissions until startup recovery and runtime inspection succeed.
3. **Documented Limitations**:
   - **Aggregate vs. Per-Build**: Limits constrain the shared container in aggregate; individual builds within the container share the aggregate limits.
   - **Process Ownership in Shared BuildKit**: Ephemeral runc child processes launched by containerd inside the BuildKit container cannot be mapped with 100% cryptographic certainty to an external build ID unless the execution client registers child PIDs directly. Ambiguous or unregistered processes result in `TERMINATION_UNCONFIRMED` and slot retention.
   - **Disk Quota**: Container filesystem block project quota remains `CONFIGURED_ONLY` under Docker Desktop WSL2 containerd snapshotter on overlayfs.
   - **Single-Instance Only**: Concurrency limiter is single-node only.
4. **Build Execution Gate**:
   - Untrusted build execution remains strictly disabled (failing closed) until kernel-level network packet filtering is finalized.

---

### 11.9 BuildKit gRPC Solve Integration & Protocol Compatibility (Steps 10.7.1.4.2 – 10.7.1.4.4)

#### 1. Official BuildKit Protocol Buffers Schema Audit (`moby.buildkit.v1`)
The platform integrates directly with the official Protocol Buffers schema defined in BuildKit v0.18.2:
- **Upstream Git Tag**: `v0.18.2` (commit `e4da654b1251f91e914fab18eba33743aefd7080`)
- **Primary Source File**: `https://raw.githubusercontent.com/moby/buildkit/v0.18.2/api/services/control/control.proto`
- **Imported Upstream Sources**:
  - `github.com/moby/buildkit/solver/pb/ops.proto` (defining `pb.Definition`)
  - `github.com/moby/buildkit/sourcepolicy/pb/policy.proto` (defining `moby.buildkit.v1.sourcepolicy.Policy`)
  - `github.com/moby/buildkit/api/types/worker.proto` (defining `moby.buildkit.v1.types.BuildkitVersion`)
- **gRPC Package**: `moby.buildkit.v1`
- **Service Name**: `moby.buildkit.v1.Control`
- **Method Full Names**:
  - `moby.buildkit.v1.Control/Solve` (UNARY call taking `moby.buildkit.v1.SolveRequest` and returning `moby.buildkit.v1.SolveResponse`)
  - `moby.buildkit.v1.Control/Info` (UNARY call taking `moby.buildkit.v1.InfoRequest` and returning `moby.buildkit.v1.InfoResponse`)
  - `moby.buildkit.v1.Control/DiskUsage` (UNARY call taking `moby.buildkit.v1.DiskUsageRequest` and returning `moby.buildkit.v1.DiskUsageResponse`)

##### Complete `SolveRequest` Message Schema & Field Tags
Every field in `moby.buildkit.v1.SolveRequest` is verified against the upstream definition:
1. `string Ref = 1`: Unique solve identifier / build reference tag.
2. `pb.Definition Definition = 2`: **Official Protocol Buffers message type** (`pb.Definition`) representing the DAG-structured LLB graph (`repeated bytes def = 1`, `map<string, OpMetadata> metadata = 2`, `Source Source = 3`). Confirmed not raw bytes.
3. `string ExporterDeprecated = 3`: Legacy exporter identifier.
4. `map<string, string> ExporterAttrsDeprecated = 4`: Legacy exporter attributes.
5. `string Session = 5`: Client session identifier for attachable credentials and services.
6. `string Frontend = 6`: Frontend implementation name (e.g., `dockerfile.v0`, `gateway.v0`).
7. `map<string, string> FrontendAttrs = 7`: Key-value frontend configuration attributes.
8. `CacheOptions Cache = 8`: Cache importer/exporter configurations (`CacheOptionsEntry`).
9. `repeated string Entitlements = 9`: Build entitlements (e.g., `network.host`).
10. `map<string, pb.Definition> FrontendInputs = 10`: Secondary input LLB definitions.
11. `bool Internal = 11`: Internal build flag excluding build from history.
12. `moby.buildkit.v1.sourcepolicy.Policy SourcePolicy = 12`: Source policy rule engine configuration.
13. `repeated Exporter Exporters = 13`: Target output exporter array (`string Type = 1`, `map<string, string> Attrs = 2`).

##### Associated Control Messages
- **`SolveResponse`**: `map<string, string> ExporterResponse = 1`
- **`InfoRequest`**: Empty message (`{}`)
- **`InfoResponse`**: `BuildkitVersion buildkitVersion = 1` (`string package = 1`, `string version = 2`, `string revision = 3`)
- **`DiskUsageRequest`**: `repeated string filter = 1`
- **`DiskUsageResponse`**: `repeated UsageRecord record = 1` (`string ID = 1`, `bool Mutable = 2`, `bool InUse = 3`, `int64 Size = 4`, `string Parent = 5`, `int64 UsageCount = 8`, `string Description = 9`, `string RecordType = 10`, `bool Shared = 11`, `repeated string Parents = 12`)

#### 2. Generated Java Protobuf & gRPC Descriptors
- **Generated Code Locations**:
  - `backend/src/main/java/moby/buildkit/v1/`: `ControlOuterClass`, `SolveRequest`, `SolveResponse`, `InfoRequest`, `InfoResponse`, `DiskUsageRequest`, `DiskUsageResponse`, `Exporter`, `BuildkitVersion`, `CacheOptions`, `CacheOptionsEntry`.
  - `backend/src/main/java/pb/`: `Ops`, `Definition`, `OpMetadata`, `Source`, `Locations`, `Location`, `Range`, `Position`, `SourceInfo`.
  - `backend/src/main/java/moby/buildkit/v1/sourcepolicy/`: `PolicyOuterClass`, `Policy`, `Rule`, `Selector`, `Update`.
- **gRPC Service & Marshallers**:
  - [`BuildKitControlServiceGrpc`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitControlServiceGrpc.java) binds service descriptors directly to `io.grpc.protobuf.ProtoUtils.marshaller(...)` using the official generated message instances.
  - [`BuildKitGrpcMarshallers`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcMarshallers.java) delegates strictly to `ProtoUtils.marshaller(...)` to guarantee binary protobuf wire serialization.

#### 3. Wire Incompatibility Analysis: Jackson JSON vs. Binary Protobuf
1. **The Wire Incompatibility Flaw**:
   - BuildKit daemons expect binary Protocol Buffers (`application/grpc+proto`), where fields are encoded as varints with packed tags `(field_number << 3) | wire_type`.
   - Custom Jackson JSON marshallers (`application/grpc+json`) serialize arbitrary JSON text objects (`{"buildId":100,"solveRef":"..."}`).
   - Unit test [`shouldDemonstrateJacksonJsonWireIncompatibility()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClientTest.java) proved that feeding JSON text bytes into `moby.buildkit.v1.SolveRequest.parseFrom()` throws:
     ```text
     com.google.protobuf.InvalidProtocolBufferException: Protocol message contained an invalid tag (zero)
     ```
   - Consequently, any custom JSON marshalling or unmapped POJOs are fundamentally wire-incompatible with the BuildKit daemon.
2. **Strict Schema Separation**:
   - Official `moby.buildkit.v1.SolveRequest` does *not* contain a platform `buildId` field.
   - Platform build identifiers (`buildId`) are kept strictly outside the protobuf message payload.
   - `buildId` is tracked exclusively through client handle mappings and gRPC call metadata headers (`x-cicd-build-id`), preserving 100% wire schema fidelity.

#### 4. Resolving the Windows-to-WSL2 Unix Socket Boundary (Step 10.7.1.4.4)

##### Deployment Topology Analysis
- **Backend Host**: Windows 11 host running Java 21 OpenJDK.
- **Docker Environment**: Docker Desktop running inside a WSL2 virtual machine (`docker-desktop`).
- **Daemon Container**: `cicd-buildkit-rootless` running Rootless BuildKit v0.18.2 (`1000:1000`).
- **Daemon Socket**: Linux Unix domain socket at `/run/user/1000/buildkit/buildkitd.sock` inside the rootless container filesystem.
- **Port Bindings**: `PortBindings: {}` (no host TCP port is exposed).
- **Core Virtualization Boundary**: Windows AF_UNIX cannot traverse the WSL2 9P/Plan9 filesystem boundary to open Linux AF_UNIX sockets. Netty on Windows does not support `EpollDomainSocketChannel`.

##### Evaluation of Transport Approaches
1. **Approach 1: Narrowly Scoped Unix Socket Forwarding Mechanism**:
   - *Mechanism*: A loopback forwarder bridges a local port to `/run/user/1000/buildkit/buildkitd.sock`.
   - *Limitations*: The rootless BuildKit container is minimal Alpine and lacks `socat` or an AF_UNIX-capable `nc`. Exposing an unauthenticated loopback TCP forwarder directly to BuildKit violates security constraints by allowing any local Windows process to execute unauthenticated builds.
   - *Verdict*: Rejected due to security risk and lack of container-internal forwarder binaries.
2. **Approach 2: Dedicated Authenticated gRPC Proxy ([`BuildKitAuthenticatedGrpcProxy`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitAuthenticatedGrpcProxy.java))**:
   - *Mechanism*: A dedicated in-process gRPC proxy server binds strictly to `127.0.0.1:<port>`. It requires client token authentication via `x-cicd-proxy-auth` metadata headers and strictly whitelists permitted `moby.buildkit.v1.Control` methods.
   - *Security Boundary*:
     - Token authentication enforced at the transport layer; unauthenticated calls are rejected with `UNAUTHENTICATED`.
     - Whitelisted read-only methods (`Control/Info`, `Control/DiskUsage`) interrogate the daemon via strictly scoped, auditable execution; user-supplied arguments are never passed to the shell.
     - Untrusted solve execution is gated fail-closed (`PERMISSION_DENIED`).
     - No unauthenticated TCP endpoint is exposed.
   - *Verdict*: **Selected and implemented**.
3. **Approach 3: Separately Isolated Linux-Side Client Component**:
   - *Mechanism*: Build execution is delegated to an isolated Linux microservice/worker container colocated on the Docker network, which opens `/run/user/1000/buildkit/buildkitd.sock` natively using Linux domain sockets and exposes an authenticated API to the Windows backend.
   - *Verdict*: Recommended for multi-node production architectures; deferred until dedicated multi-container orchestrations are provisioned.

#### 5. Live Java gRPC Transport Verification Evidence vs. CLI Evidence
A strict architectural distinction is established between CLI diagnostics and actual Java gRPC client communication:

##### 1. CLI Diagnostic Evidence (`buildctl` executable)
- Executed via Docker Remote API exec inside the container (`buildctl --addr unix:///... debug info`).
- Confirms internal container daemon health, socket availability (`srw-rw---- 1 user user 0 /run/user/1000/buildkit/buildkitd.sock`), and version string (`v0.18.2 e4da654b1251f91e914fab18eba33743aefd7080`).
- **Limitation**: Does not exercise the Java application's gRPC channel, Netty transport, or binary protobuf serialization.

##### 2. Genuine Java gRPC Client Evidence ([`BuildResourceLiveVerificationTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/resource/BuildResourceLiveVerificationTest.java))
The test starts [`BuildKitAuthenticatedGrpcProxy`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitAuthenticatedGrpcProxy.java) and connects [`BuildKitGrpcSolveClient`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClient.java) over a real Netty loopback TCP channel:
- **Proxy Port**: Dynamically allocated loopback port (`127.0.0.1:64262`).
- **Channel Configuration**: `ManagedChannelBuilder.forAddress("127.0.0.1", port).usePlaintext()`.
- **Authentication**: `ClientInterceptor` attaches `x-cicd-proxy-auth: <256-bit-token>`.
- **Read-Only RPC 1 (`moby.buildkit.v1.Control/Info`)**:
  - Unary call successfully executed by [`liveGrpcClient.getDaemonInfo(timeout)`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClient.java).
  - Returned official protobuf `InfoResponse`:
    - `Package`: `github.com/moby/buildkit`
    - `Version`: `v0.18.2`
    - `Revision`: `e4da654b1251f91e914fab18eba33743aefd7080`
- **Read-Only RPC 2 (`moby.buildkit.v1.Control/DiskUsage`)**:
  - Unary call successfully executed by [`liveGrpcClient.getDiskUsage(timeout)`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClient.java).
  - Returned official protobuf `DiskUsageResponse` with record metadata.
- **Unauthenticated Rejection Test**:
  - Client connecting without `x-cicd-proxy-auth` header was immediately rejected with `Status.UNAUTHENTICATED: Invalid or missing proxy authentication token`.

#### 6. Cancellation Mechanism: gRPC Stream Cancellation vs. Java Thread Interruption
A strict architectural distinction is established and documented across all components:
1. **Genuine BuildKit Solve Cancellation ([`BuildKitGrpcSolveClient`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClient.java))**:
   - Cancellation is initiated via `cancellableContext.cancel(...)` and `clientCall.cancel("...", null)`.
   - Dispatches a native HTTP/2 `RST_STREAM` frame to the BuildKit daemon.
   - Instructs BuildKit's gRPC server to cancel its server-side solve context and abort ongoing build graph execution.
   - Client confirms closure upon receiving the `onClose` callback with `Status.CANCELLED`.
2. **Simulated In-Memory Task Execution ([`DefaultBuildKitSolveClient`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/DefaultBuildKitSolveClient.java))**:
   - Executes local in-memory [`CancellableSolveTask`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/CancellableSolveTask.java) runnables via an `ExecutorService`.
   - Cancellation relies solely on Java thread interruption (`Future.cancel(true)` and `Thread.interrupt()`).
   - **Architectural Prohibition**: Thread interruption is strictly documented as simulated local cancellation and must never be represented or conflated with genuine BuildKit daemon gRPC solve cancellation.

#### 7. Isolation Between Concurrent Solve RPCs
- Active gRPC calls are stored in a thread-safe `ConcurrentHashMap<Long, ActiveGrpcCall>` keyed by platform `buildId`.
- Invoking `cancelSolve(buildId, timeout)` operates strictly on `activeCalls.get(buildId)`.
- Cancelling one solve RPC does not cancel or perturb concurrent solve RPCs.

#### 8. Critical Invariant: RPC Cancellation vs. Worker Process Termination
- **RPC Closure Does Not Prove Worker Termination**:
  Client-side gRPC stream cancellation terminates the HTTP/2 stream and stops graph scheduling inside `buildkitd`. However, containerized worker processes (`runc`) already executing inside the shared BuildKit daemon container may continue running asynchronously.
- **Fail-Closed Stoppage Verification**:
  Closing the gRPC client RPC alone does *not* prove that every worker process has stopped. The supervisor ([`BuildExecutionSupervisor.terminateAndVerifyWorker()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/resource/BuildExecutionSupervisor.java)) requires independent process evidence (verified container stoppage or registered PID ownership). If the shared container is running and no registered process IDs exist, termination remains `TERMINATION_UNCONFIRMED`, and both workspace and concurrency slot are strictly preserved.
- **In-Process gRPC Testing Scope**:
  Fake in-process gRPC server tests ([`BuildKitGrpcSolveClientTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClientTest.java)) prove client-side stream cancellation (`RST_STREAM`), listener callbacks, observer error handling (`Status.CANCELLED`), and concurrency isolation. They do not simulate Linux `runc` worker processes and must never be presented as proof of real BuildKit daemon worker process termination.

---

### 11.10 Authenticated BuildKit gRPC Proxy Security Architecture (Step 10.7.1.4.5)

To securely bridge the Windows JVM to the BuildKit daemon running inside the Docker Desktop WSL2 container without exposing an unauthenticated or externally accessible daemon port, the platform deploys an in-process loopback authenticated gRPC proxy: [`BuildKitAuthenticatedGrpcProxy`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitAuthenticatedGrpcProxy.java).

```
+-----------------------------------------------------------------------------------------+
|                                      Windows Host                                       |
|                                                                                         |
|  +-----------------------------+          gRPC Loopback           +------------------+  |
|  |   BuildKitGrpcSolveClient   |  ==============================> |  BuildKit Proxy  |  |
|  |                             |   127.0.0.1:<port>               |                  |  |
|  +-----------------------------+   Header: x-cicd-proxy-auth      +--------+---------+  |
|                                    (256-bit Bearer Token)                  |            |
+----------------------------------------------------------------------------|------------+
                                                                             | Pinned API
                                                                             | Named Pipe
                                                                             v
+-----------------------------------------------------------------------------------------+
|                            Docker Desktop Linux VM (WSL2)                               |
|                                                                                         |
|  +-----------------------------------------------------------------------------------+  |
|  | Container: cicd-buildkit-rootless (UID 1000)                                      |  |
|  | Socket: /run/user/1000/buildkit/buildkitd.sock (srw-rw----)                        |  |
|  | Pinned Commands:                                                                  |  |
|  |   - PINNED_CMD_INFO: ["buildctl", "debug", "info", "--format", "{{json .}}"]      |  |
|  |   - PINNED_CMD_DU:   ["buildctl", "du", "--verbose", "--format", "{{json .}}"]    |  |
|  +-----------------------------------------------------------------------------------+  |
+-----------------------------------------------------------------------------------------+
```

#### 1. Authentication Security & Timing Side-Channel Elimination

1. **Cryptographically Secure Token Generation**:
   - The proxy generates 256-bit entropy tokens using `java.security.SecureRandom` represented as 64-character lowercase hex strings.
   - Tokens are encapsulated in an immutable `ProxyCredentials` container alongside creation timestamp, expiration timestamp, and a precomputed SHA-256 digest (`byte[32]`).
2. **Elimination of Timing Side-Channels**:
   - Authentication tokens are verified by hashing the incoming client token with SHA-256 and performing a constant-time byte comparison against the precomputed SHA-256 digest using `MessageDigest.isEqual(computedHash, expectedHash)`.
   - Variable-length string comparison and early-exit comparisons are strictly avoided, preventing timing-based token brute-forcing.
3. **Token Leakage Prevention**:
   - Authentication tokens are strictly excluded from logging statements, error messages, and API responses.
   - The proxy `toString()` method explicitly redacts credentials, displaying only `authConfigured=true` and current port binding.
4. **Validation & Rejection Policy**:
   - Missing authentication header (`x-cicd-proxy-auth`): rejected with `Status.UNAUTHENTICATED: Missing proxy authentication token`.
   - Malformed tokens (null, empty, non-hex, or length != 64): rejected with `Status.UNAUTHENTICATED: Malformed or invalid proxy authentication token`.
   - Expired tokens: rejected with `Status.UNAUTHENTICATED: Proxy authentication token has expired`.
   - Incorrect tokens: rejected with `Status.UNAUTHENTICATED: Invalid proxy authentication token`.
5. **Token Rotation & Shutdown Invalidation**:
   - Supports atomic token rotation via `rotateAuthToken(Duration ttl)`. Upon rotation, requests with the previous token are immediately rejected.
   - Upon proxy termination (`stop()`), credentials are nullified and server channels immediately closed, invalidating all outstanding client contexts.

#### 2. Strict RPC Authorization & Method Allowlist

The proxy enforces a defense-in-depth authorization policy via `ProxySecurityInterceptor` and `fallbackHandlerRegistry`:

| Method Full Name | Policy | Response Status | Architectural Rationale |
| :--- | :--- | :--- | :--- |
| `moby.buildkit.v1.Control/Info` | **ALLOWED** | `OK` (Proto payload) | Read-only daemon inspection & liveness verification. |
| `moby.buildkit.v1.Control/DiskUsage` | **ALLOWED** | `OK` (Proto payload) | Read-only cache & storage inspection. |
| `moby.buildkit.v1.Control/Solve` | **DENIED** | `PERMISSION_DENIED` | Untrusted solve execution via proxy is strictly prohibited; solves are gated fail-closed. |
| `moby.buildkit.v1.Control/Prune` | **DENIED** | `PERMISSION_DENIED` | Uncontrolled cache pruning via proxy is prohibited. |
| `moby.buildkit.v1.Control/Status` | **DENIED** | `PERMISSION_DENIED` | Build status stream manipulation prohibited. |
| `moby.buildkit.v1.Control/Session` | **DENIED** | `PERMISSION_DENIED` | Interactive daemon session negotiation prohibited. |
| `moby.buildkit.v1.Control/ListWorkers` | **DENIED** | `PERMISSION_DENIED` | Worker management restricted. |
| `moby.buildkit.v1.Control/ListenBuildHistory` | **DENIED** | `PERMISSION_DENIED` | Build history stream inspection prohibited. |
| `moby.buildkit.v1.Control/UpdateBuildHistory` | **DENIED** | `PERMISSION_DENIED` | Build history mutation prohibited. |
| *Any Unrecognized / Arbitrary RPC* | **DENIED** | `PERMISSION_DENIED` | Handled by `fallbackHandlerRegistry`; fail-closed by default. |

- **Bypass Resistance**: Methods cannot bypass authorization through metadata variation, alternate path formats, or sub-channel routing. Unregistered service paths do not return `UNIMPLEMENTED`; they are explicitly caught by `fallbackHandlerRegistry` and rejected with `Status.PERMISSION_DENIED`.

#### 3. Network Binding & Lifecycle Hardening

1. **Exclusive Loopback Binding**:
   - The proxy utilizes `NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", desiredPort))`.
   - Wildcard (`0.0.0.0`), LAN, and external adapter bindings are strictly forbidden. Any attempt to supply a non-loopback bind address throws an immediate `SecurityException`.
2. **Ephemeral Port Allocation & Port Conflict Handling**:
   - When port `0` is specified, the OS allocates an ephemeral loopback port (`127.0.0.1:<allocatedPort>`).
   - If a requested port is already in use, `start()` throws an `IOException` and cleans up allocated resources without leaving orphan listeners.
3. **Graceful Server Lifecycle**:
   - `stop()` provides orderly shutdown (`shutdown()`), closes active Netty transports, nullifies authentication credentials, and awaits termination with timeout fallback (`shutdownNow()`).

#### 4. Docker Exec Boundary and Upstream Transport Hardening (Steps 10.7.1.4.5 – 10.7.1.4.6)

1. **Docker Engine Named Pipe Isolation**:
   - The proxy communicates with the local Docker daemon exclusively over the Windows named pipe (`npipe:////./pipe/dockerDesktopLinuxEngine`).
   - Plain remote TCP (`tcp://`) endpoints without TLS verification and certificate keys are strictly rejected at startup by [`DockerConfiguration.validateDockerEndpoint`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/DockerConfiguration.java).
   - No TCP fallback or unauthenticated endpoint is silently enabled.
2. **Container Identity & Pinned Resolution**:
   - The proxy resolves, verifies, and pins the exact 64-character container ID (`pinnedContainerId`) before every upstream operation.
   - Container names alone are never trusted:
     - If the container is replaced, recreated, or mismatched against the pinned container ID, the operation is immediately aborted with a `SecurityException`.
     - Stopped, paused, restarting, or dead containers are rejected fail-closed with `Status.UNAVAILABLE`.
3. **Cryptographic Provenance & Security Invariants Verification**:
   Before executing any upstream command, the container is audited against all mandatory security invariants:
   - **Image Tag & Digest**: Must match approved rootless releases (`BuildKitProperties.APPROVED_BUILDKIT_IMAGES`); repoDigests must match the approved upstream SHA256 digest (`BuildKitProperties.APPROVED_IMAGE_DIGESTS`). Mismatches throw `SecurityException`.
   - **Unprivileged User**: Must execute under unprivileged UID (e.g. `1000:1000`). Root user (`UID 0` or `"root"`) is strictly rejected.
   - **Runtime Restrictions**: Privileged execution (`privileged=true`), host networking (`networkMode=host`), host user namespaces (`usernsMode=host`), and unconfined security profiles (`seccomp=unconfined`, `apparmor=unconfined`) are strictly prohibited and throw `SecurityException`.
   - **Socket Isolation**: Host Docker sockets mounted via binds or volumes (`docker.sock`, `docker_engine`, `//./pipe/`) are strictly prohibited.
4. **Immutable Pinned Command Execution**:
   - Upstream execution inside `cicd-buildkit-rootless` is strictly restricted to immutable static command vectors:
     - `PINNED_CMD_INFO`: `["buildctl", "debug", "info", "--format", "{{json .}}"]`
     - `PINNED_CMD_DU`: `["buildctl", "du", "--verbose", "--format", "{{json .}}"]`
   - Strict content equality check via `Arrays.equals` is enforced. Arbitrary command arrays, user-controlled parameters, extra arguments, and shell wrappers (`sh`, `bash`, `/bin/sh`) are strictly prohibited and throw `SecurityException`.
   - Environment overrides (`envOverrides != null && !envOverrides.isEmpty()`) are strictly prohibited and throw `SecurityException`.
   - Exec operations cannot target any unverified or foreign container ID.
5. **Bounded Execution Streams & Output Protection**:
   - Standard output and error streams are captured using [`BoundedByteArrayOutputStream`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/grpc/BuildKitAuthenticatedGrpcProxy.java) capped strictly at `MAX_EXEC_OUTPUT_BYTES = 1024 * 1024` (1 MB), preventing memory exhaustion and DoS.
   - Output exceeding the quota immediately aborts execution and fails closed with `Status.RESOURCE_EXHAUSTED`.
6. **Execution Timeouts & Cancellation**:
   - Status probe execution is bounded to a maximum of 5 seconds (`timeoutSec = 5`).
   - If execution exceeds the deadline, the callback is closed and returns `Status.DEADLINE_EXCEEDED`.
   - Thread interruption cleanly aborts the exec callback and returns `Status.CANCELLED`.
7. **Frontend Isolation & Residual Risk Disclosure**:
   - **Zero Frontend Exposure**: `DockerClient` and `DockerService` are exclusively injected into backend-internal services (`DockerConfiguration`, `BuildKitRuntimeManager`, `BuildKitAuthenticatedGrpcProxy`, `BuildNetworkManager`, `BuildExecutionSupervisor`, `BuildResourceEnforcementService`, `WorkspaceTransferService`). Zero REST controllers expose raw Docker APIs or exec capabilities to frontend users.
   - **Residual Privilege Risk**: The backend JVM holds a connection to the Docker daemon over the Windows named pipe. Because the Docker daemon executes with host administrative privileges on Windows/WSL2, raw Docker API access is inherently high-privilege. Strict boundary isolation within the JVM (immutable command pinning, strict container identity verification, non-root user execution, bounded output quotas, and absence of generic exec controllers) is critical to prevent privilege escalation.

#### 5. Verification & Security Test Suite

The security guarantees of the authenticated gRPC proxy and Docker exec boundary are validated by a dedicated test suite:
- [`BuildKitDockerExecBoundarySecurityTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/grpc/BuildKitDockerExecBoundarySecurityTest.java) (20 tests, all passing):
  1. `shouldResolveAndPinValidContainerId()`: Verified resolution and atomic container ID pinning.
  2. `shouldRejectUnexpectedContainerId()`: Verified `SecurityException` when container ID differs from pinned ID.
  3. `shouldRejectRecreatedOrReplacedContainer()`: Verified rejection of swapped or recreated containers.
  4. `shouldRejectStoppedContainer()`: Verified `Status.UNAVAILABLE` when container is exited.
  5. `shouldRejectRootUser()`: Verified rejection of `root`, `0`, and `0:0`.
  6. `shouldRejectImageDigestMismatch()`: Verified rejection when image repoDigests do not match approved upstream SHA256 digest.
  7. `shouldRejectUnapprovedImage()`: Verified rejection of unapproved images.
  8. `shouldRejectPrivilegedContainer()`: Verified rejection of privileged mode.
  9. `shouldRejectHostNetworkMode()`: Verified rejection of `networkMode=host`.
  10. `shouldRejectHostUserNamespaceMode()`: Verified rejection of `usernsMode=host`.
  11. `shouldRejectHostDockerSocketMount()`: Verified rejection of host Docker socket binds.
  12. `shouldRejectUnconfinedSecurityProfile()`: Verified rejection of `seccomp=unconfined`.
  13. `shouldRejectArbitraryCommandExecution()`: Verified rejection of `cat /etc/shadow`, `sh -c whoami`, and `/bin/sh -c id`.
  14. `shouldRejectExtraArguments()`: Verified rejection of extra arguments appended to approved static vectors.
  15. `shouldRejectEnvironmentOverrides()`: Verified rejection of environment overrides.
  16. `shouldRejectExecTargetingDifferentContainer()`: Verified rejection of foreign container IDs.
  17. `shouldHandleDockerDaemonUnavailable()`: Verified `Status.UNAVAILABLE` on daemon connection failure.
  18. `shouldHandleExecTimeout()`: Verified `Status.DEADLINE_EXCEEDED` on probe timeout.
  19. `shouldEnforceOutputSizeLimit()`: Verified `Status.RESOURCE_EXHAUSTED` when output exceeds 1 MB limit.
  20. `shouldNotLeakCredentialsInToString()`: Verified tokens are redacted and never logged.
- [`BuildKitAuthenticatedGrpcProxySecurityTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/grpc/BuildKitAuthenticatedGrpcProxySecurityTest.java) (15 tests, all passing):
  - Constant-time SHA-256 token verification, rejection of missing/malformed/expired tokens, atomic rotation, method allowlist (`Info`, `DiskUsage`), denial of mutation methods (`Solve`, `Prune`, etc.) and fallback registry rejection.
- [`BuildKitGrpcSolveClientTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/grpc/BuildKitGrpcSolveClientTest.java) (12 tests, all passing):
  - Binary protobuf serialization, stream cancellation (`RST_STREAM`), error handling, and Jackson JSON wire incompatibility proof.
- **Live Container Verification ([`BuildResourceLiveVerificationTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/resource/BuildResourceLiveVerificationTest.java))**:
  - Successfully connected to live Rootless BuildKit container (`cicd-buildkit-rootless`, container ID `58f895693c1fe32077f8ff6eb5dab0eeb8c1ddd61d6b181a5443e209ab9bb4b5`).
  - Pinned exact container ID and verified rootless user (UID 1000:1000) and approved image digest (`sha256:95da4280...`).
  - Executed harmless read-only `Control/Info` and `Control/DiskUsage` RPCs via authenticated loopback proxy (`127.0.0.1:55374`), returning official protobuf response (`v0.18.2 e4da654b1251f91e914fab18eba33743aefd7080`).
- **Complete Test Suite**: All 689 platform tests pass with zero failures and zero errors.

#### 6. Step 10.7.1.4.7 Runtime Security Profiles, Complete Container Image Identity Reconciliation, and Lifecycle State Invariants

The platform enforces strict reconciliation between static container configuration, effective Linux kernel runtime security profiles, cryptographic multi-tier image identity, and container lifecycle states:

##### 1. Security-Profile Reconciliation: Three-Tier Distinction & Known Limitations (Step 10.7.1.4.8)

The platform explicitly distinguishes three separate security tiers and prohibits unevidenced non-inheritance claims:

1. **BuildKit Infrastructure Container Security**:
   - The live rootless daemon container (`cicd-buildkit-rootless`) is configured with:
     - `HostConfig.SecurityOpt`: `["seccomp=unconfined"]`
     - `AppArmorProfile`: `""` (unconfined / disabled on WSL2 Linux guest kernel)
   - **Architectural Exception Justification (Step 10.4.5)**: Under Docker Desktop WSL2, user namespace creation (`CLONE_NEWUSER`) requires `seccomp=unconfined` to permit RootlessKit to create nested user namespaces.
   - **Effective Classification**: [`BuildKitRuntimeStatus.getEffectiveSecurityProfileClassification()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeStatus.java) reports:
     ```
     INFRASTRUCTURE_UNCONFINED_EXCEPTION (seccomp=unconfined; required for RootlessKit CLONE_NEWUSER; worker security profile: UNVERIFIED)
     ```
   - **AppArmor Classification**: [`BuildKitRuntimeStatus.getEffectiveApparmorProfileClassification()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeStatus.java) reports:
     ```
     APPARMOR_UNCONFINED_OR_DISABLED (AppArmor LSM not enabled in WSL2 environment)
     ```

2. **BuildKit Worker Container Security**:
   - The worker executes inside the daemon as an internal runc OCI executor.
   - **Verification Status**: [`BuildKitRuntimeStatus.getWorkerSecurityProfileClassification()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeStatus.java) explicitly classifies worker security as:
     ```
     WORKER_SECURITY_PROFILE_UNVERIFIED (internal runc worker seccomp/apparmor filter not directly inspected at process status level)
     ```
   - The platform does not inspect `/proc/<worker-pid>/status` `Seccomp` bits directly at runtime; therefore, worker seccomp confinement cannot be claimed as verified.

3. **User Build Execution Security & Non-Inheritance Limitation**:
   - User builds run within worker tasks spawned by the internal runc executor.
   - **Strict Constraint**: The platform does **not** claim that infrastructure exceptions (`seccomp=unconfined`) are absent from user workloads without direct supporting process inspection evidence.
   - **Effective Classification**: [`BuildKitRuntimeStatus.getUserBuildSecurityProfileClassification()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeStatus.java) reports:
     ```
     USER_BUILD_SECURITY_PROFILE_UNVERIFIED (cannot verify non-inheritance of infrastructure unconfined exception without worker process evidence)
     ```
   - Untrusted builds remain disabled fail-closed (`BuildAdmissionGate.isUnlocked() == false`).

##### 2. Complete Container Image Identity Verification Chain & Configuration Digest Resolution

1. **Resolution of Configuration Digest Discrepancy (Step 10.7.1.4.8)**:
   - **Investigation**: Evaluated the two reported values:
     - Earlier: `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e`
     - Corrupted string: `sha256:9c9b8604753ba03b9b008d6c703b44b9b942e88a38ca4d5cb796245fef893a79`
   - **Cryptographic Verification**:
     - Retreived the official platform manifest descriptor from Docker Hub Registry v2 API (`moby/buildkit` manifest `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a`):
       - Config descriptor `digest`: `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e`
       - Config descriptor `size`: 3,387 bytes
     - Downloaded the exact configuration blob and recomputed SHA-256 over raw payload bytes:
       - Payload size: **3,387 bytes**
       - Calculated hash: **`9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e`** (100% exact match).
   - **Root Cause of Discrepancy**: The earlier value `sha256:9c9b86047acb...` is the genuinely verified configuration blob hash from Steps 10.4.2 and 10.4.5. The alternative string `sha256:9c9b8604753b...` was an inadvertent typo introduced during markdown documentation generation in Step 10.7.1.4.7 and has been corrected.

2. **Reconciled Cryptographic Identity Matrix**:

| Identity Layer | Artifact Identifier | Expected / Live Verified Value | Verification Mechanism |
|---|---|---|---|
| **Container Image Reference** | `container.Config.Image` | `moby/buildkit:v0.18.2-rootless@sha256:95da4280...` | Pinned image repository tag and digest validation |
| **Container Image ID** | `container.Image` | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | Checked against inspected image ID in runtime & proxy |
| **Inspected Image ID** | `imageInspect.Id` | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` | Docker containerd snapshotter image configuration store |
| **Repository Digests** | `imageInspect.RepoDigests` | `["moby/buildkit@sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593"]` | Matched against approved upstream registry digests |
| **OCI Multi-Arch Index Digest** | Upstream Index Descriptor | `sha256:95da42806e4e3e3d3cb72f84286446ab5aa60e9c69c521e8b4c72d0c283b4593` (`application/vnd.oci.image.index.v1+json`) | Verified against `BuildKitProperties.APPROVED_IMAGE_DIGESTS` |
| **Platform Manifest Digest** | `linux/amd64` Manifest | `sha256:5ce00e2fda9c4d6972e548158a96b8e493097fedf43542458e121a5bfa00141a` (`application/vnd.oci.image.manifest.v1+json`) | Verified against `BuildKitProperties.getPlatformManifestDigest(...)` |
| **Image Config Blob Hash** | Manifest `.config.digest` | `sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e` (`application/vnd.oci.image.config.v1+json`) | Verified against `BuildKitProperties.APPROVED_CONFIG_DIGESTS` |

- **Structural Invariant**: In Docker Desktop 28.3.2 with containerd snapshotter, `container.Image` equals `imageInspect.Id` equals the OCI index digest (`sha256:95da4280...`). The platform strictly separates the multi-arch index digest from the child platform manifest digest (`sha256:5ce00e2f...`), the leaf config blob hash (`sha256:9c9b86047acb...`), and the local storage ID. Comparing index digests directly against platform manifests as string equals is invalid; the platform validates each descriptor against its appropriate catalog tier and ensures container `.Image` matches `imageInspect.Id`. Mismatches throw `SecurityException` in the proxy and fail closed with `UNVERIFIED` in the runtime manager.

##### 3. Container Exit Code 1 RootlessKit SIGTERM Analysis & Lifecycle State Reporting

1. **RootlessKit Termination Behavior**:
   - When the host Docker daemon or runtime manager stops `cicd-buildkit-rootless`, Docker sends `SIGTERM` to PID 1 (`rootlesskit`).
   - RootlessKit delivers the signal to child `buildkitd` (PID 2).
   - `buildkitd` catches `SIGTERM` and logs:
     ```text
     time="2026-11-03T16:57:40Z" level=info msg="stopping server"
     buildkitd: got 1 SIGTERM/SIGINTs, forcing shutdown
     ```
   - `buildkitd` exits with code 1 upon forced SIGTERM shutdown.
   - RootlessKit records the child's exit and propagates exit code 1 to the host container state:
     ```text
     [rootlesskit:child ] error: command [buildkitd] exited: exit status 1
     [rootlesskit:parent] error: child exited: exit status 1
     ```
   - **Classification**: Exit code 1 is the standard, documented termination behavior of RootlessKit with `buildkitd` v0.18.2 on `SIGTERM`. It does not represent an abnormal crash, panic, or unhandled exception.
2. **Accurate Lifecycle State Reporting**:
   - **`STOPPED`**: When the container exists in Docker but `State.Running == false`, [`BuildKitRuntimeManager.getStatus()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeManager.java) immediately reports state `STOPPED` (`available: false`, `isHealthy(): false`) and annotates evidence with `exitCode: 1 (known RootlessKit SIGTERM shutdown behavior)`. It never misreports an exited container as `RUNNING` or `OFFLINE`, nor does it attempt to query live process diagnostics on a stopped container.
   - **`OFFLINE`**: Reported when the container does not exist or the Docker daemon is disconnected.
   - **`RUNNING` / `HEALTHY`**: Reported only when the container is running, image provenance is verified, and user namespace/worker diagnostics are fully verified.
3. **Non-Interference Guarantee**:
   - The loopback proxy (`BuildKitAuthenticatedGrpcProxy`) lifecycle is completely decoupled from the shared BuildKit daemon container lifecycle. Invoking `proxy.start()` or `proxy.stop()` never stops, kills, or restarts the container.
   - Application shutdown stops only the specifically managed `cicd-buildkit-rootless` container and never stops or modifies unrelated containers.

##### 4. Step 10.7.1.4.7 - 10.7.1.4.8 Verification Suite

The reconciliation rules, image identity verification, and lifecycle invariants are verified by [`BuildKitRuntimeReconciliationTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/BuildKitRuntimeReconciliationTest.java) (11 tests, all passing):
1. `shouldReportUnconfinedInfrastructureSecurityProfileAccurately`: Confirms accurate classification of `INFRASTRUCTURE_UNCONFINED_EXCEPTION` versus `DOCKER_DEFAULT`.
2. `shouldRejectImageIdAndConfigurationDigestMismatch`: Confirms container image ID divergence against inspected image ID fails closed as `UNVERIFIED`.
3. `shouldRejectWrongPlatformManifest`: Confirms unapproved repository digests produce `MISMATCH`.
4. `shouldRejectContainerImageReplacementInProxy`: Confirms proxy rejects replaced container images with `SecurityException`.
5. `shouldVerifyProxyShutdownDoesNotStopBuildKitContainer`: Confirms proxy stop never invokes container termination APIs.
6. `shouldHandleRootlessKitShutdownExitCodeOneGracefully`: Confirms exit code 1 is reported as `STOPPED` with RootlessKit SIGTERM explanation.
7. `shouldAccuratelyReportStoppedVersusHealthyState`: Confirms strict distinction between `STOPPED`, `OFFLINE`, and `HEALTHY` runtime states.
8. `shouldRejectConfigurationDigestMismatch`: Confirms genuine configuration blob hash (`sha256:9c9b86047acb...`) vs. corrupted string rejection.
9. `shouldDistinguishPlatformManifestAndConfigDigestRelationship`: Confirms OCI index, platform manifest, config blob, and runtime image ID are verified as distinct objects.
10. `shouldReportMissingAppArmorEvidenceAccurately`: Confirms accurate reporting of disabled AppArmor LSM in WSL2 environments.
11. `shouldClassifyWorkerAndUserBuildSecurityProfilesAsUnverified`: Confirms worker and user build security profiles are explicitly classified as unverified.

##### 5. Step 10.7.1.4.9 BuildKit Worker Security Configuration and Kernel Capability Audit

A comprehensive read-only security capability audit of the Docker Desktop WSL2 guest kernel and BuildKit v0.18.2 worker configuration was performed to verify isolation boundaries without executing untrusted builds:

1. **WSL2 Guest Kernel Security Capabilities Audit**:
   - **Kernel Version**: Inspected via `uname -a` and `/proc/version`:
     ```text
     Linux docker-desktop 6.6.87.2-microsoft-standard-WSL2 #1 SMP PREEMPT_DYNAMIC Thu Jun 5 18:30:46 UTC 2025 x86_64 Linux
     ```
     Classified as **`CONFIGURATION_VERIFIED`**.
   - **Linux Security Modules (LSM)**: Checked `/sys/kernel/security/lsm`: file does not exist (LSM securityfs inspection interface unavailable). The absence of this pseudo-file indicates that the securityfs inspection interface is unavailable for interrogation; it does **not** prove that all Linux Security Modules are unsupported by the kernel. Classified as **`UNVERIFIED`** (unavailable diagnostic evidence vs. verified absence of enforcement).
   - **AppArmor LSM**:
     - Kernel config compiled with `CONFIG_SECURITY_APPARMOR=y`.
     - However, `/sys/module/apparmor/parameters/enabled` reports `N`.
     - `/sys/kernel/security/apparmor` does not exist; kernel command line (`/proc/cmdline`) does not enable AppArmor at boot.
     - Classified as **`UNSUPPORTED_BY_ENVIRONMENT`** (supported by verified affirmative evidence of absence of enforcement: compiled in via `CONFIG_SECURITY_APPARMOR=y`, confirmed disabled via `parameters/enabled = N`, and securityfs directory absent). Neither Docker daemon nor BuildKit can enforce AppArmor profiles in this environment.
   - **Seccomp BPF Support**:
     - `/proc/config.gz` confirms `CONFIG_SECCOMP=y` and `CONFIG_SECCOMP_FILTER=y`.
     - Kernel supports BPF syscall filtering, but the infrastructure daemon container operates with `seccomp=unconfined`.
     - Classified as **`CAPABILITY_AVAILABLE_NOT_ENFORCED`**.
   - **User and PID Namespaces**:
     - `/proc/config.gz` confirms `CONFIG_USER_NS=y`.
     - `/proc/sys/user/max_user_namespaces` is set to `30325`.
     - Unprivileged user namespace cloning is enabled and verified active under rootless UID 1000 (`RootlessKit`).
     - Classified as **`ENFORCEMENT_VERIFIED`**.
   - **Cgroup v2**:
     - `/sys/fs/cgroup/cgroup.controllers` exposes controllers: `cpuset cpu io memory hugetlb pids rdma`.
     - Mounted as unified `cgroup2` hierarchy on `/sys/fs/cgroup`.
     - Classified as **`ENFORCEMENT_VERIFIED`**.

2. **BuildKit v0.18.2 Worker Security Configuration Audit**:
   - Inspected live worker configuration via `buildctl --addr unix:///run/user/1000/buildkit/buildkitd.sock debug workers -v`:
     ```text
     ID: ml8kt1kbhuhqk4mc7cknip8qy
     BuildKit: github.com/moby/buildkit v0.18.2 e4da654b1251f91e914fab18eba33743aefd7080
     Platforms: linux/amd64,linux/amd64/v2,linux/amd64/v3,linux/arm64,linux/riscv64,linux/ppc64le,linux/s390x,linux/386,linux/arm/v7,linux/arm/v6
     Labels:
       org.mobyproject.buildkit.worker.executor: oci
       org.mobyproject.buildkit.worker.snapshotter: overlayfs
       org.mobyproject.buildkit.worker.oci.process-mode: sandbox
       org.mobyproject.buildkit.worker.network: host
       org.mobyproject.buildkit.worker.selinux.enabled: false
     ```
   - **Executor**: Internal `runc` OCI executor (`org.mobyproject.buildkit.worker.executor=oci`).
   - **Process Mode**: `sandbox` (`org.mobyproject.buildkit.worker.oci.process-mode=sandbox`), which isolates worker tasks in distinct namespaces and applies `no_new_privs`.
   - **Worker Seccomp Capability**: runc supports seccomp filtering internally, but because the infrastructure container runs with `seccomp=unconfined`, worker seccomp capability is classified as **`CAPABILITY_AVAILABLE_NOT_ENFORCED`**.
   - **Worker Runtime Seccomp Enforcement**: Verifying active BPF filtering requires inspecting `/proc/<worker-pid>/status` `Seccomp` bitmask during active containerized solve operations. Because executing builds is prohibited during this audit pass, worker runtime enforcement is strictly classified as **`UNVERIFIED`**.
   - **Worker AppArmor**: AppArmor profiles cannot be applied by BuildKit workers in this environment due to missing kernel LSM support. Classified as **`UNSUPPORTED_BY_ENVIRONMENT`**.

3. **Kernel Security Capability Classification Matrix**:

| Capability Key | Capability Name | Classification | Evidence Source |
|---|---|---|---|
| `WSL2_KERNEL_VERSION` | WSL2 Linux Kernel Version | `CONFIGURATION_VERIFIED` | `uname -a`: `Linux docker-desktop 6.6.87.2-microsoft-standard-WSL2` |
| `GLOBAL_LSM_INTERFACE` / `WSL2_LSM_CONFIG` | Linux Security Modules Interface | `UNVERIFIED` | `/sys/kernel/security/lsm` absent (securityfs inspection interface unavailable; active LSM list cannot be inferred) |
| `HOST_APPARMOR_LSM` / `WSL2_APPARMOR_SUPPORT` | AppArmor Security Framework | `UNSUPPORTED_BY_ENVIRONMENT` | `CONFIG_SECURITY_APPARMOR=y`, `/sys/module/apparmor/parameters/enabled: N`, `/sys/kernel/security/apparmor: absent` (verified absence of enforcement) |
| `HOST_SECCOMP_SUPPORT` / `WSL2_SECCOMP_SUPPORT` | Kernel Seccomp BPF Syscall Filtering | `CAPABILITY_AVAILABLE_NOT_ENFORCED` | `/proc/config.gz`: `CONFIG_SECCOMP=y`, `CONFIG_SECCOMP_FILTER=y`; container unconfined |
| `USER_NAMESPACE_SUPPORT` / `WSL2_USER_NAMESPACES` | User Namespace Capability | `ENFORCEMENT_VERIFIED` | `CONFIG_USER_NS=y`, `max_user_namespaces: 30325`, active RootlessKit UID 1000 |
| `CGROUP_V2_SUPPORT` / `WSL2_CGROUP_V2` | Cgroup v2 Unified Hierarchy | `ENFORCEMENT_VERIFIED` | `/sys/fs/cgroup/cgroup.controllers`: `cpuset cpu io memory hugetlb pids rdma` |
| `BUILDKIT_WORKER_EXECUTOR` | BuildKit OCI Worker Executor | `CONFIGURATION_VERIFIED` | `buildctl debug workers -v`: `executor: oci`, `snapshotter: overlayfs`, `process-mode: sandbox` |
| `WORKER_SECCOMP_CAPABILITY` / `BUILDKIT_WORKER_SECCOMP` | Worker Seccomp Isolation Capability | `CAPABILITY_AVAILABLE_NOT_ENFORCED` | runc OCI sandbox mode supports seccomp with `no_new_privs`, but filter active status is unverified |
| `WORKER_RUNTIME_SECCOMP_ENFORCEMENT` / `BUILDKIT_WORKER_RUNTIME_ENFORCEMENT` | Worker Runtime Seccomp Enforcement | `UNVERIFIED` | Direct `/proc/<pid>/status` bitmask inspection requires active build solve, which is strictly prohibited |
| `USER_WORKLOAD_NON_INHERITANCE` | User Workload Privilege Non-Inheritance | `UNVERIFIED` | Absence of process-level sampling of active user build steps |

4. **Fail-Closed Admission Gate Lock Invariant**:
   - [`KernelSecurityCapabilityReport.isMandatoryControlsVerified()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/KernelSecurityCapabilityReport.java) evaluates to **`false`**.
   - Mandatory worker runtime controls remain in `UNVERIFIED` state.
   - Consequently, [`BuildAdmissionGate.evaluateAdmission()`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/main/java/com/platform/cicd/docker/buildkit/BuildAdmissionGate.java) remains locked fail-closed (`isUnlocked() == false`, rejecting admission with `SECURITY_PROFILE_UNVERIFIED`).
   - Claims that worker tasks are hardened or immune to infrastructure container exceptions are explicitly prevented from bypassing admission checks.

5. **Step 10.7.1.4.9 Verification Suite**:
   Verified by [`KernelSecurityCapabilityAuditTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/KernelSecurityCapabilityAuditTest.java) (8 tests, all passing):
   1. `shouldDetectMissingKernelSecurityCapabilityEvidence`: Confirms querying missing capability returns `UNVERIFIED`.
   2. `shouldClassifyGlobalLsmAsUnverifiedWhenSecurityfsInterfaceIsUnavailable`: Confirms global LSM is classified as `UNVERIFIED` due to unavailable securityfs interface, distinct from `UNSUPPORTED_BY_ENVIRONMENT`.
   3. `shouldAccuratelyDistinguishAppArmorUnavailableVersusEnabled`: Confirms AppArmor is classified as `UNSUPPORTED_BY_ENVIRONMENT` supported by affirmative evidence (`CONFIG_SECURITY_APPARMOR=y`, `parameters/enabled = N`, securityfs absent).
   4. `shouldPreventInferringAllLsmsUnsupportedSolelyFromMissingSecurityfsFile`: Confirms regression guard rejects attempting to claim `UNSUPPORTED_BY_ENVIRONMENT` from missing `/sys/kernel/security/lsm` alone.
   5. `shouldDistinguishSeccompAvailableFromWorkerEnforcementUnverified`: Confirms kernel Seccomp availability (`CAPABILITY_AVAILABLE_NOT_ENFORCED`) vs worker runtime enforcement (`UNVERIFIED`).
   6. `shouldHandleWorkerSecurityConfigurationUnavailable`: Confirms unready worker diagnostics are safely handled as unverified.
   7. `shouldRejectIncorrectClaimsOfWorkerLevelEnforcement`: Confirms unconfined infrastructure cannot assert worker-level enforcement without process evidence.
   8. `shouldEnforceFailClosedAdmissionWhenMandatoryControlsAreUnverified`: Confirms `BuildAdmissionGate` remains locked fail-closed (`LOCKED`), blocking untrusted builds.

##### 6. Step 10.7.1.4.10 - 10.7.1.4.11 BuildKit v0.18.2 OCI/runc Worker Runtime Security Configuration Evidence Audit

A focused, read-only evidence audit of the actual OCI/runc worker runtime security configuration in BuildKit v0.18.2 (`cicd-buildkit-rootless`) was conducted without initiating build workloads:

1. **Installed runc Version, Build Metadata, & Source-to-Binary Correspondence**:
   - Inspected `/usr/bin/buildkit-runc -v` inside the container:
     ```text
     runc version unknown
     spec: 1.2.0
     go: go1.23.4
     libseccomp: 2.5.5
     ```
   - Binary string / Go module inspection:
     - `/usr/bin/buildkit-runc`: compiled from `github.com/opencontainers/runc (devel)` with Go 1.23.4 and dependencies `libseccomp-golang v0.10.0`, `gocapability v0.0.0-20200815063812-42c35b437635`.
     - `/usr/bin/buildkitd`: compiled from `github.com/moby/buildkit (devel)` commit `e4da654b1251f91e914fab18eba33743aefd7080`.
   - **Crucial Limitation**: Because `/usr/bin/buildkit-runc` reports `runc version unknown` and the exact matching source tree is absent from disk, **exact source-to-binary correspondence cannot be established**. Generic defaults from the OCI specification, libseccomp linkage, or upstream runc repositories must **not** be inferred or claimed as verified defaults.

2. **Effective Worker Configuration on Disk & Origin of Settings**:
   - Configuration files on disk (`/etc/buildkit/buildkitd.toml` and `/home/user/.config/buildkit/buildkitd.toml`): **Absent**.
   - No OCI `config.json` bundle or `seccomp.json` exists on disk (the `/home/user/.local/share/buildkit/runc-overlayfs/executor/` directory contains 0 container specs).
   - Worker diagnostics (`buildctl debug workers -v`):
     - Executor: `oci` (`org.mobyproject.buildkit.worker.executor=oci`)
     - Snapshotter: `overlayfs` (`org.mobyproject.buildkit.worker.snapshotter=overlayfs`)
     - Process mode: `sandbox` (`org.mobyproject.buildkit.worker.oci.process-mode=sandbox`)
     - Network: `host` (`org.mobyproject.buildkit.worker.network=host`)
     - SELinux: `false` (`org.mobyproject.buildkit.worker.selinux.enabled=false`)

3. **Three-Tier Evaluation of Specific Worker Runtime Security Claims**:

| Security Claim | 1. Source / Compiled-Default Evidence | 2. Effective Configuration Evidence | 3. Live Runtime Enforcement Evidence | Overall Classification | Missing Evidence for Verification |
|---|---|---|---|---|---|
| **Default seccomp profile generation** | `UNVERIFIED` | `UNVERIFIED` | `UNVERIFIED` | **`UNVERIFIED`** | Matching source tree absent; `runc version unknown`; no `seccomp.json` on disk; zero active worker process `/proc/<pid>/status` bitmask sampling. |
| **Default Linux capability dropping** | `UNVERIFIED` | `UNVERIFIED` | `UNVERIFIED` | **`UNVERIFIED`** | Binary dependencies include `gocapability`, but specific drop filters unproven; no `config.json` on disk; zero active worker capability bitmask sampling. |
| **Masked & read-only OCI paths** | `UNVERIFIED` | `UNVERIFIED` | `UNVERIFIED` | **`UNVERIFIED`** | Inferred generic OCI runtime-spec paths disallowed; no on-disk spec; zero active worker `/proc/<pid>/mountinfo` sampling. |
| **`no_new_privs` in sandbox mode** | `UNVERIFIED` | `UNVERIFIED` | `UNVERIFIED` | **`UNVERIFIED`** | Worker label `process-mode: sandbox` verified, but binary mapping to `NoNewPrivileges=true` unproven; zero active worker `NoNewPrivs` sampling. |
| **`security.insecure` entitlement defaults** | `UNVERIFIED` | `CONFIGURATION_VERIFIED` (`buildkitd --help`, `/proc/33/cmdline`) | `UNVERIFIED` | **`CONFIGURATION_VERIFIED`** (Command-line / Config evidence) / **`UNVERIFIED`** (Source & Worker runtime) | Daemon invocation `/proc/33/cmdline` verified to omit `--allow-insecure-entitlement`, and `buildkitd --help` documents opt-in requirement (command-line/configuration evidence only; source-code evidence is `UNVERIFIED`). Omission of the flag does NOT prove worker runtime rejection (`UNVERIFIED`). |
| **AppArmor profile enforcement** | `UNSUPPORTED_BY_ENVIRONMENT` | `UNSUPPORTED_BY_ENVIRONMENT` | `UNSUPPORTED_BY_ENVIRONMENT` | **`UNSUPPORTED_BY_ENVIRONMENT`** | Affirmative evidence: WSL2 kernel disables AppArmor (`parameters/enabled: N`, `security/apparmor: absent`). |

4. **Distinction Between Configuration and Runtime Enforcement**:
   - Process inspection (`ps aux` in container):
     ```text
     PID   USER     TIME  COMMAND
         1 user      0:00 rootlesskit buildkitd
        15 user      0:00 /proc/self/exe buildkitd
        33 user      0:00 buildkitd
     ```
   - **Observation**: Zero worker execution processes are currently running in the container.
   - **Architectural Rule**: The presence of compiled-in dependencies, spec templates, or daemon CLI flags does **not** constitute active worker runtime enforcement. In the absence of an active worker execution process, runtime enforcement across all worker controls is strictly classified as **`UNVERIFIED`**.

5. **Step 10.7.1.4.10 - 10.7.1.4.11 Verification Suite**:
   Verified by [`BuildKitWorkerOciSecurityAuditTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/buildkit/BuildKitWorkerOciSecurityAuditTest.java) (6 tests, all passing):
   1. `shouldInspectInstalledRuncVersionAndOciConfiguration`: Confirms `buildkit-runc` path, spec 1.2.0, libseccomp 2.5.5, and `runc version unknown` report.
   2. `shouldDistinguishThreeEvidenceTiersForOciDefaults`: Confirms three-tier separation and `UNVERIFIED` status for seccomp, capabilities, masked paths, and `no_new_privs`.
   3. `shouldRejectExactSourceToBinaryCorrespondenceClaimsWhenRuncVersionIsUnknown`: Regression guards rejecting claims of `CONFIGURATION_VERIFIED` for source defaults when `runc version unknown` is reported, and preventing command-line observations (`buildkitd --help`, `/proc/33/cmdline`) from being represented as source-code verification.
   4. `shouldRejectClaimingVerifiedEnforcementWhenWorkerProcessIsAbsent`: Regression guard rejecting claims of `ENFORCEMENT_VERIFIED` across all worker controls when worker execution processes are absent.
   5. `shouldVerifyBuildAdmissionGateRemainsLocked`: Confirms `BuildAdmissionGate` remains locked fail-closed (`LOCKED`).
   6. `shouldIntegrateOciEvidenceWithRuntimeStatus`: Confirms integration with `BuildKitRuntimeStatus`.

- **Complete Test Suite**: All 703 platform tests pass with zero failures and zero errors.

##### 7. Step 10.7.1.4.12 BuildAdmissionGate Consolidated Security Decision Path & Control Matrix Audit

A comprehensive, end-to-end security audit was conducted across the entire `BuildAdmissionGate` decision path. Every mandatory security control was traced from its raw evidence source through intermediate diagnostic report models to the final platform admission decision.

```
+-----------------------------------------------------------------------------------------------------------------+
|                                           RAW EVIDENCE SOURCES                                                  |
| - Docker Daemon Inspect (Named Pipe)         - OCI Manifests / Registry Digests - /proc/config.gz & securityfs  |
| - Container cgroup v2 Controllers            - /proc/<pid>/uid_map & gid_map    - /proc/33/cmdline & help text  |
| - Network Bridge & Egress Filters            - Local Workspace Tar Stream       - gRPC Proxy Bearer Token       |
+-----------------------------------------------------------------------------------------------------------------+
                                                       |
                                                       v
+-----------------------------------------------------------------------------------------------------------------+
|                                       INTERMEDIATE REPORT MODELS                                                |
| - BuildKitImageProvenanceReport              - UserNamespaceEvidence            - BuildKitWorkerEvidence        |
| - KernelSecurityCapabilityReport             - BuildKitWorkerOciEvidence        - BuildNetworkPolicyStatus      |
| - BuildResourceAuditReport                   - WorkspaceArchiveResult           - Proxy Token & Allowlist       |
+-----------------------------------------------------------------------------------------------------------------+
                                                       |
                                                       v
+-----------------------------------------------------------------------------------------------------------------+
|                                 CONSOLIDATED ADMISSION EVALUATOR                                                |
|                   BuildKitRuntimeStatus.getAdmissionBlockers() / isFullyVerifiedForAdmission()                  |
| - Evaluates all 7 control domains                                                                               |
| - Enforces evidence freshness (< 15 min; checkedAt != null)                                                     |
| - Detects and rejects contradictory evidence (mismatch, conflicting security profile claims)                    |
| - Prohibits configuration-only observations from satisfying runtime-enforcement requirements                    |
+-----------------------------------------------------------------------------------------------------------------+
                                                       |
                                                       v
+-----------------------------------------------------------------------------------------------------------------+
|                                          BUILD ADMISSION GATE                                                   |
|                                        BuildAdmissionGate.java                                                  |
| - State: LOCKED (Fail-Closed)                                                                                   |
| - Reason: "Build admission locked due to unverified mandatory security controls: [Blockers...]"                 |
+-----------------------------------------------------------------------------------------------------------------+
           |                    |                    |                    |                    |
           v                    v                    v                    v                    v
  [Startup Recovery]    [Manual Triggers]    [Webhook Triggers]   [Async Workers]      [Solve Clients]
  StartupListener       BuildService         GithubWebhookService BuildExecutionWorker GrpcSolveClient
  (performInspection)   (createBuild)        (processWebhook)     (processPending)     (submitSolveRpc)
       [BLOCKED]            [BLOCKED]            [BLOCKED]            [BLOCKED]            [BLOCKED]
```

###### Consolidated Mandatory Security Control Matrix

| Control Domain | Evidence Source | Report Model | Status in Current Environment | Admission Decision Connection |
|---|---|---|---|---|
| **1. Rootless Runtime Identity & Provenance** | Container inspect (`Config.User`, `Image`), local image inspect (`RepoDigests`), OCI index / platform manifest config digest (`sha256:9c9b86047acb0d4ce54efae7ec79cceec81e1bdaf53071efe294d4988528856e`), RootlessKit UID/GID maps (`/proc/<pid>/uid_map`). | `BuildKitImageProvenanceReport`, `UserNamespaceEvidence`, `RootlessExecutionEvidence` | **`VERIFIED`** (Identity & Provenance) / **`EXCEPTION`** (Supervisor `seccomp=unconfined` required for `CLONE_NEWUSER`). | Evaluated in gate: `provenanceReport.isFullyVerified()` and `userNamespaceEvidence.isFullyVerified()`. Multi-arch index digest (`sha256:95da4280...`), platform manifest digest (`sha256:5ce00e2f...`), and leaf config blob hash (`sha256:9c9b86047acb...`) are distinct objects. Missing report, digest mismatch, or unconfined profile keeps gate **`LOCKED`**. |
| **2. Worker OCI Runtime Security** | Container process table (`/proc/33/cmdline`), `buildkitd --help`, `/usr/bin/buildkit-runc -v` (`runc version unknown`), OCI container specs. | `BuildKitWorkerOciEvidence` | **`CONFIGURATION_VERIFIED`** (CLI flag `--allow-insecure-entitlement` omitted) / **`UNVERIFIED`** (Worker runtime seccomp, capability drop, masked paths, `no_new_privs`, and insecure entitlement rejection). | Evaluated in gate: `workerOciEvidence.isFullyVerified()`. Because worker execution process is absent and runtime enforcement across all 5 worker controls is `UNVERIFIED`, gate is **`LOCKED`**. |
| **3. Kernel Security Capabilities** | WSL2 Linux kernel `/proc/version`, `/proc/config.gz`, `/sys/kernel/security/lsm` (absent), `/sys/module/apparmor/parameters/enabled` (`N`), `/sys/fs/cgroup`. | `KernelSecurityCapabilityReport` | **`VERIFIED`** (User namespaces, cgroups v2, kernel seccomp) / **`UNSUPPORTED_BY_ENVIRONMENT`** (Host AppArmor disabled `enabled=N`) / **`UNVERIFIED`** (LSM securityfs unavailable). | Evaluated in gate: `kernelSecurityReport.isMandatoryControlsVerified()`. AppArmor being `UNSUPPORTED_BY_ENVIRONMENT` and LSM being uninspectable keeps gate **`LOCKED`**. |
| **4. Network Egress Isolation** | Docker bridge inspect (`docker network inspect bridge`), `BuildNetworkEgressProperties`, `BuildNetworkEgressValidator`. | `BuildNetworkPolicyStatus`, `BuildNetworkControl` | **`CONFIGURED_PENDING_RUNTIME_ENFORCEMENT`** (Bridge isolated, ICC disabled; host iptables / packet filtering pending; `buildExecutionPermitted = false`). | Evaluated in gate: `networkPolicyStatus.isBuildExecutionPermitted()`. Pending runtime packet filtering keeps gate **`LOCKED`**. |
| **5. Workspace Isolation & Transfer Safety** | `WorkspaceArchiveValidator`, `WorkspaceTransferProperties`, `WorkspaceTransferService`, `WorkspaceStartupCleanupListener`. | `WorkspaceArchiveResult`, `WorkspaceTransferResult` | **`SAFEGUARDS_VERIFIED_WITH_RESIDUAL_RISKS`** (Archive path traversal prevention, symlink containment, 500MB / 10k file bounds, and startup cleanup verified; shared UID 1000 ancestor replacement and cleanup TOCTOU remain residual risks). | Complete tenant workspace isolation is **not** claimed on a shared daemon. Preserves production recommendation: Dedicated per-tenant or per-build BuildKit daemons are required for true multi-tenant workspace isolation. Missing transfer safeguards or stale artifacts keep gate **`LOCKED`**. |
| **6. Resource Limits & Execution Termination** | Container cgroup v2 probe (`cpu.max`, `memory.max`, `pids.max`), `DockerResourceLimits`, `BuildConcurrencyLimiter`, `BuildExecutionSupervisor`. | `BuildResourceAuditReport`, `ResourceEnforcementState`, `WorkerTerminationResult` | **`AGGREGATE_LIMITS_VERIFIED`** / **`PER_BUILD_UNENFORCED`** / **`DISK_QUOTA_UNAVAILABLE`** / **`TERMINATION_UNVERIFIED`** (Cgroup v2 hardware quotas apply to aggregate container; concurrency is process-local and single-instance; disk quotas unavailable; genuine solve cancellation/worker termination unverified). | Evaluated during startup recovery and execution; concurrency exhaustion or DB query failure locks gate fail-closed (`LOCKED`). HTTP closure, thread interruption, or exit code 137 alone do not prove worker termination or OOM. |
| **7. Docker Daemon & gRPC Proxy Security** | Windows named pipe `//./pipe/docker_engine`, `BuildKitAuthenticatedGrpcProxy`. | Bearer token authentication, method allowlist, static command vectors. | **`PROXY_HARDENED_INFRASTRUCTURE_PRIVILEGED`** (Verified loopback `127.0.0.1`, constant-time token comparison, allowlist permitting only `Control/Info` and `Control/DiskUsage`, static vector pinning; Docker API access remains a privileged infrastructure boundary). | Proxy hardening shields the platform from unauthorized external gRPC calls, but does not remove or diminish the host Docker daemon's authority over the named pipe. Disconnected Docker pipe, unauthenticated requests, or disallowed methods keep gate **`LOCKED`**. |

###### Universal Build-Entry Path Interception Matrix

All eight logical entry categories (encompassing nine concrete execution entry paths, grouping push and pull-request webhooks under the Webhook Ingress category) are intercepted by `BuildAdmissionGate`:

| Build-Entry Path | Interception Point | Mechanism | Gate Locked Behavior |
|---|---|---|---|
| **1. Application Startup** | `BuildConcurrencyStartupRecoveryListener.performStartupRecoveryAndRuntimeInspection()` | Evaluates DB reservations + all 7 security control domains via `status.getAdmissionBlockers()`. | Detects live environment blockers (worker OCI unverified, AppArmor unsupported, packet filtering pending) and transitions gate to **`LOCKED`**. |
| **2. Scheduler Dispatch Cycle** | `BuildExecutionWorker.runDispatchCycle()` | Polls `admissionGate.isAdmittingBuilds()`. | Defers execution cycle; no pending builds are discovered or triggered. |
| **3. Manual Build Trigger** | `BuildService.createBuild(userId, pipelineId, ...)` | Calls `admissionGate.checkAdmission("pipeline-" + pipelineId)`. | Throws `BuildAdmissionRejectedException`; no build record is created in the database. |
| **4a. Webhook Push Trigger** | `GithubWebhookService.handlePushEvent(...)` | Invokes `buildService.createBuild(...)`. | Throws `BuildAdmissionRejectedException`; delivery marked `ADMISSION_BLOCKED`; zero builds created. |
| **4b. Webhook Pull-Request Trigger** | `GithubWebhookService.handlePullRequestEvent(...)` | Invokes `buildService.createBuild(...)`. | Throws `BuildAdmissionRejectedException`; delivery marked `ADMISSION_BLOCKED`; zero builds created. |
| **5. Asynchronous Worker Execution** | `BuildExecutionWorker.processPendingBuild(userId, buildId)` | Checks `admissionGate.isAdmittingBuilds()`. | Aborts worker task; logs warning; never calls `jenkinsService.triggerPlatformBuild`. |
| **6. Jenkins Platform Trigger** | `JenkinsService.triggerPlatformBuild(userId, buildId, ...)` | Calls `admissionGate.checkAdmission("jenkins-build-" + buildId)`. | Throws `BuildAdmissionRejectedException` before atomic claim or Jenkins network request. |
| **7. Direct gRPC Solve Client** | `BuildKitGrpcSolveClient.submitSolveRpc(session, request, ...)` | Calls `admissionGate.checkAdmission("grpc-solve-build-" + buildId)`. | Throws `BuildAdmissionRejectedException`; no gRPC `moby.buildkit.v1.Control/Solve` RPC is sent. |
| **8. Local Solve Client** | `DefaultBuildKitSolveClient.submitSolve(session, task)` | Calls `admissionGate.checkAdmission("local-solve-build-" + buildId)`. | Throws `BuildAdmissionRejectedException`; task is not submitted to thread pool. |

> [!NOTE]
> **Webhook Ingress Auditability & Transaction Boundaries**:
> Webhook delivery records (`WebhookDelivery`) and raw request bodies (`WebhookPayload`) are durably stored via `Propagation.REQUIRES_NEW` to preserve verified webhook receipt and retained audit evidence. Because the original HMAC signature header (`X-Hub-Signature-256`) is verified in memory upon ingress and not permanently stored, this retained evidence represents verified webhook receipt and retained audit evidence rather than independently verifiable cryptographic proof. Webhook delivery deduplication is maintained, and genuine admission gate blocks return HTTP 200 with status `ADMISSION_BLOCKED` to prevent external webhook retry storms while keeping build creation strictly locked. Unrelated failures (e.g. database exceptions or general runtime errors) transition the delivery to `FAILED` and are not mislabeled as admission blocks.

###### Core Architectural Invariants Enforced

1. **Missing Evidence Fails Closed**:
   - If any intermediate report (`provenanceReport`, `userNamespaceEvidence`, `workerEvidence`, `workerOciEvidence`, `kernelSecurityReport`, `networkPolicyStatus`) is null, `getAdmissionBlockers()` records a missing-evidence blocker and keeps admission locked.
2. **Stale Evidence Fails Closed**:
   - Evidence timestamps (`checkedAt`) are checked for freshness. Any evidence older than 15 minutes (or with a null timestamp) is rejected as stale, locking admission.
3. **Contradictory Evidence Fails Closed**:
   - Conflicting claims (e.g. status claiming `available=true` while `provenanceReport` reports `MISMATCH`, or container image ID differing from inspected image ID) are flagged as contradictory evidence, locking admission.
4. **Prohibition of Configuration-Only Observations**:
   - In accordance with Step 10.7.1.4.10, configuration-only evidence (`insecureEntitlementsConfigEvidence = CONFIGURATION_VERIFIED`) can **never** satisfy runtime enforcement (`ENFORCEMENT_VERIFIED`). The gate explicitly verifies runtime enforcement flags; configuration observations alone result in admission lockout.
5. **Infrastructure Exception Non-Inheritance**:
   - The RootlessKit supervisor's infrastructure exception (`seccomp=unconfined`, required for user namespace creation) cannot be inherited by user build workloads. The presence of `allowUnconfinedSecurity=true` or `seccompProfile="unconfined"` triggers an explicit admission blocker.

###### Consolidated Remaining Blockers for Untrusted Multi-Tenant Builds

As established by the live audits in Steps 10.7.1.4.1 through 10.7.1.4.12, the platform safely and correctly refuses to admit untrusted user Dockerfiles due to four fundamental blockers:

1. **Worker OCI Runtime Enforcement is Unverified**:
   - `buildkit-runc` reports `runc version unknown`, and no matching source repository or on-disk configuration (`buildkitd.toml`, `config.json`) exists.
   - Worker runtime enforcement of seccomp filtering, capability dropping, masked paths, `no_new_privs`, and insecure entitlement rejection is strictly `UNVERIFIED` without process sampling of active build workloads.
2. **Host AppArmor LSM is Unsupported by the WSL2 Environment**:
   - The host Docker Desktop WSL2 kernel compiles AppArmor (`CONFIG_SECURITY_APPARMOR=y`) but disables it at runtime (`/sys/module/apparmor/parameters/enabled = N`, `/sys/kernel/security/apparmor` absent). BuildKit workers cannot enforce AppArmor profiles in this environment.
3. **Network Egress Packet Filtering is Pending Runtime Enforcement**:
   - While architectural bridge network isolation is configured (`icc=false`), host-level packet filtering rules (blocking private CIDRs, link-local metadata, loopback) are pending host kernel firewall verification (`CONFIGURED_PENDING_RUNTIME_ENFORCEMENT`; `buildExecutionPermitted = false`).
4. **Infrastructure Supervisor Exception**:
   - The RootlessKit supervisor container runs with `seccomp=unconfined` to permit `CLONE_NEWUSER`. Without verified worker-level seccomp profile application, user workloads cannot be admitted without risking unconfined syscall access.

###### Verification & Regression Test Suites

- **Focused Admission Decision Path Test Suite**:
  Verified by [`BuildAdmissionDecisionPathSecurityAuditTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/resource/BuildAdmissionDecisionPathSecurityAuditTest.java) (**21 tests, all passing**):
  - 1.1: Live environment audit identifies all mandatory blockers and keeps gate LOCKED.
  - 2.1 - 2.6: Missing evidence fail-closed tests (provenance, user namespace, worker diagnostics, worker OCI, kernel report, network policy).
  - 3.1 - 3.2: Stale evidence fail-closed tests (>15 minutes old, null timestamp).
  - 4.1 - 4.3: Contradictory evidence fail-closed tests (provenance mismatch, container image ID mismatch, unconfined infrastructure profile).
  - 5.1: Configuration-only observation prohibition tests (insecure entitlements config vs runtime enforcement).
  - 6.1 - 6.7: Universal build-entry path interception tests (startup recovery, manual trigger, webhook push/PR, scheduler dispatch, async worker execution, Jenkins platform trigger, gRPC solve client, and local solve client).
- **Concurrency & Startup Recovery Test Suite**:
  Verified by [`BuildConcurrencyStartupRecoveryTest`](file:///c:/Users/gsai4/Documents/Capstone(4-1)/Automated-CICD-Pipeline/backend/src/test/java/com/platform/cicd/docker/resource/BuildConcurrencyStartupRecoveryTest.java) (**11 tests, all passing**).
- **Full BuildKit & Resource Package Suites**:
  Verified across all 227 tests in `com.platform.cicd.docker.resource.**` and `com.platform.cicd.docker.buildkit.**` (**227 tests, all passing**).

