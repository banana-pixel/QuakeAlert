// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "detector.h"
#include <cmath>

namespace {

struct BiquadCoeffs {
    double b0, b1, b2, a1, a2;
};

// 2nd-order Butterworth 0.5 Hz HPF @ 100 Hz (bilinear transform)
constexpr BiquadCoeffs kHpf05Hz{
    0.9780304792065596, -1.9560609584131192, 0.9780304792065596,
    -1.9555782403150355, 0.9565436765112030
};

// 2nd-order Butterworth 10.0 Hz LPF @ 100 Hz (bilinear transform)
constexpr BiquadCoeffs kLpf10Hz{
    0.0674552738890719, 0.1349105477781438, 0.0674552738890719,
    -1.1429805025399011, 0.4128015980961888
};

double stepBiquadDF2T(double x, const BiquadCoeffs& c, double& z1, double& z2) {
    const double y = (c.b0 * x) + z1;
    z1 = (c.b1 * x) - (c.a1 * y) + z2;
    z2 = (c.b2 * x) - (c.a2 * y);
    return y;
}

}  // namespace

SeismicDetector::SeismicDetector(const DetectorConfig& cfg)
    : cfg_(cfg), lta_(cfg.minLtaClamp) {}

void SeismicDetector::init(unsigned long nowMs) {
    baseInitialized_ = false;
    baseX_ = 0.0f;
    baseY_ = 0.0f;
    baseZ_ = 0.0f;
    hpfX_ = hpfY_ = hpfZ_ = BiquadState{};
    lpfX_ = lpfY_ = lpfZ_ = BiquadState{};
    sta_ = 0.0f;
    lta_ = cfg_.minLtaClamp;
    warmupDone_ = false;
    warmupStartMs_ = nowMs;
    hasReportedEvent_ = false;
    lastReportTime_ = 0UL;
    potentialEvent_ = false;
    potentialEventTime_ = 0UL;
    potentialPeakPga_ = 0.0f;
    eventInProgress_ = false;
    eventStartTime_ = 0UL;
    pga_ = 0.0f;
}

void SeismicDetector::resetAfterSensorFault(unsigned long nowMs) {
    baseInitialized_ = false;
    baseX_ = 0.0f;
    baseY_ = 0.0f;
    baseZ_ = 0.0f;
    hpfX_ = hpfY_ = hpfZ_ = BiquadState{};
    lpfX_ = lpfY_ = lpfZ_ = BiquadState{};
    sta_ = 0.0f;
    lta_ = cfg_.minLtaClamp;
    warmupDone_ = false;
    warmupStartMs_ = nowMs;
    potentialEvent_ = false;
    potentialEventTime_ = 0UL;
    potentialPeakPga_ = 0.0f;
    eventInProgress_ = false;
    eventStartTime_ = 0UL;
    pga_ = 0.0f;
}

DetectorStepResult SeismicDetector::step(int16_t ax, int16_t ay, int16_t az, unsigned long nowMs) {
    DetectorStepResult res{};

    const float fx = static_cast<float>(ax);
    const float fy = static_cast<float>(ay);
    const float fz = static_cast<float>(az);

    if (!baseInitialized_) {
        baseX_ = fx;
        baseY_ = fy;
        baseZ_ = fz;
        baseInitialized_ = true;
    } else if (!eventInProgress_) {
        const float oneMinusAlpha = 1.0f - cfg_.baselineAlpha;
        baseX_ = (cfg_.baselineAlpha * fx) + (oneMinusAlpha * baseX_);
        baseY_ = (cfg_.baselineAlpha * fy) + (oneMinusAlpha * baseY_);
        baseZ_ = (cfg_.baselineAlpha * fz) + (oneMinusAlpha * baseZ_);
    }

    const float dx = fx - baseX_;
    const float dy = fy - baseY_;
    const float dz = fz - baseZ_;

    double filtX = static_cast<double>(dx);
    double filtY = static_cast<double>(dy);
    double filtZ = static_cast<double>(dz);
    if (cfg_.bandpassEnabled) {
        filtX = stepBiquadDF2T(stepBiquadDF2T(filtX, kHpf05Hz, hpfX_.z1, hpfX_.z2), kLpf10Hz, lpfX_.z1, lpfX_.z2);
        filtY = stepBiquadDF2T(stepBiquadDF2T(filtY, kHpf05Hz, hpfY_.z1, hpfY_.z2), kLpf10Hz, lpfY_.z1, lpfY_.z2);
        filtZ = stepBiquadDF2T(stepBiquadDF2T(filtZ, kHpf05Hz, hpfZ_.z1, hpfZ_.z2), kLpf10Hz, lpfZ_.z1, lpfZ_.z2);
    }

    const double sqSum = (filtX * filtX) + (filtY * filtY) + (filtZ * filtZ);
    const float correctedMagnitude = static_cast<float>(std::sqrt(sqSum)) * cfg_.dataRatio;

    if (!std::isfinite(correctedMagnitude)) {
        hpfX_ = hpfY_ = hpfZ_ = BiquadState{};
        lpfX_ = lpfY_ = lpfZ_ = BiquadState{};
        res.sta = sta_;
        res.lta = (lta_ > cfg_.minLtaClamp) ? lta_ : cfg_.minLtaClamp;
        res.ratio = sta_ / res.lta;
        res.peakPga = pga_;
        res.warmupActive = !warmupDone_;
        return res;
    }

    sta_ = (cfg_.staAlpha * correctedMagnitude) + ((1.0f - cfg_.staAlpha) * sta_);
    if (!eventInProgress_) {
        lta_ = (cfg_.ltaAlpha * correctedMagnitude) + ((1.0f - cfg_.ltaAlpha) * lta_);
    }

    const float ltaClamped = (lta_ > cfg_.minLtaClamp) ? lta_ : cfg_.minLtaClamp;
    const float ratio = sta_ / ltaClamped;

    res.correctedMagnitude = correctedMagnitude;
    res.sta = sta_;
    res.lta = ltaClamped;
    res.ratio = ratio;

    if (!warmupDone_) {
        if (static_cast<unsigned long>(nowMs - warmupStartMs_) >= cfg_.warmupTimeMs) {
            warmupDone_ = true;
        } else {
            res.warmupActive = true;
            return res;
        }
    }

    if (!eventInProgress_ && hasReportedEvent_ &&
        (static_cast<unsigned long>(nowMs - lastReportTime_) < cfg_.cooldownPeriodMs)) {
        return res;
    }

    const bool aboveTrigger = (ratio >= cfg_.triggerRatio && sta_ >= cfg_.minStaThresholdGal);

    if (!eventInProgress_ && !potentialEvent_) {
        if (aboveTrigger) {
            potentialEvent_ = true;
            potentialEventTime_ = nowMs;
            potentialPeakPga_ = correctedMagnitude;
            res.potentialTriggered = true;
        }
    }

    if (potentialEvent_ && !eventInProgress_) {
        if (aboveTrigger) {
            if (correctedMagnitude > potentialPeakPga_) {
                potentialPeakPga_ = correctedMagnitude;
            }
            if (static_cast<unsigned long>(nowMs - potentialEventTime_) >= cfg_.confirmationDurationMs) {
                eventInProgress_ = true;
                eventStartTime_ = potentialEventTime_;
                pga_ = potentialPeakPga_;
                res.eventConfirmed = true;
                res.confirmedOnsetMillis = eventStartTime_;
            }
        } else {
            potentialEvent_ = false;
            potentialPeakPga_ = 0.0f;
            res.potentialCancelled = true;
        }
    }

    if (eventInProgress_) {
        if (correctedMagnitude > pga_) {
            pga_ = correctedMagnitude;
        }

        const bool timeOutReached =
            (static_cast<unsigned long>(nowMs - eventStartTime_) > cfg_.maxEventDurationMs);
        const bool ratioDropped = (ratio < cfg_.detriggerRatio);

        if (ratioDropped || timeOutReached) {
            res.eventEnded = true;
            res.eventTimedOut = timeOutReached;
            res.peakPga = pga_;

            eventInProgress_ = false;
            potentialEvent_ = false;
            potentialPeakPga_ = 0.0f;
            hasReportedEvent_ = true;
            lastReportTime_ = nowMs;
        } else {
            res.peakPga = pga_;
        }
    }

    return res;
}
