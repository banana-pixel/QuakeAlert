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

static DetectorConfig bandpassConfig() {
    DetectorConfig cfg = defaultConfig();
    cfg.bandpassEnabled = true;
    return cfg;
}

static void testBandpassPassesSeismic2_5HzWithUnityGain() {
    SeismicDetector det(bandpassConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    // 2.5 Hz sine wave at 40 gal amplitude (40 / dataRatio ≈ 334 LSB)
    const double ampLsb = 40.0 / (980.665 / 8192.0);
    float maxMag = 0.0f;
    bool confirmed = false;
    float confirmedPga = 0.0f;
    for (int i = 0; i < 400; ++i) {
        const unsigned long t = 45010UL + static_cast<unsigned long>(i) * 10UL;
        const double angle = 2.0 * 3.141592653589793 * 2.5 * (static_cast<double>(i) * 0.01);
        const int16_t ax = static_cast<int16_t>(std::lround(ampLsb * std::sin(angle)));
        const DetectorStepResult res = det.step(ax, 0, 0, t);
        if (i > 50 && res.correctedMagnitude > maxMag) {
            maxMag = res.correctedMagnitude;
        }
        if (res.eventConfirmed) {
            confirmed = true;
        }
        if (res.peakPga > confirmedPga) {
            confirmedPga = res.peakPga;
        }
    }
    assert(maxMag >= 37.0f && maxMag <= 43.0f);
    assert(confirmed);
    assert(confirmedPga >= 37.0f && confirmedPga <= 48.0f);
}

static void testBandpassRejectsSlowTiltDrift() {
    SeismicDetector det(bandpassConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    // 0.05 Hz slow drift at 50 gal amplitude
    const double ampLsb = 50.0 / (980.665 / 8192.0);
    float maxSteady = 0.0f;
    bool triggered = false;
    for (int i = 0; i < 2000; ++i) {
        const unsigned long t = 45010UL + static_cast<unsigned long>(i) * 10UL;
        const double angle = 2.0 * 3.141592653589793 * 0.05 * (static_cast<double>(i) * 0.01);
        const int16_t ax = static_cast<int16_t>(std::lround(ampLsb * std::sin(angle)));
        const DetectorStepResult res = det.step(ax, 0, 0, t);
        if (i > 400 && res.correctedMagnitude > maxSteady) {
            maxSteady = res.correctedMagnitude;
        }
        if (res.eventConfirmed) {
            triggered = true;
        }
    }
    assert(maxSteady < 2.0f);
    assert(!triggered);
}

static void testBandpassRejectsHighFreqMechanicalNoise() {
    SeismicDetector det(bandpassConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    // 30 Hz machinery/footstep noise at 40 gal amplitude
    const double ampLsb = 40.0 / (980.665 / 8192.0);
    float maxSteady = 0.0f;
    for (int i = 0; i < 400; ++i) {
        const unsigned long t = 45010UL + static_cast<unsigned long>(i) * 10UL;
        const double angle = 2.0 * 3.141592653589793 * 30.0 * (static_cast<double>(i) * 0.01);
        const int16_t ax = static_cast<int16_t>(std::lround(ampLsb * std::sin(angle)));
        const DetectorStepResult res = det.step(ax, 0, 0, t);
        if (i > 50 && res.correctedMagnitude > maxSteady) {
            maxSteady = res.correctedMagnitude;
        }
    }
    assert(maxSteady < 4.0f);
}

static void testBandpassHorizontalWaveWithStaticVerticalBias() {
    SeismicDetector det(bandpassConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, -4096, t);
    }
    const double ampLsb = 50.0 / (980.665 / 8192.0);
    float maxMag = 0.0f;
    for (int i = 0; i < 300; ++i) {
        const unsigned long t = 45010UL + static_cast<unsigned long>(i) * 10UL;
        const double angle = 2.0 * 3.141592653589793 * 2.5 * (static_cast<double>(i) * 0.01);
        const int16_t ax = static_cast<int16_t>(std::lround(ampLsb * std::sin(angle)));
        const DetectorStepResult res = det.step(ax, 0, -4096, t);
        if (i > 50 && res.correctedMagnitude > maxMag) {
            maxMag = res.correctedMagnitude;
        }
    }
    assert(maxMag >= 46.0f && maxMag <= 54.0f);
}

static void testBandpassResetClearsFilterState() {
    SeismicDetector det(bandpassConfig());
    det.init(0UL);
    for (unsigned long t = 10; t <= 45000; t += 10) {
        det.step(0, 0, 0, t);
    }
    det.step(2000, -1500, 1000, 45010UL);
    det.resetAfterSensorFault(45020UL);
    const DetectorStepResult res = det.step(0, 0, 0, 45030UL);
    assert(res.warmupActive);
    assert(res.correctedMagnitude < 0.01f);
}

int main() {
    testExtremeInt16DoesNotOverflowToNaN();
    testHorizontalShakingWithVerticalBiasNotAttenuated();
    testBaselineFrozenDuringActiveEvent();
    testPeakPgaTrackedDuringConfirmationWindow();
    testResetAfterFaultReentersWarmup();
    testMillisRolloverSafe();
    testBandpassPassesSeismic2_5HzWithUnityGain();
    testBandpassRejectsSlowTiltDrift();
    testBandpassRejectsHighFreqMechanicalNoise();
    testBandpassHorizontalWaveWithStaticVerticalBias();
    testBandpassResetClearsFilterState();
    std::puts("semua pemeriksaan detector host lulus");
    return 0;
}
