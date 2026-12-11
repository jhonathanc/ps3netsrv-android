package com.jhonju.ps3netsrv.app;

import org.junit.Test;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class LanLossDetectorTest {
    @Test
    public void startupWithoutLanDoesNotTriggerShutdown() {
        LanLossDetector detector = new LanLossDetector(false);

        assertFalse(detector.observe(false));
        assertFalse(detector.observe(false));
        assertFalse(detector.observe(false));
    }

    @Test
    public void secondConsecutiveAbsenceAfterLanTriggersShutdown() {
        LanLossDetector detector = new LanLossDetector(false);

        assertFalse(detector.observe(true));
        assertFalse(detector.observe(false));
        assertTrue(detector.observe(false));
    }

    @Test
    public void lanReturningClearsThePendingLoss() {
        LanLossDetector detector = new LanLossDetector(false);

        assertFalse(detector.observe(true));
        assertFalse(detector.observe(false));
        assertFalse(detector.observe(true));
        assertFalse(detector.observe(false));
        assertTrue(detector.observe(false));
    }

    @Test
    public void failedObservationClearsPendingLossButKeepsDetectorArmed() {
        LanLossDetector detector = new LanLossDetector(false);

        assertFalse(detector.observe(true));
        assertFalse(detector.observe(false));
        detector.skipObservation();
        assertFalse(detector.observe(false));
        assertTrue(detector.observe(false));
    }

    @Test
    public void previouslyAvailableLanArmsDetectorAtStartup() {
        LanLossDetector detector = new LanLossDetector(true);

        assertFalse(detector.observe(false));
        assertTrue(detector.observe(false));
    }
}
