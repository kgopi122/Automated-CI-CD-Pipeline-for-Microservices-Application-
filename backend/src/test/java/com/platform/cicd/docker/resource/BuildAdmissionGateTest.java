package com.platform.cicd.docker.resource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BuildAdmissionGateTest {

    private BuildAdmissionGate gate;

    @BeforeEach
    void setUp() {
        gate = new BuildAdmissionGate();
    }

    @Test
    @DisplayName("Initial state is RECOVERY_REQUIRED and rejects build admission")
    void initialStateIsRecoveryRequired() {
        assertEquals(BuildAdmissionState.RECOVERY_REQUIRED, gate.getState());
        assertFalse(gate.isAdmittingBuilds());

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                gate.checkAdmission("pipeline-100"));
        assertTrue(ex.getMessage().contains("RECOVERY_REQUIRED"));
        assertTrue(ex.getMessage().contains("pipeline-100"));
    }

    @Test
    @DisplayName("Transition to LOCKED updates state and rejects build admission with reason")
    void transitionToLockedRejectsAdmission() {
        gate.lock("Database recovery connection lost");

        assertEquals(BuildAdmissionState.LOCKED, gate.getState());
        assertEquals("Database recovery connection lost", gate.getLockReason());
        assertFalse(gate.isAdmittingBuilds());

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                gate.checkAdmission("pipeline-200"));
        assertTrue(ex.getMessage().contains("LOCKED"));
        assertTrue(ex.getMessage().contains("Database recovery connection lost"));
    }

    @Test
    @DisplayName("Transition to READY allows build admission")
    void transitionToReadyAllowsAdmission() {
        gate.transitionToReady("Startup verification completed successfully");

        assertEquals(BuildAdmissionState.READY, gate.getState());
        assertTrue(gate.isAdmittingBuilds());
        assertDoesNotThrow(() -> gate.checkAdmission("pipeline-300"));
    }

    @Test
    @DisplayName("Resetting to RECOVERY_REQUIRED locks gate again")
    void resetToRecoveryRequired() {
        gate.transitionToReady("Ready");
        assertTrue(gate.isAdmittingBuilds());

        gate.resetToRecoveryRequired();
        assertEquals(BuildAdmissionState.RECOVERY_REQUIRED, gate.getState());
        assertFalse(gate.isAdmittingBuilds());

        assertThrows(IllegalStateException.class, () -> gate.checkAdmission("pipeline-400"));
    }
}

