// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later

#include "detector.h"
#include <cmath>

SeismicDetector::SeismicDetector(const DetectorConfig& cfg)
    : cfg_(cfg), lta_(cfg.minLtaClamp) {}

void SeismicDetector::init(unsigned long nowMs) {
    baseInitialized_ = false;
    baseX_ = 0.0f;
    baseY_ = 0.0f;
    baseZ_ = 0.0f;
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
    const float sqSum = (dx * dx) + (dy * dy) + (dz * dz);
    const float correctedMagnitude = std::sqrt(sqSum) * cfg_.dataRatio;

    if (!std::isfinite(correctedMagnitude)) {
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
