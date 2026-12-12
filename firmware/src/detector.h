// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#ifndef DETECTOR_H
#define DETECTOR_H

#include <stdint.h>

/**
 * Pure-C++ seismic STA/LTA detector (zero Arduino dependencies so it can be
 * unit-tested on the host with g++).
 *
 * Key invariants:
 * - Casts int16_t raw/linear acceleration to float before squaring (no int32 overflow).
 * - Removes DC/gravity bias per-axis (baseX, baseY, baseZ) BEFORE taking vector
 *   magnitude so horizontal S-waves are not attenuated by a vertical residual.
 * - Freezes both the per-axis baseline EMA and LTA while an event is active so
 *   sustained shaking does not subtract itself out.
 * - Rollover-safe warmup and cooldown using elapsed unsigned arithmetic.
 */
struct DetectorConfig {
    float baselineAlpha;
    float staAlpha;
    float ltaAlpha;
    float minLtaClamp;
    float triggerRatio;
    float detriggerRatio;
    float minStaThresholdGal;
    float dataRatio;
    uint32_t confirmationDurationMs;
    uint32_t maxEventDurationMs;
    uint32_t cooldownPeriodMs;
    uint32_t warmupTimeMs;
    bool bandpassEnabled = false;
};

struct DetectorStepResult {
    float correctedMagnitude;
    float sta;
    float lta;
    float ratio;
    float peakPga;
    bool warmupActive;
    bool potentialTriggered;
    bool potentialCancelled;
    bool eventConfirmed;
    bool eventEnded;
    bool eventTimedOut;
    unsigned long confirmedOnsetMillis;
};

class SeismicDetector {
public:
    explicit SeismicDetector(const DetectorConfig& cfg);

    void init(unsigned long nowMs);
    void resetAfterSensorFault(unsigned long nowMs);

    DetectorStepResult step(int16_t ax, int16_t ay, int16_t az, unsigned long nowMs);

    bool isEventInProgress() const { return eventInProgress_; }
    bool isPotentialEvent() const { return potentialEvent_; }
    float currentPga() const { return pga_; }
    unsigned long eventStartTime() const { return eventStartTime_; }

private:
    DetectorConfig cfg_;

    bool baseInitialized_ = false;
    float baseX_ = 0.0f;
    float baseY_ = 0.0f;
    float baseZ_ = 0.0f;

    struct BiquadState {
        double z1 = 0.0;
        double z2 = 0.0;
    };
    BiquadState hpfX_, hpfY_, hpfZ_;
    BiquadState lpfX_, lpfY_, lpfZ_;

    float sta_ = 0.0f;
    float lta_ = 0.5f;

    bool warmupDone_ = false;
    unsigned long warmupStartMs_ = 0UL;

    bool hasReportedEvent_ = false;
    unsigned long lastReportTime_ = 0UL;

    bool potentialEvent_ = false;
    unsigned long potentialEventTime_ = 0UL;
    float potentialPeakPga_ = 0.0f;

    bool eventInProgress_ = false;
    unsigned long eventStartTime_ = 0UL;
    float pga_ = 0.0f;
};

#endif // DETECTOR_H
