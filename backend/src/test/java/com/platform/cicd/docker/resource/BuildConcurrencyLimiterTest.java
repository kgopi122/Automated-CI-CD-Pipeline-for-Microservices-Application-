package com.platform.cicd.docker.resource;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class BuildConcurrencyLimiterTest {

    @Test
    @DisplayName("Should initialize with valid slots and reject invalid configurations")
    void shouldValidateSlotConfiguration() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(5);
        assertThat(limiter.getMaxSlots()).isEqualTo(5);
        assertThat(limiter.getAvailablePermits()).isEqualTo(5);
        assertThat(limiter.getActiveCount()).isEqualTo(0);
        assertThat(limiter.isSlotAvailable()).isTrue();

        assertThatThrownBy(() -> new BuildConcurrencyLimiter(0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new BuildConcurrencyLimiter(51))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    @DisplayName("Should acquire and release slots tracking active build IDs")
    void shouldAcquireAndReleaseSlots() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(2);

        limiter.acquireSlot(101L, Duration.ofMillis(100));
        assertThat(limiter.getActiveCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1);
        assertThat(limiter.getActiveBuilds()).containsKey(101L);

        limiter.acquireSlot(102L, Duration.ofMillis(100));
        assertThat(limiter.getActiveCount()).isEqualTo(2);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0);
        assertThat(limiter.isSlotAvailable()).isFalse();

        // Release first build slot
        limiter.releaseSlot(101L);
        assertThat(limiter.getActiveCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1);
        assertThat(limiter.getActiveBuilds()).doesNotContainKey(101L);

        // Double-release is safe and idempotent
        limiter.releaseSlot(101L);
        assertThat(limiter.getActiveCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1);
    }

    @Test
    @DisplayName("Should reject slot acquisition when concurrency quota is exhausted")
    void shouldRejectWhenQuotaExhausted() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(1);

        limiter.acquireSlot(201L, Duration.ZERO);

        assertThatThrownBy(() -> limiter.acquireSlot(202L, Duration.ofMillis(50)))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("Build concurrency quota exhausted");
    }

    @Test
    @DisplayName("Should reject duplicate slot acquisition for the same build ID")
    void shouldRejectDuplicateAcquisitionForSameBuild() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(3);

        limiter.acquireSlot(301L, Duration.ZERO);

        assertThatThrownBy(() -> limiter.acquireSlot(301L, Duration.ZERO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already holds an active or unconfirmed build execution slot");
    }

    @Test
    @DisplayName("Should retain slot unconfirmed without releasing semaphore permit on uncertain execution")
    void shouldRetainSlotUnconfirmed() {
        BuildConcurrencyLimiter limiter = new BuildConcurrencyLimiter(2);

        limiter.acquireSlot(401L, Duration.ZERO);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1);

        // Retain unconfirmed due to worker termination uncertainty
        limiter.retainSlotUnconfirmed(401L, "Worker process still alive in container");

        assertThat(limiter.getActiveCount()).isEqualTo(0);
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(1);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1); // Permit was NOT released!
        assertThat(limiter.getUnconfirmedBuilds()).containsKey(401L);

        // Attempting to acquire for the same build ID while unconfirmed must fail
        assertThatThrownBy(() -> limiter.acquireSlot(401L, Duration.ZERO))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("already holds an active or unconfirmed build execution slot");

        // Another build can take the remaining 1 slot
        limiter.acquireSlot(402L, Duration.ZERO);
        assertThat(limiter.getAvailablePermits()).isEqualTo(0);

        // Once confirmed stopped with explicit proof, recover slot
        boolean recovered = limiter.recoverUnconfirmedSlot(401L, "Container stopped and wiped");
        assertThat(recovered).isTrue();
        assertThat(limiter.getUnconfirmedCount()).isEqualTo(0);
        assertThat(limiter.getAvailablePermits()).isEqualTo(1);
    }
}

