// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "../src/detector.h"

#include <cassert>
#include <cmath>
#include <cstdio>

static DetectorConfig defaultConfig() {
    DetectorConfig cfg{};
    cfg.baselineAlpha = 0.005f;
    cfg.staAlpha = 1.0f / 50.0f;
    cfg.ltaAlpha = 1.0f / 2000.0f;
    cfg.minLtaClamp = 0.5f;
    cfg.triggerRatio = 4.0f;
    cfg.detriggerRatio = 1.5f;
    cfg.minStaThresholdGal = 1.5f;
    cfg.dataRatio = 980.665f / 8192.0f;
    cfg.confirmationDurationMs = 300;
    cfg.maxEventDurationMs = 60000;
    cfg.cooldownPeriodMs = 60000;
    cfg.warmupTimeMs = 45000;
    return cfg;
}

static void testExtremeInt16DoesNotOverflowToNaN() {
    SeismicDetector det(defaultConfig());
    det.init(0UL);
    // Warmup
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    // Extreme int16 values that previously overflowed 32-bit signed int
    const DetectorStepResult res = det.step(-32768, -32768, -32768, 45010UL);
    assert(std::isfinite(res.correctedMagnitude));
    assert(res.correctedMagnitude > 0.0f);
    assert(std::isfinite(res.sta));
    assert(std::isfinite(res.lta));
    assert(std::isfinite(res.ratio));
}

static void testHorizontalShakingWithVerticalBiasNotAttenuated() {
    SeismicDetector det(defaultConfig());
    det.init(0UL);
    // Simulate a static ~490 gal (-4096 LSB) vertical bias during warmup
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, -4096, t);
    }
    // Apply a 50 gal horizontal S-wave (50 / dataRatio ≈ 418 LSB)
    const int16_t horizLsb = 418;
    const DetectorStepResult res = det.step(horizLsb, 0, -4096, 45010UL);
    // Previously this was ~2.54 gal (20x attenuation); now it must be ~50 gal
    assert(res.correctedMagnitude > 45.0f && res.correctedMagnitude < 55.0f);
}

static void testBaselineFrozenDuringActiveEvent() {
    SeismicDetector det(defaultConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    // Sustained 40 gal shaking (334 LSB) for 5 seconds
    bool confirmed = false;
    bool endedEarly = false;
    unsigned long t = 45010UL;
    for (int i = 0; i < 500; ++i, t += 10) {
        const DetectorStepResult res = det.step(334, 0, 0, t);
        if (res.eventConfirmed) {
            confirmed = true;
        }
        if (confirmed && res.eventEnded) {
            endedEarly = true;
        }
    }
    assert(confirmed);
    assert(!endedEarly);
    assert(det.isEventInProgress());
}

static void testPeakPgaTrackedDuringConfirmationWindow() {
    SeismicDetector det(defaultConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    // Ramp up STA above threshold, with a 100 gal spike (835 LSB) inside the 300ms window
    bool confirmed = false;
    float confirmedPga = 0.0f;
    unsigned long t = 45010UL;
    for (int i = 0; i < 60; ++i, t += 10) {
        const int16_t val = (i == 10) ? 835 : 250;
        const DetectorStepResult res = det.step(val, 0, 0, t);
        if (res.eventConfirmed) {
            confirmed = true;
            confirmedPga = res.peakPga;
            break;
        }
    }
    assert(confirmed);
    assert(confirmedPga > 90.0f);
}

static void testResetAfterFaultReentersWarmup() {
    SeismicDetector det(defaultConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    det.resetAfterSensorFault(45010UL);
    const DetectorStepResult res = det.step(1000, 0, 0, 45020UL);
    assert(res.warmupActive);
    assert(!res.potentialTriggered);
}

static void testMillisRolloverSafe() {
    SeismicDetector det(defaultConfig());
    const unsigned long start = 0xFFFFFF00UL;
    det.init(start);
    // Advance past 45s across 32-bit wrap
    unsigned long t = start;
    for (int i = 0; i < 4600; ++i) {
        t += 10;
        det.step(0, 0, 0, t);
    }
    // Should be out of warmup and not in phantom cooldown
    const DetectorStepResult res = det.step(500, 0, 0, t + 10);
    assert(!res.warmupActive);
}

int main() {
    testExtremeInt16DoesNotOverflowToNaN();
    testHorizontalShakingWithVerticalBiasNotAttenuated();
    testBaselineFrozenDuringActiveEvent();
    testPeakPgaTrackedDuringConfirmationWindow();
    testResetAfterFaultReentersWarmup();
    testMillisRolloverSafe();
    std::puts("semua pemeriksaan detector host lulus");
    return 0;
}
