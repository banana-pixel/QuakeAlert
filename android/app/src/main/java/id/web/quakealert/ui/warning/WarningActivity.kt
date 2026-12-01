// Copyright (c) 2026 QuakeAlert contributors.
// SPDX-License-Identifier: GPL-3.0-or-later
// See android/LICENSE-EXCEPTION for the Google Play Services linking permission.

package id.web.quakealert.ui.warning

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import id.web.quakealert.data.network.QuakeNetwork
import id.web.quakealert.device.AlertSiren
import id.web.quakealert.device.AlertVibrator
import id.web.quakealert.device.TorchController
import id.web.quakealert.domain.AlertType
import id.web.quakealert.domain.ClockSource
import id.web.quakealert.domain.DisplayLanguage
import id.web.quakealert.domain.LedgerStorageState
import id.web.quakealert.domain.RaiseOutcomeLog
import id.web.quakealert.service.WarningNotifier
import id.web.quakealert.ui.theme.Dimens
import id.web.quakealert.ui.theme.OnboardingBackgroundBrush
import id.web.quakealert.ui.theme.QuakeAlertTheme
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * The full-screen earthquake alert, raised from a push notification's full-screen
 * intent.
 *
 * Deliberately an Activity and not a nav route inside [id.web.quakealert.MainActivity]:
 * it has to open from a process that was not running, over the lock screen, with no
 * user interaction — and a Compose destination cannot be reached from a dead process.
 *
 * **The gate has already run before this Activity exists.** [WarningNotifier] applies
 * [id.web.quakealert.domain.AlertGate] before it builds the notification, so
 * reaching `onCreate` already means "this quake is inside the user's radius". The
 * siren therefore starts here unconditionally.
 *
 * It shares the process-wide [AlertSiren] from [QuakeNetwork] with
 * [WarningViewModel] so overlapping surfaces or `PRELIM -> FINAL` updates cannot
 * stack two looping sirens, while owning its own [TorchController] torn down in
 * [onDestroy].
 */
class WarningActivity : ComponentActivity() {

    private val siren: AlertSiren by lazy { QuakeNetwork.from(applicationContext).alertSiren }

    private val vibrator: AlertVibrator by lazy { QuakeNetwork.from(applicationContext).alertVibrator }

    private val torch by lazy { TorchController(this) }

    private var state by mutableStateOf(
        WarningUiState.ActiveAlert(
            eventId = "",
            intensityValue = "",
            distanceKm = null,
            locationName = "",
        ),
    )

    /**
     * Chrome language for the card (D-030). Frozen from the raising intent's
     * `EXTRA_LANG`, like the intensity label and location it sits beside — the
     * screen is one coherent snapshot of what the raiser decided to show, so a
     * mid-alert language switch does not re-render it. Absent or unrecognised
     * (a pre-change PendingIntent, or anything forged) degrades to EN, the same
     * default every warning component already carries.
     */
    private var lang by mutableStateOf(DisplayLanguage.EN)

    /**
     * Latest-entry token (D-2). Every `onCreate`/`onNewIntent` entry takes a new token;
     * an entry coroutine that resumes from a hydration suspension with an outdated token
     * must not acknowledge, render, sound or stand down the alert for a superseded intent.
     */
    private val entryGate = EntryGenerationGate()

    /**
     * Generation of the entry that established the currently displayed [state] (D-2).
     * Set by `onCreate`, and by `onNewIntent` only at the point its state is committed.
     * While a newer entry is pending this deliberately lags [entryGate], so a terminal
     * publication for the old event cannot close the incoming presentation. The
     * committing entry rechecks the terminal set explicitly, so that publication is
     * not lost either.
     */
    private var displayedEntryGen: Int = 0

    /**
     * Absolute drill auto-end deadline for the currently displayed test event (D-2).
     * Re-arming the same event preserves its original [TEST_AUTO_END_MS] lifetime and
     * only updates the generation allowed to end it; a different test gets a fresh
     * deadline; a committed non-test clears it. Time comes from the process monotonic
     * [ClockSource], never wall-clock time.
     */
    private val testAutoEndTimer: TestAutoEndTimer by lazy {
        TestAutoEndTimer(
            scope = lifecycleScope,
            clock = QuakeNetwork.from(applicationContext).systemClock,
            durationMs = TEST_AUTO_END_MS,
            canEnd = { eventId, armedGen ->
                shouldAutoEndTest(
                    armedGen = armedGen,
                    currentGen = entryGate.currentToken(),
                    displayedGen = displayedEntryGen,
                    armedEventId = eventId,
                    displayedEventId = state.eventId,
                    displayedIsTest = state.isTest,
                )
            },
            onExpired = { onEndTestClicked() },
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        showOverLockScreen()
        enableEdgeToEdge()

        val network = QuakeNetwork.from(applicationContext)
        network.onWarningActivityCreated()
        val coordinator = network.lifecycleCoordinator
        val baseAlert = intent.toActiveAlert()
        val rev = intent.getIntExtra(EXTRA_EVENT_REVISION, 0)
        val rank = intent.getIntExtra(EXTRA_SEMANTIC_RANK, 0)

        // Provisional intent snapshot so the collectors below have an event ID, and so
        // the card never waits on I/O. The terminal gate, B2-A acknowledgment, snapshot
        // merge and siren all run after ensureHydrated() in the coroutine below.
        val myGen = entryGate.begin()
        state = baseAlert
        displayedEntryGen = myGen
        lang = intent.alertLang()
        observeAcceptedAlerts()
        observeStandDown()

        lifecycleScope.launch {
            // UI-1 (D-2): an FSI can arrive before startup hydration finishes. Gate the
            // terminal lookup and acknowledgment on the bounded hydration outcome so a
            // terminal-on-disk event can never be acknowledged or made audible here.
            val hydration = coordinator.ensureHydrated()
            if (!entryGate.isCurrent(myGen)) return@launch
            if (baseAlert.eventId.isNotBlank() && coordinator.isTerminalFastLookup(baseAlert.eventId)) {
                finish()
                return@launch
            }

            // D-2: a degraded/timed-out hydration may still resolve later. Keep L4 fail-open
            // for a legitimate alert, but recheck this exact event once the late outcome
            // arrives and stand the presentation down if the hydrated ledger says terminal.
            if (hydration == LedgerStorageState.DEGRADED_IO_ERROR && baseAlert.eventId.isNotBlank()) {
                val eventId = baseAlert.eventId
                lifecycleScope.launch {
                    val terminal = coordinator.awaitLateHydrationAndCheckTerminal(eventId)
                    if (terminal && entryGate.isCurrent(myGen) && state.eventId == eventId) {
                        finish()
                    }
                }
            }

            // B2-A: presentation acknowledgment (only after hydration resolved).
            coordinator.acknowledgeInAppPresentation(baseAlert.eventId, rev, rank)

            val snap = coordinator.currentSnapshot()
            val latest = if (baseAlert.eventId.isNotBlank()) snap.activeAlerts[baseAlert.eventId] else null
            state = if (latest != null) {
                baseAlert.copy(
                    intensityValue = latest.intensityValue,
                    distanceKm = latest.distanceKm,
                    locationName = latest.locationName,
                    isTest = latest.isTest,
                    isLocalWarning = latest.isLocalWarning,
                    extraActiveCount = snap.extraActiveCount(),
                    isMuted = snap.isMuted(latest.eventId),
                )
            } else {
                baseAlert.copy(
                    extraActiveCount = snap.extraActiveCount(),
                    isMuted = snap.isMuted(baseAlert.eventId),
                )
            }
            lang = latest?.lang ?: intent.alertLang()
            if (!entryGate.isCurrent(myGen)) return@launch
            // D-2: a terminal publication for this event may have arrived while the entry
            // was still pending and been ignored by the generation-guarded collector.
            // Recheck the now-current entry so that publication is never lost.
            if (shouldFinishFromTerminal(
                    displayedGen = displayedEntryGen,
                    currentGen = entryGate.currentToken(),
                    displayedEventId = state.eventId,
                    terminalIds = coordinator.terminalEventIds.value,
                )
            ) {
                finish()
                return@launch
            }
            // Latency stamps (research-only): the full-screen alert is on top, and
            // whether its siren actually began. Nothing here makes a decision the
            // gate did not already make before this Activity exists.
            android.util.Log.i(TAG, RaiseOutcomeLog.fullscreenShown(state.eventId, System.currentTimeMillis()))
            if (!state.isMuted) {
                siren.start()
                vibrator.start()
            }
            if (siren.isActive) {
                android.util.Log.i(TAG, RaiseOutcomeLog.sirenStarted(state.eventId, System.currentTimeMillis()))
            }
            armTestAutoEnd(myGen, state.eventId)
        }

        setContent {
            QuakeAlertTheme {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(OnboardingBackgroundBrush)
                        .systemBarsPadding()
                        .padding(Dimens.ScreenHorizontalPadding),
                ) {
                    ActiveAlertCard(
                        state = state,
                        onMuteClick = ::onMuteClick,
                        onSosLightClick = ::onSosLightClick,
                        onEndTestClick = ::onEndTestClicked.takeIf { state.isTest },
                        lang = lang,
                        modifier = Modifier.fillMaxSize(),
                    )
                }
            }
        }
    }

    /**
     * Observes authoritative accepted alert updates for the currently shown event
     * from [ActiveAlertStore] (CKPT-T04-047).
     *
     * Rules:
     * - Collects lifecycle-aware via [repeatOnLifecycle] in [Lifecycle.State.STARTED].
     * - Only updates the card for [state.eventId]; different event IDs never overwrite
     *   the current warning card.
     * - Updates [extraActiveCount] when other active events change on the board.
     * - Preserves user mute and hardware torch state.
     * - Never restarts the siren for a same-event presentation update.
     */
    private fun observeAcceptedAlerts() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                val coordinator = QuakeNetwork.from(applicationContext).lifecycleCoordinator
                coordinator.snapshot.collect { snap ->
                    if (state.eventId.isBlank()) return@collect
                    val latest = snap.activeAlerts[state.eventId]
                    if (latest != null) {
                        lang = latest.lang
                        state = state.copy(
                            intensityValue = latest.intensityValue,
                            distanceKm = latest.distanceKm,
                            locationName = latest.locationName,
                            isTest = latest.isTest,
                            isLocalWarning = latest.isLocalWarning,
                            extraActiveCount = snap.extraActiveCount(),
                            isMuted = state.isMuted || snap.isMuted(state.eventId),
                        )
                    } else {
                        // Coexisting event set changed (added/evicted/stood-down)
                        state = state.copy(
                            extraActiveCount = snap.extraActiveCount(),
                        )
                    }
                }
            }
        }
    }

    /**
     * A second alert while this screen is up (`launchMode="singleTop"`).
     *
     * Coexistence (D-020, U-011): the new event registers on the shared board
     * and takes focus with its count; older live events are untouched. Mute
     * stays per event on the shared map, so a duplicate of the *same* event
     * keeps the user's mute — silencing a siren must not be undone by a
     * redelivery of the alert that was silenced — while a different event id
     * is a new quake and starts audible again. No second Activity is created.
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val network = QuakeNetwork.from(applicationContext)
        val coordinator = network.lifecycleCoordinator
        val next = intent.toActiveAlert()
        val rev = intent.getIntExtra(EXTRA_EVENT_REVISION, 0)
        val rank = intent.getIntExtra(EXTRA_SEMANTIC_RANK, 0)

        val myGen = entryGate.begin()
        lifecycleScope.launch {
            // UI-1 (D-2): same hydration gate as onCreate — a second FSI must not skip
            // the terminal ledger either.
            val hydration = coordinator.ensureHydrated()
            if (!entryGate.isCurrent(myGen)) return@launch
            if (next.eventId.isNotBlank() && coordinator.isTerminalFastLookup(next.eventId)) {
                finish()
                return@launch
            }

            if (hydration == LedgerStorageState.DEGRADED_IO_ERROR && next.eventId.isNotBlank()) {
                val eventId = next.eventId
                lifecycleScope.launch {
                    val terminal = coordinator.awaitLateHydrationAndCheckTerminal(eventId)
                    if (terminal && entryGate.isCurrent(myGen) && state.eventId == eventId) {
                        finish()
                    }
                }
            }

            // B2-A: presentation acknowledgment (only after hydration resolved).
            coordinator.acknowledgeInAppPresentation(next.eventId, rev, rank)

            val snap = coordinator.currentSnapshot()
            val sameEvent = next.eventId.isNotBlank() && next.eventId == state.eventId
            val resolution = resolveNewIntentState(
                currentState = state,
                currentLang = lang,
                nextFromIntent = next,
                nextLangFromIntent = intent.alertLang(),
                snap = snap,
            )
            if (!entryGate.isCurrent(myGen)) return@launch
            state = resolution.state
            lang = resolution.lang
            // D-2: this entry has now settled the display. It may have kept the current
            // event when a different one is still live, but either way the displayed
            // generation is current again for the terminal collector.
            displayedEntryGen = myGen
            // Recheck the terminal set for the now-current entry: a publication that
            // arrived during the pending window was deliberately ignored by the collector
            // (its generation was stale) and must not be lost.
            if (shouldFinishFromTerminal(
                    displayedGen = displayedEntryGen,
                    currentGen = entryGate.currentToken(),
                    displayedEventId = state.eventId,
                    terminalIds = coordinator.terminalEventIds.value,
                )
            ) {
                finish()
                return@launch
            }
            // D-2: arm a fresh timer for the entry just committed. Re-arming the same test
            // event preserves its original absolute deadline; a different test starts a
            // new one; a non-test commit clears it. An obsolete generation can never end
            // the newer entry because the timer rechecks [shouldAutoEndTest].
            armTestAutoEnd(myGen, state.eventId)
            if (!resolution.cardReplaced) {
                return@launch
            }
            if (!state.isMuted) {
                if (!sameEvent) {
                    siren.release()
                }
                siren.start()
                vibrator.start()
            }
            // Latency stamp (research-only): a coexisting event took the audible
            // channel on an already-shown screen.
            if (siren.isActive && next.eventId.isNotBlank() && !sameEvent) {
                android.util.Log.i(TAG, RaiseOutcomeLog.sirenStarted(next.eventId, System.currentTimeMillis()))
            }
        }
    }

    /**
     * Closes the screen when the server sends the all-clear for the event it
     * shows — and only then (D-020).
     *
     * Collecting the socket here also connects it, which is the point: a device woken
     * by push has no live connection, and without one the red screen would have no
     * way to ever learn the shaking is over except the user dismissing it.
     *
     * Event scoping: a resolve for another live event must not close this
     * screen, and a blank-id legacy resolve closes it only when it is the
     * single live event — otherwise an unscoped all-clear could take down the
     * wrong quake's alarm.
     */
    private fun observeStandDown() {
        // UI-2: Reactive terminalEventIds collector
        lifecycleScope.launch {
            QuakeNetwork.from(applicationContext).lifecycleCoordinator.terminalEventIds.collect { terminalIds ->
                // D-2: only a settled, currently displayed entry may be terminated. While
                // a newer intent is between `entryGate.begin()` and its state commit,
                // [displayedEntryGen] still names the old entry, so a terminal publication
                // for the old event must not close the incoming presentation. The
                // committing entry rechecks this set explicitly afterwards, so a
                // publication inside that window is not lost either.
                if (shouldFinishFromTerminal(
                        displayedGen = displayedEntryGen,
                        currentGen = entryGate.currentToken(),
                        displayedEventId = state.eventId,
                        terminalIds = terminalIds,
                    )
                ) {
                    finish()
                }
            }
        }
        lifecycleScope.launch {
            QuakeNetwork.from(applicationContext).webSocketClient.alerts.collect { message ->
                if (message.type != AlertType.EVENT_RESOLVED) return@collect
                val coordinator = QuakeNetwork.from(applicationContext).lifecycleCoordinator
                val snap = coordinator.currentSnapshot()
                val board = snap.boardState
                val totalLive = (board.fullEntries.keys + board.collapsedIds + snap.activeAlerts.keys).size
                val resolvesThis = message.eventId.isNotBlank() && message.eventId == state.eventId
                val resolvesSingle = message.eventId.isBlank() && totalLive <= 1 &&
                    (board.selectedId() == null || board.selectedId() == state.eventId)
                if (resolvesThis || resolvesSingle) {
                    // D-2: capture the exact event and displayed generation before any
                    // suspension. A newer onNewIntent may commit a different event while
                    // hydration/persistence are in flight; the resolve must still target
                    // its original event but must not close the newer presentation.
                    val targetEventId = resolveStandDownTarget(message.eventId, state.eventId)
                    val resolvedGen = displayedEntryGen
                    val network = QuakeNetwork.from(applicationContext)
                    val t0 = network.systemClock.snapshot().elapsedRealtimeMs
                    coordinator.ensureHydrated()
                    // Global handling: always stand down the event this resolve was for,
                    // never a blank id and never whatever happens to be displayed now.
                    coordinator.standDown(targetEventId, message.eventState)
                    val elapsed = (network.systemClock.snapshot().elapsedRealtimeMs - t0).coerceAtLeast(0L)
                    coordinator.persistTerminalLedgerBounded(elapsed)
                    // Only close the presentation that still belongs to the target.
                    if (shouldFinishAfterEventResolved(
                            resolvedGen = resolvedGen,
                            currentGen = entryGate.currentToken(),
                            displayedGen = displayedEntryGen,
                            displayedEventId = state.eventId,
                            targetEventId = targetEventId,
                        )
                    ) {
                        finish()
                    }
                } else if (message.eventId.isBlank()) {
                    android.util.Log.d(
                        TAG,
                        "blank stand-down ignored; several events live",
                    )
                }
            }
        }
    }

    private fun onMuteClick() {
        val muted = !state.isMuted
        if (muted) {
            siren.mute()
            vibrator.stop()
        } else {
            siren.unmute()
            vibrator.start()
        }
        if (state.eventId.isNotBlank()) {
            QuakeNetwork.from(applicationContext).lifecycleCoordinator.toggleMute(state.eventId)
        }
        state = state.copy(isMuted = muted)
    }

    /**
     * Ends a drill test from the "AKHIRI TES" / "END TEST" control: clears the
     * exact test event's notification and board slot, then closes this screen.
     * Only reachable when the shown event is a test (the control renders
     * exclusively for `isTest`), so a real alert can never take this path.
     */
    private fun onEndTestClicked() {
        QuakeNetwork.from(applicationContext).lifecycleCoordinator.standDown(state.eventId)
        finish()
    }

    /**
     * Arms (or preserves) the absolute auto-end deadline for the committed display.
     *
     * D-2: each test event has one lifetime measured from its first arm. Re-arming the
     * same event at a new generation never extends it; [TestAutoEndTimer] retains the
     * original deadline and the termination path still runs [shouldAutoEndTest] against
     * the committed generation/event/test state.
     */
    private fun armTestAutoEnd(entryGen: Int, eventId: String) {
        testAutoEndTimer.arm(entryGen, eventId, isTest = state.isTest)
    }

    private fun onSosLightClick() {
        if (state.isSosLightOn) {
            torch.stop()
            state = state.copy(isSosLightOn = false, isSosLightUnavailable = false)
            return
        }
        val started = torch.start(lifecycleScope)
        state = state.copy(isSosLightOn = started, isSosLightUnavailable = !started)
    }

    /**
     * Turns the screen on and shows over the keyguard.
     *
     * `setShowWhenLocked` / `setTurnScreenOn` are the API 27+ replacements for the
     * deprecated window flags, and `FLAG_KEEP_SCREEN_ON` is separate from both — it
     * keeps the display awake for the duration of the alert rather than letting the
     * usual timeout black it out mid-quake.
     */
    private fun showOverLockScreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    override fun onDestroy() {
        // Latency stamp (research-only): the audible side of the on-screen
        // event ends with the screen, whatever terminated it (resolve,
        // dismissal or process teardown — indistinguishable here, and the
        // cause says so instead of lying).
        val played = siren.activeSinceMs?.let { System.currentTimeMillis() - it } ?: -1L
        if (state.eventId.isNotBlank()) {
            android.util.Log.i(
                TAG,
                RaiseOutcomeLog.sirenEnded(
                    state.eventId,
                    cause = "activity-ended",
                    playedMs = played,
                    stMs = System.currentTimeMillis(),
                ),
            )
        }
        siren.release()
        vibrator.stop()
        QuakeNetwork.from(applicationContext).onWarningActivityDestroyed()
        torch.stop()
        super.onDestroy()
    }

    private fun Intent.toActiveAlert() = WarningUiState.ActiveAlert(
        eventId = getStringExtra(EXTRA_EVENT_ID).orEmpty(),
        intensityValue = getStringExtra(EXTRA_INTENSITY).orEmpty(),
        // -1 is the "unknown" sentinel because Intent has no nullable Int; the UI
        // renders null as "Distance unknown" rather than inventing a number.
        distanceKm = getIntExtra(EXTRA_DISTANCE_KM, UNKNOWN_DISTANCE).takeIf {
            it != UNKNOWN_DISTANCE
        },
        locationName = getStringExtra(EXTRA_LOCATION_NAME).orEmpty(),
        // Defaults to false, so an intent built before this extra existed — or one
        // forged by anything else on the device — raises an ordinary alert rather
        // than a screen that tells the user to ignore it.
        isTest = getBooleanExtra(EXTRA_IS_TEST, false),
        // Same safe default as isTest: a pre-change PendingIntent, or anything
        // forged, raises an ordinary alert rather than claiming local trust.
        isLocalWarning = getBooleanExtra(EXTRA_IS_LOCAL_WARNING, false),
        // Coexisting live events beyond the one shown (D-020); 0 preserves the
        // single-event card exactly.
        extraActiveCount = getIntExtra(EXTRA_ACTIVE_COUNT, 0).coerceAtLeast(0),
    )

    /**
     * Chrome language frozen from the raising intent (D-030). Absent or
     * unrecognised degrades to EN — the pre-change behaviour — never to a mix.
     */
    private fun Intent.alertLang(): DisplayLanguage = DisplayLanguage.fromTagOrNull(getStringExtra(EXTRA_LANG)) ?: DisplayLanguage.EN

    companion object {
        private const val TAG = "WarningActivity"

        /**
         * Safety timeout for a drill test (one minute): long enough to verify
         * the lock-screen wake, siren and controls, short enough that a
         * forgotten test cleans itself up. Manual "AKHIRI TES" takes the same
         * path sooner.
         */
        const val TEST_AUTO_END_MS = 60_000L
        internal const val EXTRA_EVENT_ID = "event_id"
        internal const val EXTRA_INTENSITY = "intensity_value"
        internal const val EXTRA_DISTANCE_KM = "distance_km"
        internal const val EXTRA_LOCATION_NAME = "location_name"
        internal const val EXTRA_IS_TEST = "is_test"
        internal const val EXTRA_IS_LOCAL_WARNING = "is_local_warning"
        internal const val EXTRA_ACTIVE_COUNT = "active_count"
        internal const val EXTRA_LANG = "lang_tag"
        internal const val EXTRA_EVENT_REVISION = "event_revision"
        internal const val EXTRA_SEMANTIC_RANK = "semantic_rank"
        private const val UNKNOWN_DISTANCE = -1

        /**
         * Intent for the alert screen.
         *
         * `NEW_TASK` and `CLEAR_TOP` are both required: the notification launches this
         * from outside any task of ours, and a stale copy left behind by an earlier
         * quake must not sit under the new one.
         *
         * @param isTest marks a drill, which adds the "TEST" badge to the card. Only
         *   ever true on a debug build; see [WarningUiState.ActiveAlert.isTest].
         * @param isLocalWarning marks an Admin Node local warning (D-036), which
         *   renders the local-warning title and badge. See
         *   [WarningUiState.ActiveAlert.isLocalWarning].
         * @param langTag the chrome language tag frozen at raise time (D-030);
         *   null degrades to EN in [alertLang].
         */
        fun intent(
            context: Context,
            eventId: String,
            intensityValue: String,
            locationName: String,
            distanceKm: Int?,
            isTest: Boolean = false,
            isLocalWarning: Boolean = false,
            activeCount: Int = 0,
            langTag: String? = null,
            eventRevision: Int = 0,
            semanticRank: Int = 0,
        ): Intent = Intent(context, WarningActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_EVENT_ID, eventId)
            putExtra(EXTRA_INTENSITY, intensityValue)
            putExtra(EXTRA_LOCATION_NAME, locationName)
            putExtra(EXTRA_DISTANCE_KM, distanceKm ?: UNKNOWN_DISTANCE)
            putExtra(EXTRA_IS_TEST, isTest)
            putExtra(EXTRA_IS_LOCAL_WARNING, isLocalWarning)
            putExtra(EXTRA_ACTIVE_COUNT, activeCount.coerceAtLeast(0))
            putExtra(EXTRA_LANG, langTag)
            putExtra(EXTRA_EVENT_REVISION, eventRevision)
            putExtra(EXTRA_SEMANTIC_RANK, semanticRank)
        }

        /**
         * Minimal fallback Intent preserving mandatory D7 identity/classification metadata
         * (`EXTRA_EVENT_ID`, Boolean `EXTRA_IS_TEST`, Boolean `EXTRA_IS_LOCAL_WARNING`) and
         * revision/rank tuple (`EXTRA_EVENT_REVISION`, `EXTRA_SEMANTIC_RANK`) while omitting
         * optional formatting extras (CKPT-T04-058 D5 / D7 / B2-A).
         */
        fun minimalFallbackIntent(
            context: Context,
            eventId: String,
            isTest: Boolean,
            isLocalWarning: Boolean,
            eventRevision: Int = 0,
            semanticRank: Int = 0,
        ): Intent = Intent(context, WarningActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            putExtra(EXTRA_EVENT_ID, eventId)
            putExtra(EXTRA_IS_TEST, isTest)
            putExtra(EXTRA_IS_LOCAL_WARNING, isLocalWarning)
            putExtra(EXTRA_EVENT_REVISION, eventRevision)
            putExtra(EXTRA_SEMANTIC_RANK, semanticRank)
        }

        internal data class NewIntentResolution(
            val state: WarningUiState.ActiveAlert,
            val lang: DisplayLanguage,
            val cardReplaced: Boolean,
        )

        /**
         * Resolves the resulting [WarningUiState.ActiveAlert] and [DisplayLanguage] on [onNewIntent]
         * using the authoritative [id.web.quakealert.service.CoordinatorSnapshot] (recognizing both
         * board-allocated alerts and slotless B2-A active alerts without allocating phantom board slots).
         */
        internal fun resolveNewIntentState(
            currentState: WarningUiState.ActiveAlert,
            currentLang: DisplayLanguage,
            nextFromIntent: WarningUiState.ActiveAlert,
            nextLangFromIntent: DisplayLanguage,
            snap: id.web.quakealert.service.CoordinatorSnapshot,
        ): NewIntentResolution {
            val sameEvent = nextFromIntent.eventId.isNotBlank() && nextFromIntent.eventId == currentState.eventId
            val currentLive = currentState.eventId.isNotBlank() && snap.isEventActive(currentState.eventId)

            if (!sameEvent && currentLive) {
                // A different event cannot overwrite the current warning card while current is still live
                // (including when current is an active slotless B2-A alert in snap.activeAlerts).
                return NewIntentResolution(
                    state = currentState.copy(
                        extraActiveCount = snap.extraActiveCount(),
                    ),
                    lang = currentLang,
                    cardReplaced = false,
                )
            }

            val latest = if (nextFromIntent.eventId.isNotBlank()) snap.activeAlerts[nextFromIntent.eventId] else null
            val resolvedLang = latest?.lang ?: nextLangFromIntent
            val resolvedState = nextFromIntent.copy(
                intensityValue = latest?.intensityValue ?: nextFromIntent.intensityValue,
                distanceKm = latest?.distanceKm ?: nextFromIntent.distanceKm,
                locationName = latest?.locationName ?: nextFromIntent.locationName,
                isTest = latest?.isTest ?: nextFromIntent.isTest,
                isLocalWarning = latest?.isLocalWarning ?: nextFromIntent.isLocalWarning,
                isMuted = if (sameEvent) {
                    currentState.isMuted || snap.isMuted(nextFromIntent.eventId)
                } else {
                    snap.isMuted(nextFromIntent.eventId)
                },
                isSosLightOn = currentState.isSosLightOn,
                isSosLightUnavailable = currentState.isSosLightUnavailable,
                extraActiveCount = snap.extraActiveCount(),
            )
            return NewIntentResolution(
                state = resolvedState,
                lang = resolvedLang,
                cardReplaced = true,
            )
        }
    }
}

/**
 * Monotonic latest-entry token for [WarningActivity] (D-2).
 *
 * Every `onCreate`/`onNewIntent` entry takes a new token. Entry coroutines that suspend
 * (hydration, late-hydration recheck) must re-check [isCurrent] before acknowledging,
 * rendering, sounding, or finishing, so a superseded intent can neither present nor
 * terminate the newer intent's alert.
 */
internal class EntryGenerationGate {
    private var latest: Int = 0

    @Synchronized
    fun begin(): Int = ++latest

    @Synchronized
    fun isCurrent(token: Int): Boolean = token == latest

    @Synchronized
    fun currentToken(): Int = latest
}

/**
 * Smallest production policy for a drill's absolute auto-end deadline (D-2).
 *
 * The lifetime is measured from the first arm for a given test event. Re-arming the
 * same event preserves that deadline and only updates the generation allowed to end it,
 * so duplicate/non-replacing intents cannot extend the drill. A different event starts a
 * fresh deadline; a non-test arm clears the deadline. Every expiry runs [canEnd] (in
 * production [shouldAutoEndTest]) before [onExpired], so a timer that fires while a newer
 * entry is pending leaves the expired deadline intact for the next arm of the same event.
 *
 * [clock] must be monotonic (production uses [ClockSource] backed by elapsed realtime).
 * [scope] is injected so the Activity can bind the timer to its lifecycle and tests can
 * drive it with the coroutine test scheduler.
 */
internal class TestAutoEndTimer(
    private val scope: CoroutineScope,
    private val clock: ClockSource,
    private val durationMs: Long,
    private val canEnd: (eventId: String, armedGen: Int) -> Boolean,
    private val onExpired: (eventId: String) -> Unit,
) {
    private var eventId: String? = null
    private var deadlineElapsedMs: Long = 0L
    private var armedGen: Int = 0
    private var job: Job? = null

    fun arm(entryGen: Int, eventId: String, isTest: Boolean) {
        if (!isTest) {
            clear()
            return
        }
        val now = clock.snapshot().elapsedRealtimeMs
        if (eventId != this.eventId) {
            this.eventId = eventId
            deadlineElapsedMs = now + durationMs
        }
        armedGen = entryGen
        schedule(now)
    }

    fun clear() {
        job?.cancel()
        job = null
        eventId = null
        deadlineElapsedMs = 0L
        armedGen = 0
    }

    private fun schedule(now: Long) {
        job?.cancel()
        val remaining = (deadlineElapsedMs - now).coerceAtLeast(0L)
        if (remaining == 0L) {
            // The deadline already elapsed while another entry was pending (or the
            // process was asleep). Fire immediately for the entry that just committed.
            fire()
        } else {
            job = scope.launch {
                delay(remaining)
                fire()
            }
        }
    }

    private fun fire() {
        val id = eventId ?: return
        if (!canEnd(id, armedGen)) {
            // A newer entry is pending: retain the expired deadline. The next arm for
            // this same event schedules with zero remaining and ends it immediately.
            return
        }
        job = null
        eventId = null
        deadlineElapsedMs = 0L
        armedGen = 0
        onExpired(id)
    }
}

/**
 * D-2: the event a server resolve must stand down.
 *
 * A scoped resolve names its own event. A legacy blank-id all-clear targets the event
 * that was displayed when the decision was made, captured before any suspension, so a
 * later `onNewIntent` can never be stood down by the old all-clear.
 */
internal fun resolveStandDownTarget(messageEventId: String, displayedEventId: String): String = messageEventId.ifBlank { displayedEventId }

/**
 * D-2: whether a resolve may close the screen after `ensureHydrated()` and
 * `persistTerminalLedgerBounded()` have suspended. It may only do so if it is still the
 * same entry generation and the exact event the resolve targeted is still displayed.
 */
internal fun shouldFinishAfterEventResolved(
    resolvedGen: Int,
    currentGen: Int,
    displayedGen: Int,
    displayedEventId: String,
    targetEventId: String,
): Boolean = targetEventId.isNotBlank() &&
    resolvedGen == currentGen &&
    displayedGen == resolvedGen &&
    displayedEventId == targetEventId

/**
 * D-2: whether a terminal publication may close the screen. It may only do so for the
 * settled, currently displayed entry: a publication for the previous event must not
 * finish a newer entry whose state is still pending.
 */
internal fun shouldFinishFromTerminal(
    displayedGen: Int,
    currentGen: Int,
    displayedEventId: String,
    terminalIds: Set<String>,
): Boolean = displayedGen == currentGen &&
    displayedEventId.isNotBlank() &&
    displayedEventId in terminalIds

/**
 * D-2: whether a drill auto-end timer may still end the test. The timer may only fire
 * for the entry that armed it: that entry must still be current, the display must still
 * belong to it, the displayed event must be the armed event, and it must still be a test.
 */
internal fun shouldAutoEndTest(
    armedGen: Int,
    currentGen: Int,
    displayedGen: Int,
    armedEventId: String,
    displayedEventId: String,
    displayedIsTest: Boolean,
): Boolean = armedGen == currentGen &&
    displayedGen == armedGen &&
    displayedEventId == armedEventId &&
    displayedIsTest
