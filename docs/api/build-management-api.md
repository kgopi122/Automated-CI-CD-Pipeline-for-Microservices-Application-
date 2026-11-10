# Build Management REST API Reference

The Build Management REST API provides secure, tenant-scoped endpoints enabling web frontends, automated pipelines, and developer dashboards to inspect, trigger, monitor, and manage CI/CD builds.

---

## 1. Security & Architecture Principles

1. **Strict Tenant Scoping & IDOR Prevention**:
   - Every request requires a valid JWT Bearer token in the `Authorization` header (`Bearer <token>`).
   - The authenticated user's database ID (`CustomUserDetails.getId()`) is used as the sole tenant authority.
   - Cross-tenant requests or attempts to query/cancel builds, pipelines, or repositories belonging to another user immediately return `404 Not Found`.

2. **Decoupled DTO Representations**:
   - Internal JPA entities are never serialized directly over REST boundaries.
   - Internal infrastructure metadata (such as internal Jenkins job names, internal queue URLs, and local server filesystem paths like `file:///data/builds/...`) are strictly omitted.

3. **Production Admission Enforcement (Fail-Closed)**:
   - When triggering a build (`POST /api/builds/trigger`), the backend evaluates `BuildAdmissionGate`.
   - If the platform is not in the `READY` state (e.g. during Phase 10/11 where the gate is locked in `LOCKED` or `RECOVERY_REQUIRED`), the API rejects the trigger with `503 Service Unavailable`, preventing unauthorized or uncontained container execution.

4. **Sanitized Diagnostics & Logs**:
   - All error messages, exceptions, and streamed logs pass through automated redaction filters (`SecureLogSanitizer`) that redact tokens, passwords, authorization headers, private IP ranges, and internal absolute paths.

---

## 2. API Endpoints

### 2.1 List Builds
`GET /api/builds`

Retrieves a paginated list of builds for the authenticated user, with optional filters.

#### Query Parameters
| Parameter | Type | Required | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `page` | integer | No | `0` | Zero-based page index (minimum 0). |
| `size` | integer | No | `20` | Page size (clamped between 1 and 100). |
| `repositoryId` | long | No | null | Filter builds belonging to a specific repository. |
| `pipelineId` | long | No | null | Filter builds belonging to a specific pipeline. |
| `status` | string | No | null | Filter by build status (`PENDING`, `QUEUED`, `TRIGGERING`, `BUILDING`, `SUCCESS`, `FAILED`, `ABORTED`, `UNCERTAIN`). |

#### Response (`200 OK`)
```json
{
  "content": [
    {
      "id": 300,
      "buildNumber": 1,
      "pipelineId": 200,
      "pipelineName": "main-pipeline",
      "repositoryId": 100,
      "repositoryName": "octocat/hello-world",
      "branch": "main",
      "commitHash": "a1b2c3d4e5f6",
      "commitMessage": "Test commit",
      "commitAuthor": "testuser",
      "status": "PENDING",
      "startedAt": null,
      "completedAt": null,
      "durationSeconds": null,
      "errorMessage": null,
      "hasLogs": false,
      "createdAt": "2026-11-06T06:15:00Z",
      "updatedAt": "2026-11-06T06:15:00Z"
    }
  ],
  "page": 0,
  "size": 20,
  "totalElements": 1,
  "totalPages": 1,
  "last": true
}
```

---

### 2.2 Get Build Details
`GET /api/builds/{buildId}`

Retrieves complete details for a single build owned by the authenticated tenant.

#### Path Parameters
| Parameter | Type | Description |
| :--- | :--- | :--- |
| `buildId` | long | Unique ID of the build. |

#### Response (`200 OK`)
```json
{
  "id": 300,
  "buildNumber": 1,
  "pipelineId": 200,
  "pipelineName": "main-pipeline",
  "repositoryId": 100,
  "repositoryName": "octocat/hello-world",
  "branch": "main",
  "commitHash": "a1b2c3d4e5f6",
  "commitMessage": "Test commit",
  "commitAuthor": "testuser",
  "status": "BUILDING",
  "startedAt": "2026-11-06T06:15:10Z",
  "completedAt": null,
  "durationSeconds": null,
  "errorMessage": null,
  "hasLogs": true,
  "createdAt": "2026-11-06T06:15:00Z",
  "updatedAt": "2026-11-06T06:15:10Z"
}
```

#### Error Responses
- `401 Unauthorized`: Missing or invalid JWT.
- `404 Not Found`: Build does not exist or does not belong to the authenticated user.

---

### 2.3 Get Build Status (Polling)
`GET /api/builds/{buildId}/status`

Lightweight endpoint designed for low-overhead frontend polling.

#### Response (`200 OK`)
```json
{
  "buildId": 300,
  "buildNumber": 1,
  "status": "BUILDING",
  "startedAt": "2026-11-06T06:15:10Z",
  "completedAt": null,
  "durationSeconds": null,
  "errorMessage": null
}
```

---

### 2.4 Get Build Stages
`GET /api/builds/{buildId}/stages`

Retrieves all execution stages associated with the build in ascending execution order (`stageOrder` 1..N).

#### Response (`200 OK`)
```json
[
  {
    "id": 1,
    "stageName": "VALIDATION",
    "stageOrder": 1,
    "status": "SUCCESS",
    "startedAt": "2026-11-06T06:15:01Z",
    "completedAt": "2026-11-06T06:15:03Z",
    "durationSeconds": 2,
    "errorMessage": null
  },
  {
    "id": 2,
    "stageName": "WORKSPACE_PREPARATION",
    "stageOrder": 2,
    "status": "SUCCESS",
    "startedAt": "2026-11-06T06:15:03Z",
    "completedAt": "2026-11-06T06:15:08Z",
    "durationSeconds": 5,
    "errorMessage": null
  },
  {
    "id": 3,
    "stageName": "BUILD",
    "stageOrder": 3,
    "status": "RUNNING",
    "startedAt": "2026-11-06T06:15:08Z",
    "completedAt": null,
    "durationSeconds": null,
    "errorMessage": null
  },
  {
    "id": 4,
    "stageName": "FINALIZATION",
    "stageOrder": 4,
    "status": "PENDING",
    "startedAt": null,
    "completedAt": null,
    "durationSeconds": null,
    "errorMessage": null
  }
]
```

---

### 2.5 Stream / Paginate Build Logs
`GET /api/builds/{buildId}/logs`

Streams redacted build output incrementally using byte-offset pagination.

#### Query Parameters
| Parameter | Type | Required | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `byteOffset` | long | No | `0` | Byte offset to read from (must be non-negative). |
| `maxLines` | integer | No | `100` | Maximum lines to return per chunk (clamped between 1 and 500). |

#### Response (`200 OK`)
```json
{
  "buildId": 300,
  "hasLogs": true,
  "endOfLog": false,
  "nextByteOffset": 1042,
  "lines": [
    "[2026-11-06T06:15:01Z] [STAGE:VALIDATION] [INFO] Validating pipeline configuration...",
    "[2026-11-06T06:15:03Z] [STAGE:WORKSPACE_PREPARATION] [INFO] Extracting repository context..."
  ],
  "lineCount": 2
}
```

---

### 2.6 Trigger Build
`POST /api/builds/trigger`

Triggers a new build for an authorized pipeline.

#### Request Body
```json
{
  "pipelineId": 200,
  "branch": "main",
  "commitHash": "a1b2c3d4e5f6",
  "commitMessage": "Manual trigger via dashboard",
  "commitAuthor": "testuser"
}
```

#### Response (`201 Created`)
```json
{
  "id": 301,
  "buildNumber": 2,
  "pipelineId": 200,
  "pipelineName": "main-pipeline",
  "repositoryId": 100,
  "repositoryName": "octocat/hello-world",
  "branch": "main",
  "commitHash": "a1b2c3d4e5f6",
  "commitMessage": "Manual trigger via dashboard",
  "commitAuthor": "testuser",
  "status": "PENDING",
  "startedAt": null,
  "completedAt": null,
  "durationSeconds": null,
  "errorMessage": null,
  "hasLogs": false,
  "createdAt": "2026-11-06T06:17:00Z",
  "updatedAt": "2026-11-06T06:17:00Z"
}
```

#### Error Response (`503 Service Unavailable` when Admission Gate is locked)
```json
{
  "timestamp": "2026-11-06T06:17:01Z",
  "status": 503,
  "error": "Service Unavailable",
  "message": "Build admission rejected for [trigger]: Gate is in state LOCKED (Locked for production safety (Phase 10/11)). New build triggers are prohibited until startup recovery completes successfully.",
  "path": "/api/builds/trigger"
}
```

---

### 2.7 Get Repository Build History
`GET /api/builds/repository/{repositoryId}`

Retrieves paginated build history for a specific repository owned by the authenticated tenant.

#### Query Parameters
- `page` (default 0)
- `size` (default 20, max 100)

#### Response (`200 OK`)
Returns `PagedBuildResponse` containing builds for the repository.

---

### 2.8 Get Pipeline Build History
`GET /api/builds/pipeline/{pipelineId}`

Retrieves paginated build history for a specific pipeline owned by the authenticated tenant.

#### Query Parameters
- `page` (default 0)
- `size` (default 20, max 100)

#### Response (`200 OK`)
Returns `PagedBuildResponse` containing builds for the pipeline.

---

### 2.9 Cancel Build
`POST /api/builds/{buildId}/cancel`

Cancels a queued or pending build.

#### Security & State Rules
- Builds in `PENDING`, `QUEUED`, or `TRIGGERING` state are immediately transitioned to `ABORTED`.
- Builds already in terminal states (`SUCCESS`, `FAILED`, `ABORTED`, `UNCERTAIN`) return `409 Conflict`.
- Active builds where cancellation cannot be guaranteed atomically return `409 Conflict`.

#### Response (`200 OK`)
```json
{
  "id": 300,
  "buildNumber": 1,
  "pipelineId": 200,
  "pipelineName": "main-pipeline",
  "repositoryId": 100,
  "repositoryName": "octocat/hello-world",
  "branch": "main",
  "commitHash": "a1b2c3d4e5f6",
  "status": "ABORTED",
  "startedAt": "2026-11-06T06:15:00Z",
  "completedAt": "2026-11-06T06:17:00Z",
  "durationSeconds": 120,
  "errorMessage": "Build cancelled by user before execution",
  "hasLogs": false,
  "createdAt": "2026-11-06T06:15:00Z",
  "updatedAt": "2026-11-06T06:17:00Z"
}
```

#### Error Responses
- `409 Conflict`: If the build is already terminal or cancellation cannot be safely confirmed.
- `404 Not Found`: If the build does not exist or belongs to another user.

---

### 2.10 Real-Time Server-Sent Events (SSE)
`GET /api/builds/{buildId}/events`

Establishes a persistent, real-time Server-Sent Events (SSE) stream delivering build status transitions, stage progression, log availability alerts, and final build completion/failure outcomes.

#### Headers & Authentication
- `Authorization: Bearer <token>` (**Required**). Authentication via URL query parameter (`?token=...`) is strictly rejected to prevent token leakage in access logs, proxies, and browser history. Clients should connect using standard browser `fetch()` with streaming response parsing (ReadableStream) or an SSE client library that supports request headers.
- Optional `Last-Event-ID: <buildId>:<sequenceNumber>` header to resume connection and replay missed events from the in-memory ring buffer (default 100 events). Format must match `<buildId>:<positive_long>`. Mismatched build IDs or invalid sequence formats are safely ignored.
- Produces: `text/event-stream`

#### Path Parameters
| Parameter | Type | Description |
| :--- | :--- | :--- |
| `buildId` | long | Unique ID of the build. |

#### SSE Event Format
All events follow the standard SSE protocol with an event ID, event type name, and JSON data payload:

```
id: 300:1
event: BUILD_STATUS_CHANGED
data: {"buildId":300,"status":"BUILDING"}

id: 300:2
event: STAGE_STARTED
data: {"buildId":300,"stageId":1,"stageName":"VALIDATION","stageOrder":1,"status":"RUNNING","startedAt":"2026-11-06T06:15:01Z"}

id: 300:3
event: STAGE_COMPLETED
data: {"buildId":300,"stageId":1,"stageName":"VALIDATION","stageOrder":1,"status":"SUCCESS","durationSeconds":2}

id: 300:4
event: LOG_CHUNK_AVAILABLE
data: {"buildId":300,"currentByteOffset":1024,"lineCount":1}

id: 300:5
event: BUILD_COMPLETED
data: {"buildId":300,"finalStatus":"SUCCESS"}

: ping
event: HEARTBEAT
data: {"buildId":300,"timestamp":"2026-11-06T06:15:15Z"}
```

#### Event Types Supported
| Event Type | Trigger Condition | Payload Data |
| :--- | :--- | :--- |
| `CONNECTED` | Initial stream handshake | `buildId`, `status`, `connectedAt` |
| `BUILD_STATUS_CHANGED` | Build transitions between database states | `buildId`, `status`, `diagnostic` |
| `STAGE_STARTED` | A stage transitions to `RUNNING` | `buildId`, `stageId`, `stageName`, `stageOrder`, `status`, `startedAt` |
| `STAGE_COMPLETED` | A stage completes with `SUCCESS` | `buildId`, `stageId`, `stageName`, `status`, `durationSeconds` |
| `STAGE_FAILED` | A stage fails | `buildId`, `stageId`, `stageName`, `status`, `errorMessage` |
| `STAGE_SKIPPED` | Subsequent stages skipped after failure | `buildId`, `stageId`, `stageName`, `status` |
| `LOG_CHUNK_AVAILABLE` | New chunk written to log storage | `buildId`, `currentByteOffset`, `lineCount` |
| `BUILD_COMPLETED` | Build finishes with `SUCCESS` | `buildId`, `finalStatus` |
| `BUILD_FAILED` | Build finishes with `FAILED` or `ABORTED` | `buildId`, `finalStatus`, `diagnostic` |
| `BUILD_UNCERTAIN` | Build outcome uncertain | `buildId`, `finalStatus`, `diagnostic` |
| `ADMISSION_BLOCKED` | Build blocked by admission gate | `buildId`, `reason` |
| `HEARTBEAT` | Keepalive emitted every 15s | `buildId`, `timestamp` |

#### Reliability & Delivery Guarantees
- **Delivery Model**: Best-effort streaming with bounded per-build in-memory ring buffer (100 events).
- **Ordering**: Strictly monotonic 1-based sequence numbering per build (`<buildId>:<seq>`).
- **Persistence Boundary**: Events are dispatched **strictly after** the underlying state change has been successfully committed to the database (`@TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)`). Rolled-back transactions never emit stage or status change events.
- **Buffer Gaps & Replay Fallback**: If a client reconnects with a `Last-Event-ID` that has fallen out of the ring buffer, the server replays remaining available events. Frontend clients should perform a full state reconciliation via the REST APIs (`GET /api/builds/{id}` and `GET /api/builds/{id}/stages`) whenever a sequence gap is detected.
- **Slow Subscriber Protection**: Each subscriber is isolated with a bounded delivery queue (capacity 50) and dedicated dispatch thread. A stalled or slow network consumer that overflows its buffer is disconnected (`queue-overflow-slow-subscriber`) without blocking build execution or delaying other clients.
- **Connection Caps**: Default limit of 50 concurrent SSE subscribers per build to safeguard JVM heap.


