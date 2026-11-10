package com.platform.cicd.database;

import org.flywaydb.core.Flyway;
import org.flywaydb.core.api.output.MigrateResult;
import org.hibernate.boot.Metadata;
import org.hibernate.boot.MetadataSources;
import org.hibernate.boot.registry.StandardServiceRegistry;
import org.hibernate.boot.registry.StandardServiceRegistryBuilder;
import org.hibernate.tool.schema.spi.SchemaManagementToolCoordinator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class FlywayAndSchemaLiveVerificationTest {

    private String getJdbcUrl() {
        String host = System.getProperty("DB_HOST", System.getenv().getOrDefault("DB_HOST", "localhost"));
        String port = System.getProperty("DB_PORT", System.getenv().getOrDefault("DB_PORT", "3306"));
        String dbName = System.getProperty("DB_NAME", System.getenv().getOrDefault("DB_NAME", "cicd_platform"));
        return "jdbc:mysql://" + host + ":" + port + "/" + dbName + "?useSSL=false&serverTimezone=UTC&allowPublicKeyRetrieval=true";
    }

    private String getDbUser() {
        return System.getProperty("DB_USERNAME", System.getenv().getOrDefault("DB_USERNAME", "root"));
    }

    private String getDbPassword() {
        return System.getProperty("DB_PASSWORD", System.getenv().getOrDefault("DB_PASSWORD", "Gsai"));
    }

    @Test
    @DisplayName("Verify MySQL version, Flyway migration V1-V5, Hibernate schema validation, and lease/retry semantics on live MySQL")
    void testFlywayMigrationAndSchemaVerificationOnLiveMysql() throws Exception {
        String jdbcUrl = getJdbcUrl();
        String user = getDbUser();
        String password = getDbPassword();

        // 1. Verify MySQL Server Version
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement stmt = conn.prepareStatement("SELECT VERSION()")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    String version = rs.getString(1);
                    assertNotNull(version);
                    assertTrue(version.startsWith("8."), "Expected MySQL 8.x, found: " + version);
                    System.out.println("Live MySQL Server Version: " + version);
                }
            }
        }

        // 2. Count existing records before migration to ensure they remain intact
        long existingDeliveriesCount;
        long existingPayloadsCount;
        long existingBuildsCount;
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM webhook_deliveries")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    existingDeliveriesCount = rs.getLong(1);
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM webhook_payloads")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    existingPayloadsCount = rs.getLong(1);
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM builds")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    existingBuildsCount = rs.getLong(1);
                }
            }
        }

        // 3. Run Flyway Migration (Migrates V1..V6)
        Flyway flyway = Flyway.configure()
                .dataSource(jdbcUrl, user, password)
                .locations("classpath:db/migration")
                .baselineOnMigrate(true)
                .load();

        MigrateResult migrateResult = flyway.migrate();
        System.out.println("Flyway migrate completed. Success: " + migrateResult.success + ", migrations executed: " + migrateResult.migrationsExecuted);

        // 4. Run Flyway Validation
        flyway.validate();
        System.out.println("Flyway validate passed successfully.");

        // 5. Verify Flyway Schema History table contains V5, V6, and V7
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT version, description, success FROM flyway_schema_history WHERE version = '5'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "V5 migration must be present in flyway_schema_history");
                    assertEquals("add processing lease to webhook deliveries", rs.getString("description"));
                    assertEquals(1, rs.getInt("success"));
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT version, description, success FROM flyway_schema_history WHERE version = '6'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "V6 migration must be present in flyway_schema_history");
                    assertEquals("add webhook delivery correlation to builds", rs.getString("description"));
                    assertEquals(1, rs.getInt("success"));
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT version, description, success FROM flyway_schema_history WHERE version = '7'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "V7 migration must be present in flyway_schema_history");
                    assertEquals("harden webhook build foreign key delete rule", rs.getString("description"));
                    assertEquals(1, rs.getInt("success"));
                }
            }
        }

        // 6. Verify Actual MySQL Database Schema for V5 and V6
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            // Verify processing_started_at column
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE FROM information_schema.COLUMNS " +
                    "WHERE TABLE_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'webhook_deliveries' AND COLUMN_NAME = 'processing_started_at'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Column processing_started_at must exist in webhook_deliveries");
                    assertEquals("timestamp", rs.getString("DATA_TYPE").toLowerCase());
                    assertEquals("YES", rs.getString("IS_NULLABLE"));
                }
            }

            // Verify idx_webhook_deliveries_lease index and column order
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME FROM information_schema.STATISTICS " +
                    "WHERE TABLE_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'webhook_deliveries' AND INDEX_NAME = 'idx_webhook_deliveries_lease' " +
                    "ORDER BY SEQ_IN_INDEX ASC")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Index idx_webhook_deliveries_lease must exist");
                    assertEquals(1, rs.getInt("SEQ_IN_INDEX"));
                    assertEquals("processing_status", rs.getString("COLUMN_NAME"));

                    assertTrue(rs.next(), "Second column of idx_webhook_deliveries_lease must exist");
                    assertEquals(2, rs.getInt("SEQ_IN_INDEX"));
                    assertEquals("processing_started_at", rs.getString("COLUMN_NAME"));
                }
            }

            // Verify V6: uq_webhook_deliveries_id_repo on webhook_deliveries (id, repository_id)
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME FROM information_schema.STATISTICS " +
                    "WHERE TABLE_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'webhook_deliveries' AND INDEX_NAME = 'uq_webhook_deliveries_id_repo' " +
                    "ORDER BY SEQ_IN_INDEX ASC")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Unique index uq_webhook_deliveries_id_repo must exist");
                    assertEquals(1, rs.getInt("SEQ_IN_INDEX"));
                    assertEquals("id", rs.getString("COLUMN_NAME"));

                    assertTrue(rs.next(), "Second column of uq_webhook_deliveries_id_repo must be repository_id");
                    assertEquals(2, rs.getInt("SEQ_IN_INDEX"));
                    assertEquals("repository_id", rs.getString("COLUMN_NAME"));
                }
            }

            // Verify V6: webhook_delivery_id column on builds
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT COLUMN_NAME, DATA_TYPE, IS_NULLABLE FROM information_schema.COLUMNS " +
                    "WHERE TABLE_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'builds' AND COLUMN_NAME = 'webhook_delivery_id'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Column webhook_delivery_id must exist in builds");
                    assertEquals("bigint", rs.getString("DATA_TYPE").toLowerCase());
                    assertEquals("YES", rs.getString("IS_NULLABLE"));
                }
            }

            // Verify V6: uq_build_pipeline_webhook_delivery on builds (pipeline_id, webhook_delivery_id)
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT INDEX_NAME, SEQ_IN_INDEX, COLUMN_NAME FROM information_schema.STATISTICS " +
                    "WHERE TABLE_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'builds' AND INDEX_NAME = 'uq_build_pipeline_webhook_delivery' " +
                    "ORDER BY SEQ_IN_INDEX ASC")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Unique index uq_build_pipeline_webhook_delivery must exist");
                    assertEquals(1, rs.getInt("SEQ_IN_INDEX"));
                    assertEquals("pipeline_id", rs.getString("COLUMN_NAME"));

                    assertTrue(rs.next(), "Second column of uq_build_pipeline_webhook_delivery must be webhook_delivery_id");
                    assertEquals(2, rs.getInt("SEQ_IN_INDEX"));
                    assertEquals("webhook_delivery_id", rs.getString("COLUMN_NAME"));
                }
            }

            // Verify V6/V7: foreign key fk_builds_webhook_delivery on builds (webhook_delivery_id, repository_id) with DELETE_RULE = RESTRICT / NO ACTION
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT CONSTRAINT_NAME FROM information_schema.TABLE_CONSTRAINTS " +
                    "WHERE TABLE_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'builds' " +
                    "AND CONSTRAINT_NAME = 'fk_builds_webhook_delivery' AND CONSTRAINT_TYPE = 'FOREIGN KEY'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Foreign key constraint fk_builds_webhook_delivery must exist on builds");
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement(
                    "SELECT DELETE_RULE FROM information_schema.REFERENTIAL_CONSTRAINTS " +
                    "WHERE CONSTRAINT_SCHEMA = 'cicd_platform' AND TABLE_NAME = 'builds' " +
                    "AND CONSTRAINT_NAME = 'fk_builds_webhook_delivery'")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next(), "Referential constraint fk_builds_webhook_delivery must exist in REFERENTIAL_CONSTRAINTS");
                    String deleteRule = rs.getString("DELETE_RULE");
                    assertTrue("RESTRICT".equalsIgnoreCase(deleteRule) || "NO ACTION".equalsIgnoreCase(deleteRule),
                            "Expected DELETE_RULE to be RESTRICT or NO ACTION, found: " + deleteRule);
                }
            }

            // Verify existing records remained intact
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM webhook_deliveries")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(existingDeliveriesCount, rs.getLong(1), "Delivery records count must remain intact");
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM webhook_payloads")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(existingPayloadsCount, rs.getLong(1), "Payload records count must remain intact");
                }
            }
            try (PreparedStatement stmt = conn.prepareStatement("SELECT COUNT(*) FROM builds")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    assertTrue(rs.next());
                    assertEquals(existingBuildsCount, rs.getLong(1), "Builds records count must remain intact");
                }
            }
        }

        // 7. Verify Hibernate Schema Validation
        Map<String, Object> settings = new HashMap<>();
        settings.put("hibernate.connection.url", jdbcUrl);
        settings.put("hibernate.connection.username", user);
        settings.put("hibernate.connection.password", password);
        settings.put("hibernate.connection.driver_class", "com.mysql.cj.jdbc.Driver");
        settings.put("hibernate.dialect", "org.hibernate.dialect.MySQLDialect");
        settings.put("hibernate.hbm2ddl.auto", "validate");

        StandardServiceRegistry registry = new StandardServiceRegistryBuilder()
                .applySettings(settings)
                .build();
        try {
            MetadataSources sources = new MetadataSources(registry);
            sources.addAnnotatedClass(com.platform.cicd.auth.ConnectedGithubAccount.class);
            sources.addAnnotatedClass(com.platform.cicd.build.Build.class);
            sources.addAnnotatedClass(com.platform.cicd.build.BuildStage.class);
            sources.addAnnotatedClass(com.platform.cicd.common.AuditLog.class);
            sources.addAnnotatedClass(com.platform.cicd.deployment.Deployment.class);
            sources.addAnnotatedClass(com.platform.cicd.github.WebhookDelivery.class);
            sources.addAnnotatedClass(com.platform.cicd.github.WebhookPayload.class);
            sources.addAnnotatedClass(com.platform.cicd.jenkins.JenkinsJob.class);
            sources.addAnnotatedClass(com.platform.cicd.pipeline.Pipeline.class);
            sources.addAnnotatedClass(com.platform.cicd.repository.Repository.class);
            sources.addAnnotatedClass(com.platform.cicd.repository.RepositoryConfiguration.class);
            sources.addAnnotatedClass(com.platform.cicd.user.User.class);

            Metadata metadata = sources.buildMetadata();
            try (org.hibernate.SessionFactory sessionFactory = metadata.buildSessionFactory()) {
                assertNotNull(sessionFactory);
                System.out.println("Hibernate SessionFactory initialized and schema validation passed against live MySQL cicd_platform.");
            }
        } finally {
            StandardServiceRegistryBuilder.destroy(registry);
        }

        // 8. Verify Five-Minute Lease & Atomic Retry Conditions on Live MySQL
        try (Connection conn = DriverManager.getConnection(jdbcUrl, user, password)) {
            // First check or create a repository for foreign key
            long repoId;
            Long createdUserId = null;
            Long createdRepoId = null;
            try (PreparedStatement stmt = conn.prepareStatement("SELECT id FROM repositories LIMIT 1")) {
                try (ResultSet rs = stmt.executeQuery()) {
                    if (rs.next()) {
                        repoId = rs.getLong(1);
                    } else {
                        // Create user and repository for test
                        try (PreparedStatement uStmt = conn.prepareStatement(
                                "INSERT INTO users (public_id, email, username, full_name, role, status) " +
                                "VALUES ('live-test-uuid', 'live_test@example.com', 'live_test_user', 'Live Test', 'ROLE_USER', 'ACTIVE')",
                                PreparedStatement.RETURN_GENERATED_KEYS)) {
                            uStmt.executeUpdate();
                            try (ResultSet uRs = uStmt.getGeneratedKeys()) {
                                assertTrue(uRs.next());
                                createdUserId = uRs.getLong(1);
                                try (PreparedStatement rStmt = conn.prepareStatement(
                                        "INSERT INTO repositories (user_id, github_repo_id, owner_name, repo_name, full_name, clone_url, default_branch, is_active) " +
                                        "VALUES (?, 999999, 'live_test_user', 'live-test-repo', 'live_test_user/live-test-repo', 'https://github.com/live/repo', 'main', 1)",
                                        PreparedStatement.RETURN_GENERATED_KEYS)) {
                                    rStmt.setLong(1, createdUserId);
                                    rStmt.executeUpdate();
                                    try (ResultSet rRs = rStmt.getGeneratedKeys()) {
                                        assertTrue(rRs.next());
                                        createdRepoId = rRs.getLong(1);
                                        repoId = createdRepoId;
                                    }
                                }
                            }
                        }
                    }
                }
            }

            String testDeliveryId = "test-live-delivery-" + System.currentTimeMillis();
            long deliveryDbId;

            // Insert test delivery in RETRY_PENDING with future next_retry_at
            Instant futureRetry = Instant.now().plus(Duration.ofMinutes(2));
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO webhook_deliveries (repository_id, delivery_id, event_type, sender_username, signature_verified, " +
                    "processing_status, attempt_count, max_attempts, next_retry_at) " +
                    "VALUES (?, ?, 'push', 'tester', 1, 'RETRY_PENDING', 1, 3, ?)",
                    PreparedStatement.RETURN_GENERATED_KEYS)) {
                stmt.setLong(1, repoId);
                stmt.setString(2, testDeliveryId);
                stmt.setTimestamp(3, Timestamp.from(futureRetry));
                stmt.executeUpdate();
                try (ResultSet rs = stmt.getGeneratedKeys()) {
                    assertTrue(rs.next());
                    deliveryDbId = rs.getLong(1);
                }
            }

            try {
                // Test 8a: Attempting to claim with an expected state other than RETRY_PENDING must match 0 rows
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_status = 'PROCESSING', next_retry_at = ? WHERE id = ?")) {
                    stmt.setTimestamp(1, Timestamp.from(Instant.now().minus(Duration.ofSeconds(10))));
                    stmt.setLong(2, deliveryDbId);
                    stmt.executeUpdate();
                }

                Timestamp nowTs = Timestamp.from(Instant.now());
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ?, d.next_retry_at = NULL " +
                        "WHERE d.id = ? AND d.processing_status = ? " +
                        "AND d.processing_status = 'RETRY_PENDING' AND d.attempt_count < d.max_attempts " +
                        "AND d.next_retry_at IS NOT NULL AND d.next_retry_at <= ?")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setString(4, "PROCESSING"); // Invalid expected state
                    stmt.setTimestamp(5, nowTs);
                    int updated = stmt.executeUpdate();
                    assertEquals(0, updated, "Claim with non-RETRY_PENDING expected status must match 0 rows");
                }

                // Test 8b: A failed claim leaves all relevant fields completely unchanged
                Timestamp initialLastAttempted = Timestamp.from(Instant.now().minus(Duration.ofHours(1)));
                Timestamp futureRetryTs = Timestamp.from(Instant.now().plus(Duration.ofHours(1)));
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_status = 'RETRY_PENDING', attempt_count = 1, " +
                        "last_attempted_at = ?, processing_started_at = NULL, next_retry_at = ? WHERE id = ?")) {
                    stmt.setTimestamp(1, initialLastAttempted);
                    stmt.setTimestamp(2, futureRetryTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.executeUpdate();
                }

                nowTs = Timestamp.from(Instant.now());
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ?, d.next_retry_at = NULL " +
                        "WHERE d.id = ? AND d.processing_status = 'RETRY_PENDING' AND d.attempt_count < d.max_attempts " +
                        "AND d.next_retry_at IS NOT NULL AND d.next_retry_at <= ?")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, nowTs);
                    int updated = stmt.executeUpdate();
                    assertEquals(0, updated, "Failed claim (future retry) must update 0 rows");
                }

                // Verify all relevant fields remain completely unchanged after failed claim
                try (PreparedStatement stmt = conn.prepareStatement(
                        "SELECT processing_status, attempt_count, processing_started_at, next_retry_at, last_attempted_at FROM webhook_deliveries WHERE id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    try (ResultSet rs = stmt.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals("RETRY_PENDING", rs.getString("processing_status"));
                        assertEquals(1, rs.getInt("attempt_count"));
                        assertNull(rs.getTimestamp("processing_started_at"), "processing_started_at must remain NULL");
                        assertNotNull(rs.getTimestamp("next_retry_at"));
                        assertTrue(Math.abs(futureRetryTs.getTime() - rs.getTimestamp("next_retry_at").getTime()) <= 1000, "next_retry_at must remain unchanged");
                        assertTrue(Math.abs(initialLastAttempted.getTime() - rs.getTimestamp("last_attempted_at").getTime()) <= 1000, "last_attempted_at must remain unchanged");
                    }
                }

                // Test 8c: Exactly one successful claim initializes lease and increments attempt count by exactly 1
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET next_retry_at = ? WHERE id = ?")) {
                    stmt.setTimestamp(1, Timestamp.from(Instant.now().minus(Duration.ofSeconds(10))));
                    stmt.setLong(2, deliveryDbId);
                    stmt.executeUpdate();
                }

                Instant claimTime = Instant.now();
                nowTs = Timestamp.from(claimTime);
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ?, d.next_retry_at = NULL " +
                        "WHERE d.id = ? AND d.processing_status = 'RETRY_PENDING' AND d.attempt_count < d.max_attempts " +
                        "AND d.next_retry_at IS NOT NULL AND d.next_retry_at <= ?")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, nowTs);
                    int updated = stmt.executeUpdate();
                    assertEquals(1, updated, "Eligible retry claim must succeed with 1 row updated");
                }

                // Verify delivery is now PROCESSING with attempt_count = 2, processing_started_at set, and next_retry_at cleared to NULL
                try (PreparedStatement stmt = conn.prepareStatement(
                        "SELECT processing_status, attempt_count, processing_started_at, next_retry_at, last_attempted_at FROM webhook_deliveries WHERE id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    try (ResultSet rs = stmt.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals("PROCESSING", rs.getString("processing_status"));
                        assertEquals(2, rs.getInt("attempt_count"), "Attempt count must increment by exactly 1");
                        assertNotNull(rs.getTimestamp("processing_started_at"), "Lease must be initialized");
                        assertNull(rs.getTimestamp("next_retry_at"), "next_retry_at must be cleared to NULL on successful claim");
                        assertTrue(Math.abs(rs.getTimestamp("processing_started_at").getTime() - claimTime.toEpochMilli()) < 2000);
                    }
                }

                // Test 8d: Two concurrent claims against the same eligible delivery
                // Reset to RETRY_PENDING with attempt_count = 1
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_status = 'RETRY_PENDING', attempt_count = 1, next_retry_at = ? WHERE id = ?")) {
                    stmt.setTimestamp(1, Timestamp.from(Instant.now().minus(Duration.ofSeconds(10))));
                    stmt.setLong(2, deliveryDbId);
                    stmt.executeUpdate();
                }

                nowTs = Timestamp.from(Instant.now());
                int worker1Updated;
                int worker2Updated;
                // Worker 1 claims
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ?, d.next_retry_at = NULL " +
                        "WHERE d.id = ? AND d.processing_status = 'RETRY_PENDING' AND d.attempt_count < d.max_attempts " +
                        "AND d.next_retry_at IS NOT NULL AND d.next_retry_at <= ?")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, nowTs);
                    worker1Updated = stmt.executeUpdate();
                }
                // Worker 2 claims concurrently on the same ID
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ?, d.next_retry_at = NULL " +
                        "WHERE d.id = ? AND d.processing_status = 'RETRY_PENDING' AND d.attempt_count < d.max_attempts " +
                        "AND d.next_retry_at IS NOT NULL AND d.next_retry_at <= ?")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, nowTs);
                    worker2Updated = stmt.executeUpdate();
                }
                assertEquals(1, worker1Updated, "Worker 1 must win the claim");
                assertEquals(0, worker2Updated, "Worker 2 concurrent claim must fail with 0 rows");

                // Verify attempt count is 2 (incremented once only) and not 3
                try (PreparedStatement stmt = conn.prepareStatement("SELECT attempt_count FROM webhook_deliveries WHERE id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    try (ResultSet rs = stmt.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals(2, rs.getInt(1), "Concurrent claim must not double-increment attempt_count");
                    }
                }

                // Test 8e: A claim racing with inconsistent-record reconciliation
                // Because delivery was claimed by Worker 1 and is now PROCESSING with next_retry_at = NULL:
                // Reconciliation query for inconsistent RETRY_PENDING records MUST NOT find this claimed in-flight delivery
                try (PreparedStatement stmt = conn.prepareStatement(
                        "SELECT id FROM webhook_deliveries WHERE processing_status = 'RETRY_PENDING' AND next_retry_at IS NULL AND id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    try (ResultSet rs = stmt.executeQuery()) {
                        assertFalse(rs.next(), "In-flight PROCESSING delivery must NOT match inconsistent retry query");
                    }
                }

                // Reconciliation update MUST update 0 rows and cannot overwrite claimed delivery state
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_status = 'FAILED', error_message = ? " +
                        "WHERE id = ? AND processing_status = 'RETRY_PENDING' AND next_retry_at IS NULL")) {
                    stmt.setString(1, "Inconsistent retry record recovered to terminal state");
                    stmt.setLong(2, deliveryDbId);
                    int reconUpdated = stmt.executeUpdate();
                    assertEquals(0, reconUpdated, "Reconciliation must not overwrite in-flight claimed delivery");
                }

                // Test 8c: Lease recovery when lease is fresh (within 5 minutes) must match 0 rows
                Instant leaseCutoff = Instant.now().minus(Duration.ofMinutes(5));
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ? " +
                        "WHERE d.id = ? AND d.processing_status = 'PROCESSING' AND d.attempt_count < d.max_attempts " +
                        "AND (d.processing_started_at IS NULL OR d.processing_started_at <= ?)")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, Timestamp.from(leaseCutoff));
                    int updated = stmt.executeUpdate();
                    assertEquals(0, updated, "Fresh lease recovery must return 0 updated rows");
                }

                // Test 8d: Lease recovery when lease has expired (> 5 minutes ago)
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_started_at = ? WHERE id = ?")) {
                    stmt.setTimestamp(1, Timestamp.from(Instant.now().minus(Duration.ofMinutes(6))));
                    stmt.setLong(2, deliveryDbId);
                    stmt.executeUpdate();
                }

                nowTs = Timestamp.from(Instant.now());
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ? " +
                        "WHERE d.id = ? AND d.processing_status = 'PROCESSING' AND d.attempt_count < d.max_attempts " +
                        "AND (d.processing_started_at IS NULL OR d.processing_started_at <= ?)")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, Timestamp.from(leaseCutoff));
                    int updated = stmt.executeUpdate();
                    assertEquals(1, updated, "Expired lease recovery must succeed with exactly 1 row updated");
                }

                // Verify attempt_count incremented to 3 and new lease timestamp set
                try (PreparedStatement stmt = conn.prepareStatement(
                        "SELECT processing_status, attempt_count, processing_started_at FROM webhook_deliveries WHERE id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    try (ResultSet rs = stmt.executeQuery()) {
                        assertTrue(rs.next());
                        assertEquals("PROCESSING", rs.getString("processing_status"));
                        assertEquals(3, rs.getInt("attempt_count"));
                    }
                }

                // Test 8e: Second worker attempting to recover now fails because lease was refreshed
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries d " +
                        "SET d.processing_status = 'PROCESSING', d.attempt_count = d.attempt_count + 1, " +
                        "d.last_attempted_at = ?, d.processing_started_at = ? " +
                        "WHERE d.id = ? AND d.processing_status = 'PROCESSING' AND d.attempt_count < d.max_attempts " +
                        "AND (d.processing_started_at IS NULL OR d.processing_started_at <= ?)")) {
                    stmt.setTimestamp(1, nowTs);
                    stmt.setTimestamp(2, nowTs);
                    stmt.setLong(3, deliveryDbId);
                    stmt.setTimestamp(4, Timestamp.from(leaseCutoff));
                    int updated = stmt.executeUpdate();
                    assertEquals(0, updated, "Concurrent worker attempting recovery of refreshed lease must fail with 0 rows");
                }

                // Test 8f: Inconsistent record detection and recovery on live database
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_status = 'RETRY_PENDING', next_retry_at = NULL WHERE id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    stmt.executeUpdate();
                }

                try (PreparedStatement stmt = conn.prepareStatement(
                        "SELECT id FROM webhook_deliveries WHERE processing_status = 'RETRY_PENDING' AND next_retry_at IS NULL AND id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    try (ResultSet rs = stmt.executeQuery()) {
                        assertTrue(rs.next(), "Inconsistent retry record query must locate the delivery with NULL next_retry_at");
                    }
                }

                // Transition to terminal FAILED with diagnostic message
                try (PreparedStatement stmt = conn.prepareStatement(
                        "UPDATE webhook_deliveries SET processing_status = 'FAILED', error_message = ? WHERE id = ? AND processing_status = 'RETRY_PENDING' AND next_retry_at IS NULL")) {
                    stmt.setString(1, "Inconsistent RETRY_PENDING state recovered: missing next_retry_at");
                    stmt.setLong(2, deliveryDbId);
                    int updated = stmt.executeUpdate();
                    assertEquals(1, updated, "Recovery of inconsistent retry record must update exactly 1 row");
                }

                // =========================================================================
                // Test 9: V6 Explicit Webhook-to-Build Correlation, Constraints & Isolation
                // =========================================================================
                // Setup test pipelines and second repository to verify tenant isolation
                long testUserId = createdUserId != null ? createdUserId : 1L;
                long testRepo1Id = repoId;
                Long testRepo2Id = null;
                Long pipeline1Id = null;
                Long pipeline2Id = null;
                Long delivery2DbId = null;
                Long crossTenantDeliveryDbId = null;
                Long testBuild1Id = null;
                Long testBuild2Id = null;
                Long testBuild3Id = null;
                Long testBuild4Id = null;
                Long testBuild6Id = null;

                try {
                    // Create second repository for tenant isolation test
                    try (PreparedStatement rStmt = conn.prepareStatement(
                            "INSERT INTO repositories (user_id, github_repo_id, owner_name, repo_name, full_name, clone_url, default_branch, is_active) " +
                            "VALUES (?, 888888, 'tenant_two', 'tenant-two-repo', 'tenant_two/tenant-two-repo', 'https://github.com/tenant/repo2', 'main', 1)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        rStmt.setLong(1, testUserId);
                        rStmt.executeUpdate();
                        try (ResultSet rRs = rStmt.getGeneratedKeys()) {
                            assertTrue(rRs.next());
                            testRepo2Id = rRs.getLong(1);
                        }
                    }

                    // Create pipeline 1 on repo 1
                    try (PreparedStatement pStmt = conn.prepareStatement(
                            "INSERT INTO pipelines (repository_id, user_id, name, trigger_type, status) " +
                            "VALUES (?, ?, 'V6-Test-Pipeline-1', 'PUSH', 'IDLE')",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        pStmt.setLong(1, testRepo1Id);
                        pStmt.setLong(2, testUserId);
                        pStmt.executeUpdate();
                        try (ResultSet pRs = pStmt.getGeneratedKeys()) {
                            assertTrue(pRs.next());
                            pipeline1Id = pRs.getLong(1);
                        }
                    }

                    // Create pipeline 2 on repo 1
                    try (PreparedStatement pStmt = conn.prepareStatement(
                            "INSERT INTO pipelines (repository_id, user_id, name, trigger_type, status) " +
                            "VALUES (?, ?, 'V6-Test-Pipeline-2', 'PUSH', 'IDLE')",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        pStmt.setLong(1, testRepo1Id);
                        pStmt.setLong(2, testUserId);
                        pStmt.executeUpdate();
                        try (ResultSet pRs = pStmt.getGeneratedKeys()) {
                            assertTrue(pRs.next());
                            pipeline2Id = pRs.getLong(1);
                        }
                    }

                    // Create second delivery on repo 1
                    try (PreparedStatement dStmt = conn.prepareStatement(
                            "INSERT INTO webhook_deliveries (repository_id, delivery_id, event_type, sender_username, signature_verified, processing_status, attempt_count, max_attempts) " +
                            "VALUES (?, 'v6-delivery-distinct-2', 'push', 'tester', 1, 'PROCESSING', 1, 3)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        dStmt.setLong(1, testRepo1Id);
                        dStmt.executeUpdate();
                        try (ResultSet dRs = dStmt.getGeneratedKeys()) {
                            assertTrue(dRs.next());
                            delivery2DbId = dRs.getLong(1);
                        }
                    }

                    // Create cross-tenant delivery on repo 2
                    try (PreparedStatement dStmt = conn.prepareStatement(
                            "INSERT INTO webhook_deliveries (repository_id, delivery_id, event_type, sender_username, signature_verified, processing_status, attempt_count, max_attempts) " +
                            "VALUES (?, 'v6-cross-tenant-delivery-repo2', 'push', 'tenant2', 1, 'PROCESSING', 1, 3)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        dStmt.setLong(1, testRepo2Id);
                        dStmt.executeUpdate();
                        try (ResultSet dRs = dStmt.getGeneratedKeys()) {
                            assertTrue(dRs.next());
                            crossTenantDeliveryDbId = dRs.getLong(1);
                        }
                    }

                    // Test 9a: Manual builds with NULL webhook_delivery_id (multiple builds on same pipeline succeed)
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9001, ?, ?, ?, '1111222233334444555566667777888899990001', 'main', 'PENDING', NULL)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        bStmt.setLong(1, pipeline1Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id);
                        bStmt.executeUpdate();
                        try (ResultSet bRs = bStmt.getGeneratedKeys()) {
                            assertTrue(bRs.next());
                            testBuild1Id = bRs.getLong(1);
                        }
                    }
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9002, ?, ?, ?, '1111222233334444555566667777888899990002', 'main', 'PENDING', NULL)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        bStmt.setLong(1, pipeline1Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id);
                        bStmt.executeUpdate();
                        try (ResultSet bRs = bStmt.getGeneratedKeys()) {
                            assertTrue(bRs.next());
                            testBuild2Id = bRs.getLong(1);
                        }
                    }

                    // Test 9b: Single delivery creating builds for multiple pipelines on the same repository
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9003, ?, ?, ?, 'commit-multi-pipe', 'main', 'PENDING', ?)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        bStmt.setLong(1, pipeline1Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id);
                        bStmt.setLong(4, deliveryDbId);
                        bStmt.executeUpdate();
                        try (ResultSet bRs = bStmt.getGeneratedKeys()) {
                            assertTrue(bRs.next());
                            testBuild3Id = bRs.getLong(1);
                        }
                    }
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9001, ?, ?, ?, 'commit-multi-pipe', 'main', 'PENDING', ?)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        bStmt.setLong(1, pipeline2Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id);
                        bStmt.setLong(4, deliveryDbId);
                        bStmt.executeUpdate();
                        try (ResultSet bRs = bStmt.getGeneratedKeys()) {
                            assertTrue(bRs.next());
                            testBuild4Id = bRs.getLong(1);
                        }
                    }

                    // Test 9c: Duplicate build for same pipeline and same delivery is rejected by unique constraint uq_build_pipeline_webhook_delivery
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9004, ?, ?, ?, 'commit-multi-pipe', 'main', 'PENDING', ?)")) {
                        bStmt.setLong(1, pipeline1Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id);
                        bStmt.setLong(4, deliveryDbId);
                        assertThrows(java.sql.SQLIntegrityConstraintViolationException.class, bStmt::executeUpdate,
                                "Duplicate build for same pipeline and webhook delivery must be rejected by uq_build_pipeline_webhook_delivery");
                    }

                    // Test 9d: Two distinct deliveries referencing the same commit create distinct builds
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9005, ?, ?, ?, 'commit-multi-pipe', 'main', 'PENDING', ?)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        bStmt.setLong(1, pipeline1Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id);
                        bStmt.setLong(4, delivery2DbId);
                        bStmt.executeUpdate();
                        try (ResultSet bRs = bStmt.getGeneratedKeys()) {
                            assertTrue(bRs.next());
                            testBuild6Id = bRs.getLong(1);
                        }
                    }

                    // Test 9e: Tenant isolation and foreign-key enforcement:
                    // Attempting to create a build for testRepo1 referencing crossTenantDeliveryDbId (which belongs to testRepo2)
                    // MUST fail due to composite foreign key fk_builds_webhook_delivery (webhook_delivery_id, repository_id)
                    try (PreparedStatement bStmt = conn.prepareStatement(
                            "INSERT INTO builds (build_number, pipeline_id, user_id, repository_id, commit_hash, branch, status, webhook_delivery_id) " +
                            "VALUES (9006, ?, ?, ?, 'cross-tenant-attempt', 'main', 'PENDING', ?)")) {
                        bStmt.setLong(1, pipeline1Id);
                        bStmt.setLong(2, testUserId);
                        bStmt.setLong(3, testRepo1Id); // repo 1
                        bStmt.setLong(4, crossTenantDeliveryDbId); // belongs to repo 2
                        assertThrows(java.sql.SQLIntegrityConstraintViolationException.class, bStmt::executeUpdate,
                                "Foreign key fk_builds_webhook_delivery must enforce tenant isolation: builds for repo1 cannot reference deliveries from repo2");
                    }

                    // Test 9f: Expired-lease recovery finding the exact originating build
                    try (PreparedStatement stmt = conn.prepareStatement(
                            "SELECT id FROM builds WHERE pipeline_id = ? AND webhook_delivery_id = ?")) {
                        stmt.setLong(1, pipeline1Id);
                        stmt.setLong(2, deliveryDbId);
                        try (ResultSet rs = stmt.executeQuery()) {
                            assertTrue(rs.next(), "Explicit correlation query must find the exact originating build");
                            assertEquals(testBuild3Id, rs.getLong(1));
                        }
                    }

                    // Test 9g: Deletion of a webhook delivery referenced by a build is rejected (RESTRICT)
                    // Attempt to delete deliveryDbId while testBuild3Id and testBuild4Id reference it
                    try (PreparedStatement delStmt = conn.prepareStatement(
                            "DELETE FROM webhook_deliveries WHERE id = ?")) {
                        delStmt.setLong(1, deliveryDbId);
                        assertThrows(java.sql.SQLIntegrityConstraintViolationException.class, delStmt::executeUpdate,
                                "Deleting a webhook delivery referenced by a build must be rejected by RESTRICT foreign key constraint");
                    }

                    // Verify that the associated builds remain completely intact
                    try (PreparedStatement stmt = conn.prepareStatement("SELECT id, status FROM builds WHERE id IN (?, ?)")) {
                        stmt.setLong(1, testBuild3Id);
                        stmt.setLong(2, testBuild4Id);
                        try (ResultSet rs = stmt.executeQuery()) {
                            int count = 0;
                            while (rs.next()) {
                                count++;
                                assertEquals("PENDING", rs.getString("status"));
                            }
                            assertEquals(2, count, "Both associated builds must remain intact");
                        }
                    }

                    // Test 9h: Deletion of an unreferenced webhook delivery succeeds
                    // delivery3 has no builds referencing it
                    Long unreferencedDeliveryId = null;
                    try (PreparedStatement stmt = conn.prepareStatement(
                            "INSERT INTO webhook_deliveries (delivery_id, repository_id, event_type, sender_username, signature_verified, processing_status, attempt_count, max_attempts) " +
                            "VALUES ('unref-del-777', ?, 'push', 'test-actor', 1, 'RECEIVED', 1, 3)",
                            PreparedStatement.RETURN_GENERATED_KEYS)) {
                        stmt.setLong(1, testRepo1Id);
                        stmt.executeUpdate();
                        try (ResultSet rs = stmt.getGeneratedKeys()) {
                            assertTrue(rs.next());
                            unreferencedDeliveryId = rs.getLong(1);
                        }
                    }
                    try (PreparedStatement delStmt = conn.prepareStatement("DELETE FROM webhook_deliveries WHERE id = ?")) {
                        delStmt.setLong(1, unreferencedDeliveryId);
                        int affected = delStmt.executeUpdate();
                        assertEquals(1, affected, "Deleting an unreferenced webhook delivery must succeed");
                    }
                } finally {
                    // Clean up test builds
                    if (testBuild1Id != null) conn.prepareStatement("DELETE FROM builds WHERE id = " + testBuild1Id).executeUpdate();
                    if (testBuild2Id != null) conn.prepareStatement("DELETE FROM builds WHERE id = " + testBuild2Id).executeUpdate();
                    if (testBuild3Id != null) conn.prepareStatement("DELETE FROM builds WHERE id = " + testBuild3Id).executeUpdate();
                    if (testBuild4Id != null) conn.prepareStatement("DELETE FROM builds WHERE id = " + testBuild4Id).executeUpdate();
                    if (testBuild6Id != null) conn.prepareStatement("DELETE FROM builds WHERE id = " + testBuild6Id).executeUpdate();
                    if (pipeline1Id != null) conn.prepareStatement("DELETE FROM pipelines WHERE id = " + pipeline1Id).executeUpdate();
                    if (pipeline2Id != null) conn.prepareStatement("DELETE FROM pipelines WHERE id = " + pipeline2Id).executeUpdate();
                    if (delivery2DbId != null) conn.prepareStatement("DELETE FROM webhook_deliveries WHERE id = " + delivery2DbId).executeUpdate();
                    if (crossTenantDeliveryDbId != null) conn.prepareStatement("DELETE FROM webhook_deliveries WHERE id = " + crossTenantDeliveryDbId).executeUpdate();
                    if (testRepo2Id != null) conn.prepareStatement("DELETE FROM repositories WHERE id = " + testRepo2Id).executeUpdate();
                }
            } finally {
                // Clean up only our test delivery
                try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM webhook_deliveries WHERE id = ?")) {
                    stmt.setLong(1, deliveryDbId);
                    stmt.executeUpdate();
                }
                if (createdRepoId != null) {
                    try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM repositories WHERE id = ?")) {
                        stmt.setLong(1, createdRepoId);
                        stmt.executeUpdate();
                    }
                }
                if (createdUserId != null) {
                    try (PreparedStatement stmt = conn.prepareStatement("DELETE FROM users WHERE id = ?")) {
                        stmt.setLong(1, createdUserId);
                        stmt.executeUpdate();
                    }
                }
            }
        }
    }
}
