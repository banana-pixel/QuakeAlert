# AI Slop Remediation Plan - QuakeAlert26

- **Date:** 2026-11-30 UTC
- **Status:** COMPLETE (Revision `d`, 2026-12-01). All 19 tasks executed; final gates green on `c980df7`. See §0.1.
- **Revision:** `d` - Completion record added after execution: 20 commits ahead of `origin/main` at `566d241`, executed commits `9ca378e..c980df7`. The original execution specification is retained unchanged below for traceability.
- **Revision history:** `c` - pre-solved execution spec; `b` - decision round; `a` - initial audit plan.
- **Inputs:** two read-only audits performed 2026-11-30: a general code audit and a web-taxonomy audit ("AI slop" tells from deslop, slopguard, scanaislop, builder.io), plus direct working-tree verification on 2026-11-30.
- **Posture:** planning artifact only. It does not deploy, merge, or change production. `contracts/ > PROJECT_RULES.md > docs/DECISIONS.md > docs/CURRENT_STATE.md > ROADMAP.md > docs/*.md prose` still decides. Where this file and a higher source disagree, the higher source wins.

Evidence labels: `[FACT]` verified by direct read; `[MEAS]` produced by the audit scripts in Appendix B; `[INFER]` interpretation built on the labelled facts; `[DECISION]` owner must choose; `[UNKNOWN]` not answerable from the repo.

---

## 0. Execution Record and Original Preconditions

### 0.1 Completion summary (2026-12-01)

All tasks in this plan were executed between 2026-11-30 and 2026-12-01. The plan is
retained as the execution record; do not re-run it.

| Task | Status | Commit(s) |
|---|---|---|
| `A1` two-tier update banner | DONE | `445e29e` |
| `A2` dead `RaiseOutcomeLog` helpers | DONE | `6128c0d` |
| `A3` test-only API visibility | DONE | `eb9c9f3` |
| `A4` `onCleared` teardown | DONE | `9ca378e` |
| `A5` moderation hardening + `D-047` | DONE | `fbef1fd`, `49c3eec`, `4467aaf` |
| `B1` FCM token lookup helper | DONE | `4fb06a0` |
| `B2` periodic purge helper | DONE | `9664fc6` |
| `B3` admin edge acknowledge helper | DONE | `7a489ab` |
| `B4` PRELIM frame base | DONE | `17901b7` |
| `B5` Bearer parser | DONE | `36b42c7` |
| `B9` UUID pattern rename | DONE | `8f9395a` |
| `C1` unused imports | DONE | `840a2cc`, `6d03f39` |
| `C2` ratcheted Spotless + ktlint | DONE | `037e3e1`, `c980df7` |
| `D1` stale comments/docs | DONE | `4467aaf` |
| `D2` comment policy | DONE | `096355c` |
| `E1` commit-scope convention | DONE | `096355c` |
| `F1` server gate | GREEN | `f03d791`, `2767cdf` |
| `F2` Android gate | GREEN | no dedicated commit |
| `F3` regression tests | DONE | tests shipped with `B1`-`B5` |

Final verification on `c980df7`:

| Gate | Result |
|---|---|
| `gofmt -l .` | 0 files |
| `go build ./...` | pass |
| `go vet ./...` | pass |
| `go test -race -count=1 ./...` | pass, 10/10 packages |
| `./gradlew spotlessCheck` | pass |
| `./gradlew testDebugUnitTest lintDebug` | pass |
| `./gradlew assembleDebug` | pass |
| `.github/workflows/ci.yml` | valid YAML, no duplicate keys |

The Spotless unused-import rule was verified by a controlled experiment: injecting a new
unused import into a ratcheted file makes `spotlessCheck` fail, and the file was restored
afterward.

Known residuals, recorded rather than hidden:

- 12 unused imports remain in Android test sources. They are outside the original `C1`
  scope and are grandfathered by the Spotless ratchet. The rule now fails on any new
  unused import; the old files will be cleaned when touched.
- Commit `037e3e1` bundled the Spotless adoption with pre-existing Android polish. The
  history is not rewritten; the `CONTRIBUTING.md` scope rule governs future commits.
- The preconditions in §0.2 are historical. The tree was clean apart from three untracked
  files at completion: `AGENTS.md`, `PROJECT_CONTEXT.txt`, and this plan (committed
  immediately after this record was written).

### 0.2 Historical working-tree snapshot (`HEAD = 566d241` on `main`, 2026-11-30)

- **Pre-existing unrelated dirty files (DO NOT revert, overwrite, or stage into remediation commits):**
  - `android/app/src/main/java/id/web/quakealert/device/AlertVibrator.kt` (`USAGE_ALARM` vibration update)
  - `android/app/src/main/java/id/web/quakealert/ui/app/AppRoot.kt` (`isAlarmVolumeLow` / `onAdjustVolume` wiring)
  - `android/app/src/main/java/id/web/quakealert/ui/app/AppViewModel.kt` (`isAlarmVolumeLow` / `openAlarmVolumeSlider`)
  - `android/app/src/main/java/id/web/quakealert/ui/common/QuakeStateComponents.kt` (card background polish)
  - `android/app/src/main/java/id/web/quakealert/ui/main/MainScreen.kt` (`LowVolumeBanner`)
  - Untracked: `AGENTS.md`, `PROJECT_CONTEXT.txt`
- **Pre-existing in-progress remediation files (part of this plan):**
  - `android/app/src/main/java/id/web/quakealert/ui/warning/WarningViewModel.kt` (already has the 2-line `A4` `vibrator.stop()` fix at lines 1008-1015)
  - `server/internal/api/chat.go` (already has the 4-line `A5` `isFlaggedByOpenAIModeration` call at lines 323-326)
  - Untracked: `server/internal/api/chat_moderation_ai.go` (`A5`), `server/internal/api/chat_moderation_ai_test.go` (`A5`), `docs/planning/ai-slop-remediation.md`
- **Pre-flight requirement before starting Phase 2 (`A1`):** Because `AppRoot.kt`, `AppViewModel.kt`, and `MainScreen.kt` currently carry uncommitted alarm-volume banner edits, commit or stash those unrelated Android changes BEFORE running `A1`, OR verify `git diff --cached` contains only `A1` hunks before committing `A1`.

### 0.3 Mandatory executor rules (historical; retained for reference)

1. Execute **one task ID per turn/commit** in exact Phase order (§6). Never batch tasks.
2. Never run `git add -A`, `git add .`, `git commit -a`, `git checkout -- .`, `git reset --hard`, or `git clean`. Always stage explicit file paths (`git add <file1> <file2>`) and inspect `git diff --cached` before committing.
3. Read each target file before editing and verify line anchors match the task spec.
4. Never edit any pattern listed in §5 ("Deliberately not fixed").
5. Never put an em dash (`U+2014`) in prose, code comments, or Android UI copy (`CONTRIBUTING.md:89` and CI `IndonesianCopyTest` / `No em dash in user-visible Android strings` enforce plain hyphens `-`).
6. **STOP and escalate immediately** (do not improvise) whenever any condition in a task's `Escalate if:` list triggers.

---

## 1. Purpose, Scope, and Non-Negotiable Constraints

### 1.1 In scope

Remove or contain the AI-slop tells that survived the audit:

1. Dead / test-only / speculative code, and the missing optional-update prompt (§4.1).
2. Duplicated implementations in server hot paths (§4.2).
3. Kotlin hygiene: 33 unused imports, one lifecycle misindent (§4.3).
4. Stale comments and doc contradictions (§4.3).
5. Commit-scope discipline (§4.3).
6. Verification and regression gates (§4.4).

### 1.2 Out of scope

- **Moderation policy.** `O-4` is decided: the OpenAI path ships **disabled** (no API key), with an ADR (`D-047`) recording why and what would enable it. This plan gates the in-progress implementation (`A5`) and does not expand the filter.
- **Mass comment deletion.** The repo's rationale comments are a strength. Only fix factually stale comments; do not strip "why" comments.
- **Threshold, lifecycle, confirmation, radius, or audience changes.** Nothing here may alter life-safety behavior. Every refactor is behavior-preserving.
- **New dependencies or lint plugins** unless `O-2` explicitly approves them (`C2` Spotless + ktlint is approved).
- **Rewriting large files.** Splitting `run()`, `BuildTimeline`, or the Kotlin coordinators is a separate architectural program, not slop cleanup.

### 1.3 Non-negotiable constraints

- No behavior change in `server/internal/dispatch`, `server/internal/event`, or `server/internal/api` auth paths without a characterization test first.
- One concern per commit. Version bumps always get their own commit.
- Do not delete a test to make a refactor pass. Rewrite it against the new seam.
- Do not remove the intentional contract mirrors (`stationIDPattern` copies, `HaversineKm` wrapper). See §5.

All owner decisions (`O-1` through `O-5`) are closed and recorded in §9.

---

## 2. Baseline Evidence

| ID | Finding | Severity | Evidence |
|---|---|---|---|
| A1 | No optional-update banner exists; the dismissal path is dead and would dismiss the *required* banner. `isRecommended` actually means `current < min_supported` | P0 | `AppUpdateInfo.kt:38`; `AppUpdateChecker.kt:42,47,96-99,145`; `AppSettingsRepository.kt:224,226,227,256`; `MainScreen.kt:493-497`; `AppUpdateCheckerTest.kt:179` |
| A2 | Three `RaiseOutcomeLog` methods used only by tests | P1 | `domain/RaiseOutcomeLog.kt:34,38,71`; `domain/RaiseOutcomeLogTest.kt:69,77`; `domain/ActiveAlertBoardTest.kt:221` |
| A3 | Test-only public API in Kotlin; Go counter getters are deliberately exported | P2 | `domain/TombstoneRegistry.kt:91` (only `TombstonePoolTest`); `counters.go:216` (tests plus documented read-only contract) |
| A4 | `vibrator.stop()` misindented inside the activity-active guard (2-line code move already applied in working tree; KDoc comment update + clean commit remain) | P1 | `WarningViewModel.kt:1002-1015` |
| A5 | Third-party moderation call: ordering and tests now in place; still undocumented and defaults to a half-built control | P0 | `chat.go:323` after `:295,305,319`; `chat_moderation_ai.go:57-123`; `chat_moderation_ai_test.go` (untracked) |
| B1 | Three near-identical FCM token lookups | P1 | `broadcast.go:96`; `event_frame.go:202`; `dispatcher.go:483` |
| B2 | Two identical periodic purge loops | P1 | `main.go:681,820` |
| B3 | Two identical admin-edge acknowledge methods | P1 | `tracker.go:402,421` |
| B4 | Two duplicated PRELIM frame builders | P1 | `prelim_warning.go:205,232` |
| B5 | Duplicated Bearer parsing in auth middlewares | P1 | `middleware.go:28,59` |
| B6 | Three `getEnv*` parser clones (accepted in §5) | P3 | `config.go:547,557,567` |
| B7 | Two identical `pruneLocked` loops (accepted in §5) | P3 | `chat_burst.go:64`; `ratelimit.go:59` |
| B8 | Two identical user-column SQL wrappers (accepted in §5) | P3 | `store.go:576,675` |
| B9 | UUID regex named for one contract, reused for user/message IDs | P2 | `chat.go:33,240`; `admin_chat.go:25,58` |
| C1 | 33 unused Kotlin imports across 11 files | P2 | Appendix A |
| D1 | Stale comments contradict code/docs (note: `docs/CHAT_DESIGN.md:27` is historical P2P mesh rationale and must NOT be edited) | P1 | `chat.go:23-25`; `docs/CHAT_DESIGN.md:174-175,178-179` |
| E1 | Drive-by commits mix behavior, polish, and version bumps | P3 | `566d241` (5 concerns); `a5d4086`; `d2b3aad` |

Verified absent in this pass: unsafe Go type assertions (0), hallucinated Go dependencies (0), dead compose env keys (0), TODO/stub bodies (0), `@Ignore`/skipped tests (0 besides two conditional DB guards), tautological tests (heuristic scan clean).

Verified baseline test run (2026-11-30): `cd server && go test ./internal/api/... ./internal/dispatch/... ./internal/event/... ./cmd/... -count=1` all pass.

---

## 3. Execution Strategy for Low-Effort AI Models

Low-effort execution is safe for every task below because all cross-file semantics, concurrency locks, security checks, and API seams were designed up front in Revision `c`.

### 3.1 Pre-Solved Execution Table

| Task | Phase | Files | Risk Class | Parallel / Serial | Commit Subject Prefix |
|---|---|---|---|---|---|
| `A4` | 1 | 1 | Low | Serial | `fix(android):` |
| `A2` | 1 | 3 | Low | Parallelizable (disjoint from C1) | `refactor(android):` |
| `C1` | 1 | 11 | Low | Serial (after A4/A2) | `chore(android):` |
| `A5a` | 1 | 3 | High - review diff | Serial | `fix(server):` |
| `A5b` | 1 | 4 | Low | Serial (after A5a) | `docs(deploy):` |
| `D1` | 1 | 2 | Low | Serial (after A5b) | `docs(server):` |
| `A1` | 2 | 8 | High - review diff | Serial (after Phase 1) | `feat(android):` |
| `A3` | 2 | 2 | Low | Serial (after A1) | `refactor:` |
| `B1` | 3 | 4 | High - review diff | Serialized | `refactor(server):` |
| `B2` | 3 | 2 | Medium | Serialized | `refactor(server):` |
| `B3` | 3 | 2 | Medium | Serialized (with B4 in `internal/event`) | `refactor(server):` |
| `B4` | 3 | 2 | High - review diff | Serialized (with B3 in `internal/event`) | `refactor(server):` |
| `B5` | 3 | 2 | High - review diff | Serialized (with B9 in `internal/api`) | `refactor(server):` |
| `B9` | 3 | 2 | Low | Serialized (after B5) | `refactor(server):` |
| `C2` | 4 | 4 | High - review diff | Serial | `chore(android):` |
| `D2`+`E1` | 4 | 1 | Low | Serial | `docs(process):` |
| `F1` | 5 | 0 | Low | Serial | - |
| `F2` | 5 | 0 | Low | Serial | - |
| `F3` | 5 | 0 | Medium | Serial | - |

### 3.2 Commit Trailer & Review Policy

- Record the model tier and effort in every commit trailer: `AI-Model: <model>; AI-Effort: low`.
- Every **High - review diff** task (`A5a`, `A1`, `B1`, `B4`, `B5`, `C2`) requires a separate human or fresh-session diff review pass before merging.

---

## 4. Exact Task Specifications (Zero Ambiguity)

Each task is independently reversible. "Rollback" means `git revert <commit>`; no task requires a data migration.

### 4.1 Correctness and dead code

#### A4 - Finalize `WarningViewModel.onCleared` teardown

- **Priority:** P1
- **Phase:** 1
- **Files:**
  - `android/app/src/main/java/id/web/quakealert/ui/warning/WarningViewModel.kt`
- **Invariant protected:** `WarningActivity.kt` has zero `AlertVibrator` references (only shared `siren` and its own `torch`). `WarningViewModel` owns `private val vibrator = AlertVibrator(application)` (`WarningViewModel.kt:163`), and `AlertVibrator.stop()` (`AlertVibrator.kt:81-89`) is unconditional. Moving `vibrator.stop()` outside `if (!network.isWarningActivityActive)` is ALREADY applied in the working tree (`WarningViewModel.kt:1008-1015`).
- **Exact changes:**
  1. Update only the KDoc block at `WarningViewModel.kt:1002-1007` so it accurately explains all three effects: `siren.release()` is gated on `!network.isWarningActivityActive` because `siren` is shared with `WarningActivity`, while `vibrator.stop()` and `torch.stop()` are owned by this ViewModel and stopped unconditionally.
  2. Keep lines `1008-1015` as-is.
- **Exact tests:** Do not add an Android instrumentation test for this.
- **Verification commands & expected output:**
  ```bash
  cd android && ./gradlew --no-daemon :app:compileDebugKotlin testDebugUnitTest lintDebug
  ```
  Expect `BUILD SUCCESSFUL`.
- **Commit message:** `fix(android): stop AlertVibrator unconditionally in WarningViewModel.onCleared`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `WarningViewModel.kt:1008-1015` does not match the expected `onCleared()` structure, or `compileDebugKotlin` / `lintDebug` fails.

#### A2 - Delete dead `RaiseOutcomeLog` methods

- **Priority:** P1
- **Phase:** 1
- **Files:**
  - `android/app/src/main/java/id/web/quakealert/domain/RaiseOutcomeLog.kt`
  - `android/app/src/test/java/id/web/quakealert/domain/RaiseOutcomeLogTest.kt`
  - `android/app/src/test/java/id/web/quakealert/domain/ActiveAlertBoardTest.kt`
- **Invariant protected:** Dead log factories kept alive only by tests are removed without touching live raise-path logging (`shown`, `gatedOut`, `expired`, `superseded`, `collapsedIntoCount`, and all latency stamps).
- **Exact changes:**
  1. `RaiseOutcomeLog.kt`: delete `duplicateSuppressed` (lines 33-35), `notificationPosted` (lines 37-39), and `promotedSilent` (lines 66-72) including their KDocs. Keep all other methods.
  2. `RaiseOutcomeLogTest.kt`: delete tests `duplicate-suppressed carries id` (lines 67-73) and `notification posted carries id` (lines 75-81).
  3. `ActiveAlertBoardTest.kt`: inside `concurrency log lines carry ids and never position` (lines 213-225), delete only lines 221-224 (`val promoted = RaiseOutcomeLog.promotedSilent("A")` and its 3 assertions). Keep `superseded` and `collapsed` assertions.
- **Exact tests:** Existing `RaiseOutcomeLogTest` and `ActiveAlertBoardTest` suites pass after removing the dead assertions.
- **Verification commands & expected output:**
  ```bash
  grep -rn "duplicateSuppressed\|notificationPosted\b\|promotedSilent" android/app/src/
  ```
  Expect empty output (exit 1).
  ```bash
  cd android && ./gradlew --no-daemon :app:compileDebugKotlin testDebugUnitTest
  ```
  Expect `BUILD SUCCESSFUL`.
- **Commit message:** `refactor(android): remove unused RaiseOutcomeLog helpers`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `grep` finds any production caller for `duplicateSuppressed`, `notificationPosted`, or `promotedSilent`.

#### C1 - Remove 33 unused Kotlin imports

- **Priority:** P2
- **Phase:** 1
- **Files:** All 11 full repo-relative paths listed in Appendix A.
- **Invariant protected:** Removal of unused imports does not alter delegation (`getValue`/`setValue`), resource resolution, or unrelated dirty edits in `WarningViewModel.kt`.
- **Exact changes:** Remove ONLY the 33 exact import lines listed in Appendix A. Do NOT remove `getValue`/`setValue`. Do NOT disturb unrelated edits in `WarningViewModel.kt`.
- **Exact tests:** Existing Android unit tests.
- **Verification commands & expected output:**
  1. Run the exact Python check in Appendix A -> must print `TOTAL: 0`.
  2. Run:
     ```bash
     cd android && ./gradlew --no-daemon :app:compileDebugKotlin testDebugUnitTest lintDebug
     ```
     Expect `BUILD SUCCESSFUL`.
- **Commit message:** `chore(android): remove 33 unused Kotlin imports`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Removing any listed import causes a compile error (e.g., implicit extension/operator import).

#### A5a - Harden OpenAI moderation code & tests

- **Priority:** P0
- **Phase:** 1 (Commit 1 of A5)
- **Files:**
  - `server/internal/api/chat_moderation_ai.go`
  - `server/internal/api/chat_moderation_ai_test.go`
  - `server/internal/api/chat.go` (already has lines 323-326 in working tree; verify ordering is after per-user limiter `:295`, IP burst `:305`, and duplicate check `:319`; do NOT change lines 23-25 here - `D1` handles comments)
- **Invariant protected:** External moderation egress runs only after rate limits and duplicate checks, fails open with `Warn` log + counter on non-routine errors, and sends only `model` and `input` (message body).
- **Exact changes in `server/internal/api/chat_moderation_ai.go`:**
  1. Import `"sync/atomic"`.
  2. Add `openAIModerationFailOpen atomic.Uint64` and `func openAIModerationFailOpenCount() uint64 { return openAIModerationFailOpen.Load() }`.
  3. Add comment on `openAIModerationEndpoint` and `openAIModerationClient` noting they are injectable test seams and tests mutating them must run serially (no `t.Parallel()`) and restore via `t.Cleanup`.
  4. Add data-minimization comment on `openAIModerationRequest`: only `model` and `input` (raw message body) leave the server; never add user ID, pseudonym, location, or IP.
  5. Increment `openAIModerationFailOpen.Add(1)` on every non-routine fail-open branch: marshal error, request-build error, `Do(req)` error, non-200 status, JSON decode error, AND `len(out.Results) == 0`.
  6. On `len(out.Results) == 0`: add `if log != nil { log.Warn("openai moderation empty results") }` and `openAIModerationFailOpen.Add(1)` before `return false`.
  7. Keep `apiKey == ""` silent (no warn log, no counter increment).
- **Exact tests to add in `server/internal/api/chat_moderation_ai_test.go`:**
  - Keep existing 4 subtests in `TestOpenAIModeration` (do not call `t.Parallel()`).
  - Add 7 subtests inside `TestOpenAIModeration`:
    1. `200 below threshold allows message` (`flagged:false`, `harassment:0.10` -> `false`).
    2. `payload contains only model and input` (decode request body into `map[string]any`, assert `len(raw) == 2`, `raw["model"] == "omni-moderation-latest"`, `raw["input"] == "halo gempa"`).
    3. `401 fails open and increments counter` (check delta == 1).
    4. `500 fails open and increments counter` (check delta == 1).
    5. `timeout fails open and increments counter` (handler blocks on `<-r.Context().Done()`, override `openAIModerationClient = &http.Client{Timeout: 50 * time.Millisecond}` -> `false`, delta == 1).
    6. `malformed json fails open and increments counter` (body `{bad` -> `false`, delta == 1).
    7. `empty results logs warn and increments counter` (body `{"results":[]}`, capture `slog.New(slog.NewTextHandler(&buf, nil))`, assert `strings.Contains(buf.String(), "openai moderation empty results")` and delta == 1).
  - Add `TestCreateChatMessage_ThrottledRequestSkipsOpenAIModeration` (serial, restores endpoint/client): use `httptest.NewServer` incrementing `var hits atomic.Int32`, `t.Setenv("OPENAI_MODERATION_API_KEY", "test-key")`, `_, h := chatServer(&fakeRepo{}, NewMemoryRateLimiter(), nil)`. Assert:
    1. First send by `"u-1"` -> `201`, `hits.Load() == 1`.
    2. Second immediate send by `"u-1"` -> `429` (per-user window), `hits.Load() == 1` (zero extra egress).
    3. Send by `"u-dup"` against a repo with `lastChat: &store.ChatMessage{Body: "butuh bantuan", CreatedAt: time.Now()}` -> `429` (duplicate check), `hits.Load() == 1` (zero extra egress).
    4. Burst over `chatIPBurstMax` from one IP -> final request returns `429` with zero extra egress on the throttled request.
- **Verification commands & expected output:**
  ```bash
  cd server && go test ./internal/api/... -race -count=1 && go vet ./...
  ```
  Expect PASS with zero network egress.
- **Commit message:** `fix(server): harden fail-open logging, counters, and tests for optional OpenAI moderation`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `chat.go:323-326` is not after per-user limiter, IP burst, and duplicate check, or any `internal/api` test fails.

#### A5b - Document disabled-by-default moderation & record ADR `D-047`

- **Priority:** P0
- **Phase:** 1 (Commit 2 of A5)
- **Files:**
  - `deploy/docker-compose.prod.yml`
  - `deploy/.env.prod.example`
  - `deploy/README.md`
  - `docs/DECISIONS.md`
- **Invariant protected:** `OPENAI_MODERATION_API_KEY` is documented as optional and off by default (`O-4`), and `D-047` records data minimization, fail-open rationale, and enable trigger.
- **Exact changes:**
  1. `deploy/docker-compose.prod.yml`: add `OPENAI_MODERATION_API_KEY: ${OPENAI_MODERATION_API_KEY:-}` with an Indonesian comment right after `APP_RELEASE_NOTES` (line 145).
  2. `deploy/.env.prod.example`: add a matching optional section with `OPENAI_MODERATION_API_KEY=` at the bottom after line 105.
  3. `deploy/README.md`: add `## Optional features (off by default)` documenting `OPENAI_MODERATION_API_KEY` as off by default, fail-open, citing `D-047`.
  4. `docs/DECISIONS.md`: add `### D-047 - Optional OpenAI chat moderation ships disabled by default (2026-11-30)` right after `D-046` and before `## Superseded decisions` (line 1702). Include Context, Decision (data minimization: message body only; disabled default; fail-open rationale; third-party retention note; enforced local floor; enable trigger: production abuse evidence + published disclosure), and Reversibility.
- **Exact tests:** None (docs/config).
- **Verification commands & expected output:**
  ```bash
  cd deploy && API_DOMAIN=ci.example.test MQTT_DOMAIN=broker.ci.example.test ACME_EMAIL=ci@example.test POSTGRES_PASSWORD=check MASTER_KEY_HEX=00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff JWT_SECRET=0123456789abcdef0123456789abcdef MQTT_SERVER_PASSWORD=check MQTT_MONITOR_PASSWORD=check docker compose -f docker-compose.prod.yml config -q
  ```
  (If `docker` is unavailable locally, validate YAML syntax via Python `yaml.safe_load`.) Confirm `D-047` appears in `docs/DECISIONS.md` before `## Superseded decisions` with zero em dashes.
- **Commit message:** `docs(deploy): document disabled-by-default OpenAI moderation and record D-047`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `docker compose config -q` fails or `D-046` / `## Superseded decisions` anchors have moved.

#### D1 - Fix stale moderation comments and docs

- **Priority:** P1
- **Phase:** 1 (immediately after `A5b`, closing A5 checklist item 8 before Phase 2)
- **Files:**
  - `server/internal/api/chat.go`
  - `docs/CHAT_DESIGN.md`
- **Invariant protected:** Documentation matches code; historical P2P BLE mesh rationale at `docs/CHAT_DESIGN.md:27` is preserved untouched.
- **Exact changes:**
  1. `server/internal/api/chat.go:23-25`: rewrite `chatSendWindow` comment to say chat enforces rate limits plus local content filters (blocklist, link ban, char-spam check), and optional OpenAI moderation (`docs/DECISIONS.md` `D-047`) ships disabled by default.
  2. `docs/CHAT_DESIGN.md:174-175`: clarify admin message deletion and user mute now exist (`server/internal/api/admin_chat.go`), while user-facing block/report and `is_admin` UI remain unbuilt.
  3. `docs/CHAT_DESIGN.md:178-179`: replace `"Tidak ada moderasi konten otomatis"` with an accurate statement: local blocklist, link ban, and char-spam filters are always active; optional OpenAI moderation exists in code but ships disabled by default (`docs/DECISIONS.md` `D-047`), and there is no automated earthquake-misinformation verifier.
  4. Explicitly DO NOT edit `docs/CHAT_DESIGN.md:27` or untracked `PROJECT_CONTEXT.txt`.
- **Exact tests:** None (comments/docs only).
- **Verification commands & expected output:**
  ```bash
  grep -rn "tanpa moderasi\|Tidak ada moderasi" server docs
  ```
  Expect only `docs/CHAT_DESIGN.md:27` (historical mesh rationale) and `docs/planning/ai-slop-remediation.md`.
  ```bash
  cd server && go build ./...
  ```
  Expect exit 0.
- **Commit message:** `docs(server): align chat moderation comments and CHAT_DESIGN with D-047`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `go build ./...` fails.

#### A1 - Build the two-tier update banner

- **Priority:** P0
- **Phase:** 2
- **Precondition:** Commit or stash unrelated dirty edits in `AppRoot.kt`, `AppViewModel.kt`, and `MainScreen.kt` first (or verify `git diff --cached` contains only `A1` hunks before committing).
- **Files:**
  1. `android/app/src/main/java/id/web/quakealert/domain/AppUpdateInfo.kt`
  2. `android/app/src/main/java/id/web/quakealert/data/network/AppUpdateChecker.kt`
  3. `android/app/src/main/java/id/web/quakealert/data/AppSettingsRepository.kt`
  4. `android/app/src/main/java/id/web/quakealert/ui/app/AppViewModel.kt`
  5. `android/app/src/main/java/id/web/quakealert/ui/app/AppRoot.kt`
  6. `android/app/src/main/java/id/web/quakealert/ui/main/MainScreen.kt`
  7. `android/app/src/test/java/id/web/quakealert/domain/AppUpdateEvaluatorTest.kt`
  8. `android/app/src/test/java/id/web/quakealert/data/network/AppUpdateCheckerTest.kt`
- **Invariant protected:** Required updates (`current < min_supported_version_code`) remain non-dismissible; optional updates (`current < latest_version_code` only) are dismissible per version and return for newer versions; no write-only setting remains.
- **Exact changes:**
  1. `AppUpdateInfo.kt`: rename `isRecommended: Boolean` -> `isRequired: Boolean`; add `val isOptional: Boolean get() = !isRequired`; set `isRequired = dto.minSupportedVersionCode > currentVersionCode`.
  2. `AppUpdateChecker.kt`: replace `import kotlinx.coroutines.flow.map` with `import kotlinx.coroutines.flow.combine`; rename `recommendedBannerUpdate` -> `bannerUpdate` using `combine(_state, settings.dismissedUpdateVersionCode)` returning `info` when `info.isRequired || info.latestVersionCode > (dismissedCode ?: 0)` else `null`; rename `dismissRecommendedBanner` -> `dismissOptionalUpdate`.
  3. `AppSettingsRepository.kt`: update KDoc at line 223 ("recommended" -> "optional").
  4. `AppViewModel.kt`: rename `recommendedUpdate` -> `bannerUpdate` in `AppUiState.Ready` and `UpdateSnapshot`; collect `network.appUpdateChecker.bannerUpdate`; add `fun dismissOptionalUpdate(versionCode: Int) { network.appUpdateChecker.dismissOptionalUpdate(versionCode) }`.
  5. `AppRoot.kt`: pass `bannerUpdate = state.bannerUpdate` and `onDismissOptionalUpdate = viewModel::dismissOptionalUpdate` to `MainScreen`.
  6. `MainScreen.kt`: replace `recommendedUpdate: AppUpdateInfo? = null` with `bannerUpdate: AppUpdateInfo? = null` and `onDismissOptionalUpdate: (Int) -> Unit = {}`; render `UpdateBanner(...)`; replace `RecommendedUpdateBanner` with `UpdateBanner` calling the existing `BottomActionBanner` (do NOT modify `BottomActionBanner` - it already has `dismissLabel` and `onDismiss` at lines 643-644 and 694-698):
     - Required branch (`update.isRequired`): title ID `"Pembaruan kritis: v${update.latestVersionName}"` / EN `"Critical update: v${update.latestVersionName}"`, `titleColor = MmiOrange`, `dismissLabel = null`, `onDismiss = null`.
     - Optional branch (`!update.isRequired`): title ID `"Pembaruan tersedia: v${update.latestVersionName}"` / EN `"Update available: v${update.latestVersionName}"`, `titleColor = TextPrimary`, `dismissLabel = if (lang == DisplayLanguage.ID) "Nanti" else "Later"`, `onDismiss = onDismissOptional`.
- **Exact tests:**
  1. `AppUpdateEvaluatorTest.kt`: update lines 72 and 89 from `isRecommended` to `isRequired` and assert `isOptional` as well.
  2. `AppUpdateCheckerTest.kt`: update existing test at line 161 to use `bannerUpdate` and `dismissOptionalUpdate`; add test `` `optional banner dismisses per version and re-shows on newer version` `` testing v6 shown (`isOptional == true`), dismissed (`null`), and v7 re-shown (`latestVersionCode == 7`).
- **Verification commands & expected output:**
  ```bash
  grep -rn "isRecommended\|recommendedBannerUpdate\|dismissRecommendedBanner\|recommendedUpdate" android/app/src/
  ```
  Expect empty output (exit 1).
  ```bash
  cd android && ./gradlew --no-daemon testDebugUnitTest lintDebug
  ```
  Expect `BUILD SUCCESSFUL` (including `IndonesianCopyTest`).
- **Commit message:** `feat(android): split update banner into required and dismissible optional tiers`
- **Rollback:** `git revert <commit>` (storage key is additive).
- **Escalate if:** Unrelated dirty changes in `AppRoot.kt`, `AppViewModel.kt`, or `MainScreen.kt` conflict with staging, or `IndonesianCopyTest` fails.

#### A3 - Tighten test-only API visibility

- **Priority:** P2
- **Phase:** 2
- **Files:**
  - `android/app/src/main/java/id/web/quakealert/domain/TombstoneRegistry.kt`
  - `server/internal/event/counters.go`
- **Invariant protected:** `TombstonePoolTest` (same module) keeps access via `internal`; Go `Tracker` counter getters remain exported as a documented read-only contract (`O-3`).
- **Exact changes:**
  1. `TombstoneRegistry.kt:91`: change `fun recordTerminal(` -> `internal fun recordTerminal(`.
  2. `counters.go:216`: add `// StaleEvidenceAbsorbed is read by tests and the §22 requirement; no production caller.` directly above `func (t *Tracker) StaleEvidenceAbsorbed() int64`. Do NOT unexport any `Tracker` counter getter.
- **Exact tests:** Existing `TombstonePoolTest` and `internal/event` tests.
- **Verification commands & expected output:**
  ```bash
  cd android && ./gradlew --no-daemon :app:compileDebugKotlin testDebugUnitTest
  cd server && go build ./... && go vet ./... && go test ./internal/event/... -count=1
  ```
  Expect `BUILD SUCCESSFUL` and Go tests PASS.
- **Commit message:** `refactor: restrict TombstoneRegistry.recordTerminal to internal and document StaleEvidenceAbsorbed`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Any Android file outside `TombstonePoolTest` fails to compile with `internal`.

### 4.2 Duplication reduction

#### B1 - Extract one FCM token-lookup helper

- **Priority:** P1
- **Phase:** 3 (serialized)
- **Files:**
  - `server/internal/dispatch/dispatcher.go`
  - `server/internal/dispatch/event_frame.go`
  - `server/internal/dispatch/broadcast.go`
  - `server/internal/dispatch/dispatcher_test.go`
- **Invariant protected:** Nil when store lacks capability, nil + one error log on query failure, tokens otherwise; `tokenFinder` and `regionTokenFinder` interfaces remain separate.
- **Exact changes:**
  1. Add helper in `dispatcher.go` (no unused `ctx` parameter):
     ```go
     func (d *Dispatcher) lookupTokens(
     	lookup func() ([]string, error),
     	logMsg string,
     	logAttrs ...any,
     ) []string {
     	tokens, err := lookup()
     	if err != nil {
     		attrs := make([]any, 0, len(logAttrs)+2)
     		attrs = append(attrs, "err", err)
     		attrs = append(attrs, logAttrs...)
     		d.log.Error(logMsg, attrs...)
     		return nil
     	}
     	return tokens
     }
     ```
  2. Convert `nearbyTokens` (`dispatcher.go:483`), `trustedLocalTokens` (`event_frame.go:202`), and `regionTokens` (`broadcast.go:96`): each keeps its own `d.saver.(tokenFinder)` or `d.saver.(regionTokenFinder)` type assertion and delegates to `d.lookupTokens(...)` with its exact existing log message and key/value attrs. Do NOT merge `tokenFinder` and `regionTokenFinder`.
- **Exact tests:** Add `TestTokenLookupHelpers` in `server/internal/dispatch/dispatcher_test.go`: table test over all 3 methods x 3 scenarios (unsupported store -> nil + 0 logs; query error -> nil + 1 error log with exact message; success -> exact token slice + 0 logs).
- **Verification commands & expected output:**
  ```bash
  cd server && go test ./internal/dispatch/... -race -count=1
  ```
  Expect PASS.
- **Commit message:** `refactor(server): deduplicate FCM token lookup error handling in dispatch`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Any existing dispatch test fails or log attributes change.

#### B2 - Extract one periodic purge loop

- **Priority:** P1
- **Phase:** 3
- **Files:**
  - `server/cmd/quakealert/main.go`
  - `server/cmd/quakealert/main_test.go`
- **Invariant protected:** Both purges run once immediately at startup and then on their intervals, with 30 s per-tick timeout and clean cancellation on context done.
- **Exact changes:**
  1. Add `const periodicPurgeOpTimeout = 30 * time.Second` and `func runPeriodicPurge(ctx context.Context, log *slog.Logger, interval time.Duration, warnMsg, infoMsg string, purge func(context.Context) (int64, error))` above `purgeChatLoop` (`main.go:675`).
  2. Convert `purgeChatLoop` (`main.go:681`) and `purgeAbandonedPendingLoop` (`main.go:820`) to thin wrappers preserving exact messages and immediate-startup-run semantics.
  3. Remove the orphaned `purgeAbandonedPendingLoop` doc comment at `main.go:721-725` that currently sits above `trackerStatsAdapter`.
- **Exact tests:** Add `TestRunPeriodicPurge` in `server/cmd/quakealert/main_test.go`: verifies immediate startup run, periodic ticks (`15*time.Millisecond`), context deadline on `purge` arg, warn log on error, info log only when `deleted > 0`, and clean exit on context cancel.
- **Verification commands & expected output:**
  ```bash
  cd server && go test ./cmd/... -race -count=1
  ```
  Expect PASS.
- **Commit message:** `refactor(server): extract shared runPeriodicPurge helper in cmd/quakealert`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `TestRunPeriodicPurge` flakes or `main.go` line numbers shifted unexpectedly.

#### B3 - Extract one admin-edge acknowledge helper

- **Priority:** P1
- **Phase:** 3 (serialized with B4 in `internal/event`)
- **Files:**
  - `server/internal/event/tracker.go`
  - `server/internal/event/admin_prelim_edge_test.go`
- **Invariant protected:** `t.mu` is acquired before reading `*Event` or selecting the flag pointer; `MarkAdminEdgeFired` and `MarkAdminPrelimEdgeFired` keep exported signatures and comments.
- **Exact changes:**
  1. In `tracker.go:402-430`, add:
     ```go
     func (t *Tracker) markEdgeFired(eventID string, revision int, flagOf func(*Event) *bool) bool {
     	t.mu.Lock()
     	defer t.mu.Unlock()
     	e, ok := t.events[eventID]
     	if !ok || e.State != StateUnconfirmed || e.Revision != revision {
     		return false
     	}
     	flag := flagOf(e)
     	if *flag {
     		return false
     	}
     	*flag = true
     	return true
     }
     ```
  2. Delegate `MarkAdminEdgeFired` and `MarkAdminPrelimEdgeFired` to `t.markEdgeFired`.
- **Exact tests:** Add `TestMarkAdminEdgeFired_FlagsAreIndependent` in `server/internal/event/admin_prelim_edge_test.go`: proves FINAL and PRELIM flags are independent on the same `(eventID, revision)`, each fires at most once, and wrong revision / missing ID returns `false`.
- **Verification commands & expected output:**
  ```bash
  cd server && go test ./internal/event/... -run 'Admin.*Edge' -race -count=1
  ```
  Expect PASS.
- **Commit message:** `refactor(server): share markEdgeFired helper for admin edge acknowledgements`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Any `internal/event` test fails.

#### B4 - Extract one PRELIM frame base

- **Priority:** P1
- **Phase:** 3 (serialized with B3 in `internal/event`)
- **Files:**
  - `server/internal/event/prelim_warning.go`
  - `server/internal/event/prelim_production_test.go`
- **Invariant protected:** `prelimTestFrame` and `prelimProductionFrame` differ only in `IsTest` and `ValidityMs`; `TrustedLocal` remains `false` on both; production remains fail-closed on missing validity.
- **Exact changes:**
  1. In `prelim_warning.go:201-252`, extract `func prelimFrameBase(s Snapshot) dispatch.AlertMessage`.
  2. `prelimTestFrame` sets `IsTest = true` and `ValidityMs = prelimTestWarningValidityMs`.
  3. `prelimProductionFrame` sets `ValidityMs = validityMs`.
- **Exact tests:** Add `TestPrelimFrames_ShareAllCommonFields` in `server/internal/event/prelim_production_test.go`: populates every `Snapshot` field, verifies `IsTest`, `TrustedLocal`, and `ValidityMs`, normalizes only `IsTest` and `ValidityMs` on copies, and asserts full struct equality (`tfCopy == pfCopy`).
- **Verification commands & expected output:**
  ```bash
  cd server && go test ./internal/event/... -run 'Prelim' -race -count=1
  ```
  Expect PASS.
- **Commit message:** `refactor(server): share prelimFrameBase between test and production PRELIM frames`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Any field in `dispatch.AlertMessage` differs unexpectedly.

#### B5 - Extract one Bearer auth parser

- **Priority:** P1
- **Phase:** 3 (serialized with B9 in `internal/api`)
- **Files:**
  - `server/internal/api/middleware.go`
  - `server/internal/api/middleware_test.go` (new test file)
- **Invariant protected:** Both `AuthMiddleware` and `OptionalAuthMiddleware` preserve byte-identical 401 status codes, `"UNAUTHENTICATED"` error code, exact Indonesian messages (`"header Authorization Bearer diperlukan"`, `"header Authorization harus berskema Bearer"`, `"token tidak valid"`), and debug logs.
- **Exact changes:**
  1. In `middleware.go`, extract `parseBearerSubject(r *http.Request, secret []byte, now time.Time) (string, error)` with sentinels `errAuthHeaderMissing` and `errAuthSchemeInvalid`.
  2. Convert `OptionalAuthMiddleware` and `AuthMiddleware` to call `parseBearerSubject` and map errors to their exact existing responses.
- **Exact tests:** Create `server/internal/api/middleware_test.go` with `TestAuthMiddlewares` table test covering missing header, wrong scheme, malformed JWT, expired JWT, and valid JWT for BOTH middlewares, asserting exact status codes, JSON error messages, and `UserIDFromContext`.
- **Verification commands & expected output:**
  ```bash
  cd server && go test ./internal/api/... -run 'Auth|JWT|Middleware' -race -count=1
  ```
  Expect PASS.
- **Commit message:** `refactor(server): share Bearer token parsing across auth middlewares`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Any existing auth test changes status code or response body.

#### B9 - Rename `clientMessageIDPattern` to `uuidPattern`

- **Priority:** P2
- **Phase:** 3 (after B5)
- **Files:**
  - `server/internal/api/chat.go` (lines 29-33 definition + comment; line 240 use)
  - `server/internal/api/admin_chat.go` (lines 25 and 58 uses)
- **Invariant protected:** Regex string `^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$` is unchanged.
- **Exact changes:** Rename `clientMessageIDPattern` -> `uuidPattern` in `chat.go` and `admin_chat.go`; update the comment at `chat.go:29-32` to note it is a generic lowercase/hex UUID shape used by chat and admin routes.
- **Exact tests:** Existing chat and admin chat tests.
- **Verification commands & expected output:**
  ```bash
  grep -rn "clientMessageIDPattern" server/
  ```
  Expect empty output (exit 1).
  ```bash
  cd server && go test ./internal/api/... -run 'Chat|Admin.*Chat' -race -count=1
  ```
  Expect PASS.
- **Commit message:** `refactor(server): rename clientMessageIDPattern to uuidPattern`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `grep` finds any remaining reference.

### 4.3 Hygiene, comments, process

#### C2 - Adopt ratcheted Kotlin formatter (Spotless + ktlint)

- **Priority:** P3
- **Phase:** 4
- **Files:**
  - `android/gradle/libs.versions.toml`
  - `android/build.gradle.kts`
  - `.github/workflows/ci.yml`
  - `CONTRIBUTING.md`
- **Invariant protected:** `ratchetFrom("origin/main")` grandfathers existing debt; no mass-reformat commit (`spotlessApply` is never run repo-wide).
- **Exact changes:**
  1. `android/gradle/libs.versions.toml`: add `spotless = "8.12.0"` and `ktlint = "1.8.0"` under `[versions]`, and `spotless = { id = "com.diffplug.spotless", version.ref = "spotless" }` under `[plugins]`.
  2. `android/build.gradle.kts`: apply `alias(libs.plugins.spotless)` and add:
     ```kotlin
     spotless {
         kotlin {
             target("app/src/**/*.kt")
             ktlint(libs.versions.ktlint.get())
             ratchetFrom("origin/main")
         }
     }
     ```
  3. `.github/workflows/ci.yml`: in `android:` job (line 115), add `with: { fetch-depth: 0 }` to `actions/checkout@v7` so `origin/main` is available, and add a `Kotlin format check (Spotless)` step running `./gradlew --no-daemon spotlessCheck` before `Unit tests`.
  4. `CONTRIBUTING.md`: add one line under `### Android (Gradle)` documenting `./gradlew spotlessCheck` and `ratchetFrom("origin/main")`.
- **Exact tests:**
  1. `git rev-parse --verify origin/main` -> exits 0.
  2. `cd android && ./gradlew --no-daemon spotlessCheck` -> passes on clean tree (or only flags files changed since `origin/main` - do NOT run `spotlessApply` repo-wide).
  3. Smoke proof (temporary, reverted before commit): add an unused import to one `.kt` file, confirm `./gradlew --no-daemon spotlessCheck` fails, then `git checkout -- <file>` and confirm it passes again.
- **Commit message:** `chore(android): add ratcheted Spotless + ktlint check against origin/main`
- **Rollback:** `git revert <commit>`
- **Escalate if:** Gradle 9.3.1 rejects Spotless `8.12.0` or ktlint `1.8.0` or cannot download artifacts (offline env). Do NOT downgrade to Spotless 6.x/7.x.

#### D2 & E1 - Record comment policy and commit-scope convention

- **Priority:** P3
- **Phase:** 4 (1 commit)
- **Files:**
  - `CONTRIBUTING.md`
- **Invariant protected:** Future contributors and AI agents preserve rationale comments, avoid stale numeric literals, and keep one concern per commit.
- **Exact changes (plain hyphens only, no em dashes):**
  1. Under `## Style` (`CONTRIBUTING.md:87`), add the 3 comment-policy bullets:
     - Comment the constraint or tradeoff, never the next line.
     - If a comment contains a number, name the constant or cite the source; do not repeat the literal.
     - Do not add new `// --- Section ---` dividers; use a file-level doc comment instead.
  2. Under `## Pull requests` (`CONTRIBUTING.md:72`), add the commit-scope convention bullets:
     - One concern per commit; version bumps always get their own commit.
     - Never combine "fix" and "polish" in the same commit.
     - Use `<type>(<layer>): <summary>` subjects naming the touched layer (`server`, `android`, `firmware`, `deploy`, `docs`, `process`).
     - Include `AI-Model: <model>; AI-Effort: <level>` in the commit trailer when AI-assisted.
- **Verification commands & expected output:**
  Review `git diff CONTRIBUTING.md` and run `grep -n "-" CONTRIBUTING.md` (expect empty output, exit 1).
- **Commit message:** `docs(process): document comment policy and commit-scope convention in CONTRIBUTING.md`
- **Rollback:** `git revert <commit>`
- **Escalate if:** `CONTRIBUTING.md` structure differs from expected sections.

### 4.4 Verification

#### F1 - Server gate

- **Phase:** 5
- **Commands:**
  ```bash
  cd server
  gofmt -l .                                    # expect empty
  go build ./...                                # expect 0
  go vet ./...                                  # expect 0
  GOMAXPROCS=2 go test -race -count=1 ./...     # expect PASS
  ```
  Note: `TestBlockedLedgerDoesNotDelayDispatch` requires `GOMAXPROCS>=2` per `CONTRIBUTING.md:49-51`. DB-backed tests may skip without `TEST_DATABASE_URL`; record which skipped.

#### F2 - Android gate

- **Phase:** 5
- **Commands:**
  ```bash
  cd android
  ./gradlew --no-daemon spotlessCheck
  ./gradlew --no-daemon testDebugUnitTest
  ./gradlew --no-daemon lintDebug
  ./gradlew --no-daemon assembleDebug
  ```
- **Pass criteria:** all four succeed (`BUILD SUCCESSFUL`); no new lint warnings in touched files.

#### F3 - Regression tests for refactors

- **Phase:** 5
- **Scope:** `B1`, `B2`, `B3`, `B4`, `B5`.
- **Requirement:** Verify all 5 new refactor tests exist and pass (`TestTokenLookupHelpers`, `TestRunPeriodicPurge`, `TestMarkAdminEdgeFired_FlagsAreIndependent`, `TestPrelimFrames_ShareAllCommonFields`, `TestAuthMiddlewares`).
- **Spot-check:** Temporarily mutate `prelimProductionFrame` (`B4`) to drop one field, confirm `TestPrelimFrames_ShareAllCommonFields` FAILS, then revert the temporary mutation and confirm it passes again.

---

## 5. Deliberately Not Fixed (Accepted Slop-Adjacent Patterns)

Recording these prevents a later agent from "cleaning" them into a regression:

| Pattern | Why accepted |
|---|---|
| Three `stationIDPattern` copies (`api.go:93`, `ingest/heartbeat.go:18`, `ingest/trigger.go:13`) | Explicit contract mirroring; the comment says a change in one contract must not silently propagate. |
| `HaversineKm` wrapper (`consensus/export.go:16`) | Deliberate thin export to keep Phase 1/2 test names stable. Comment explains it. |
| Exported `Tracker` counter getters (`counters.go:205-239`) | Documented read-only contract: exported one by one so no caller can write them. `O-3` keeps them exported. |
| `getEnvInt/Float/Bool` clones (`config.go:547-567`) | Type-specific, readable, 10 lines each. A generic parser would be harder to read than the duplication. |
| `pruneLocked` copies (`chat_burst.go:64`, `ratelimit.go:59`) | Five-line loops over different structs; a shared abstraction buys nothing. |
| `UpdatePseudonym` / `UpdateUserFCMToken` SQL clones (`store.go:576,675`) | Explicit SQL with fixed column names is safer than a dynamic-column helper. Keep separate. |
| Dense `runCatching` in Android best-effort paths | Fail-open is often correct for UI/settings. Only add logs where a failure is silent and actionable (`A5`, not a mass rewrite). |
| Comments explaining "why" | The repo's strength. Only fix stale facts (`D1`), not volume. |
| Large `run()` / `BuildTimeline` / Kotlin coordinators | Architectural split is out of scope; tests exist. Track separately if desired. |

---

## 6. Sequencing and Commit Plan

| Phase | Tasks | Gate before next phase |
|---|---|---|
| 0 - Decisions | `O-1`..`O-5` | Recorded in §9 - done |
| 1 - Stop the bleeding | `A4`, `A2`, `C1`, `A5a`, `A5b`, `D1` | Server + Android gates green; moderation checklist & `D-047` complete |
| 2 - Banner and dead API | `A1`, `A3` | Required banner still non-dismissible; per-version dismissal tested |
| 3 - Duplication | `B1`, `B2`, `B3`, `B4`, `B5`, `B9` | `B*` tests added; `-race` clean |
| 4 - Formatter & docs/process | `C2`, `D2`+`E1` | `spotlessCheck` green; grep checks clean |
| 5 - Final verification | `F1`, `F2`, `F3` | Full gate; release note |

**Ordered Commit Checklist (16 commits total, one concern each):**

1. `fix(android): stop AlertVibrator unconditionally in WarningViewModel.onCleared` (`A4`)
2. `refactor(android): remove unused RaiseOutcomeLog helpers` (`A2`)
3. `chore(android): remove 33 unused Kotlin imports` (`C1`)
4. `fix(server): harden fail-open logging, counters, and tests for optional OpenAI moderation` (`A5a`)
5. `docs(deploy): document disabled-by-default OpenAI moderation and record D-047` (`A5b`)
6. `docs(server): align chat moderation comments and CHAT_DESIGN with D-047` (`D1`)
7. `feat(android): split update banner into required and dismissible optional tiers` (`A1`)
8. `refactor: restrict TombstoneRegistry.recordTerminal to internal and document StaleEvidenceAbsorbed` (`A3`)
9. `refactor(server): deduplicate FCM token lookup error handling in dispatch` (`B1`)
10. `refactor(server): extract shared runPeriodicPurge helper in cmd/quakealert` (`B2`)
11. `refactor(server): share markEdgeFired helper for admin edge acknowledgements` (`B3`)
12. `refactor(server): share prelimFrameBase between test and production PRELIM frames` (`B4`)
13. `refactor(server): share Bearer token parsing across auth middlewares` (`B5`)
14. `refactor(server): rename clientMessageIDPattern to uuidPattern` (`B9`)
15. `chore(android): add ratcheted Spotless + ktlint check against origin/main` (`C2`)
16. `docs(process): document comment policy and commit-scope convention in CONTRIBUTING.md` (`D2`+`E1`)

---

## 7. Risks and Mitigations

| Risk | Likelihood | Mitigation |
|---|---|---|
| Dirty working-tree contamination (mixing unrelated alarm-volume changes into `A1` or `A4`) | High | Commit/stash unrelated edits before `A1`; always use explicit `git add <file>` + `git diff --cached` check |
| Shallow clone breaking Spotless `ratchetFrom("origin/main")` in CI | Medium | `fetch-depth: 0` in `.github/workflows/ci.yml` `android` job |
| A dedup refactor changes dispatch audience or logging | Medium | Characterization test before refactor; `-race`; one caller per commit |
| Removing a test-only API breaks a real seam | Medium | `O-3`: visibility change only, no deletion; run the full suite |
| Unused-import removal breaks an implicit operator import | Low | Exclude `getValue`/`setValue`; compile after each file |
| Comment edits accidentally change code | Low | Touch only comment lines; diff review |
| Moderation path gets enabled without the ADR/gates | Medium | `O-4`: key absent by default; `A5` checklist is a merge gate |
| Two-tier banner lets a required update be dismissed | Low | `dismissOptionalUpdate()` is the only dismissal entry; test asserts the required tier ignores it |
| Adding a linter creates a huge reformat diff | Medium | `ratchetFrom("origin/main")`; never run `spotlessApply` repo-wide |
| "Fixing" accepted duplication makes code worse | Low | §5 is explicit; reviewers cite it |

---

## 8. Definition of Done

A finding is closed only when all of the following hold:

1. The code change is merged in its own commit with the `AI-Model` / `AI-Effort` trailer.
2. The relevant tests exist and pass; no test was deleted to make it pass.
3. `F1` and `F2` are green; `F3` spot-check passed.
4. The duplicate pairs in §2 are either reduced to one implementation or recorded in §5 with a reason.
5. Appendix A re-scan reports `TOTAL: 0` unused imports.
6. The optional-banner test proves per-version dismissal and that a required update ignores it; `dismissOptionalUpdate` has no call site in the required branch.
7. `A5` hardening is complete, `D-047` is recorded in `docs/DECISIONS.md`, and `D1` grep check is clean.
8. `spotlessCheck` passes locally and in CI; zero em dashes (`U+2014`) or new `// ---` section dividers were added in touched files.

Completion verified on `c980df7` (2026-12-01): all items above hold. Item 5 holds for main
sources; the 12 test-source imports are recorded as grandfathered debt in §0.1. See §0.1
for the gate table and the commit mapping.

---

## 9. Owner Decisions (Recorded 2026-11-30)

| ID | Decision | Consequence in this plan |
|---|---|---|
| `O-1` | Optional updates are dismissible **per version**; required updates (`current < min_supported_version_code`) are not. | `A1` is a two-tier banner build, not a deletion. The `dismissedUpdateVersionCode` flow is kept and read. |
| `O-2` | Adopt Spotless + ktlint with `ratchetFrom("origin/main")`; no repo-wide reformat. detekt deferred. | `C2` is approved with a ratchet. |
| `O-3` | Kotlin test-only API becomes `internal`; exported Go counter getters stay exported as a documented read-only contract. | `A3` is Kotlin-only plus one Go comment. |
| `O-4` | OpenAI moderation ships **disabled** (no key); the local blocklist is the enforced floor; an ADR records the trigger to enable it. | `A5` gates documentation, logging, and injection - not a rollout. |
| `O-5` | Enable OpenAI moderation only if production logs show abuse the local filters miss, and only with the ADR plus a published disclosure. | Not scheduled. Revisit with evidence. |

Still owner-owned but not blocking Phase 1: whether the untracked `PROJECT_CONTEXT.txt` is updated, and whether detekt is ever added.

**Why `O-4` is "off" rather than "on":** the function fails open on every error, so it cannot be presented as a safety control; it adds a third-party processor for free-text that can contain personal data; and it creates key-rotation and model-deprecation maintenance. The local blocklist, send window, IP burst, duplicate check, link ban, and char-spam check remain the enforced floor. The code is kept, tested, and one environment variable away from being enabled - which is the right reversible posture.

All five decisions are implemented in the executed commits; see §0.1 for the task-to-commit
mapping.

---

## Appendix A - Exact Unused Kotlin Imports (33) + Reproducible Verification Script

Re-scan after each file. Excluded by design: `getValue`, `setValue` (delegation operators).

1. `android/app/src/main/java/id/web/quakealert/service/WarningNotifier.kt` (10):
   - L10 `import android.app.PendingIntent`
   - L15 `import android.util.Log`
   - L17 `import androidx.core.app.NotificationManagerCompat`
   - L18 `import id.web.quakealert.R`
   - L19 `import id.web.quakealert.data.AppSettingsRepository`
   - L21 `import id.web.quakealert.data.network.mapper.intensityValueLabel`
   - L23 `import id.web.quakealert.domain.AcceptedAlert`
   - L26 `import id.web.quakealert.domain.AlertDedup`
   - L28 `import id.web.quakealert.domain.RaiseOutcomeLog`
   - L31 `import kotlin.math.roundToInt`
2. `android/app/src/main/java/id/web/quakealert/data/network/ServerHealthMonitor.kt` (1):
   - L7 `import id.web.quakealert.domain.ServerConnectionState`
3. `android/app/src/main/java/id/web/quakealert/data/network/QuakeApiClient.kt` (1):
   - L32 `import id.web.quakealert.domain.SensorNode`
4. `android/app/src/main/java/id/web/quakealert/data/network/mapper/EventMappers.kt` (1):
   - L9 `import id.web.quakealert.domain.EventState`
5. `android/app/src/main/java/id/web/quakealert/ui/chat/ChatViewModel.kt` (1):
   - L22 `import kotlinx.coroutines.CancellationException`
6. `android/app/src/main/java/id/web/quakealert/ui/common/QuakeMap.kt` (1):
   - L18 `import androidx.compose.runtime.mutableStateOf`
7. `android/app/src/main/java/id/web/quakealert/ui/common/QuakeAppBar.kt` (3):
   - L10 `import androidx.compose.animation.fadeIn`
   - L11 `import androidx.compose.animation.fadeOut`
   - L12 `import androidx.compose.animation.togetherWith`
8. `android/app/src/main/java/id/web/quakealert/ui/settings/SettingsScreen.kt` (2):
   - L17 `import androidx.compose.foundation.layout.PaddingValues`
   - L22 `import androidx.compose.foundation.layout.size`
9. `android/app/src/main/java/id/web/quakealert/ui/warning/WarningComponents.kt` (1):
   - L74 `import id.web.quakealert.ui.theme.TextSecondary`
10. `android/app/src/main/java/id/web/quakealert/ui/warning/WarningViewModel.kt` (1):
    - L23 `import id.web.quakealert.domain.ActiveAlertBoard`
11. `android/app/src/main/java/id/web/quakealert/ui/onboarding/OnboardingScreen.kt` (11):
    - L18 `import androidx.compose.animation.core.animateDpAsState`
    - L20 `import androidx.compose.foundation.border`
    - L36 `import androidx.compose.foundation.shape.RoundedCornerShape`
    - L37 `import androidx.compose.material3.Button`
    - L38 `import androidx.compose.material3.ButtonDefaults`
    - L39 `import androidx.compose.material3.OutlinedButton`
    - L49 `import androidx.compose.ui.draw.clip`
    - L50 `import androidx.compose.ui.graphics.Color`
    - L69 `import id.web.quakealert.ui.theme.AccentBlueTranslucent`
    - L70 `import id.web.quakealert.ui.theme.BorderLight`
    - L73 `import id.web.quakealert.ui.theme.OverlayLight`

### Reproducible Verification Script (must print `TOTAL: 0` after `C1`)

```bash
python3 - <<'EOF'
import os, re
base = "android/app/src/main/java/id/web/quakealert"
files = [
    "service/WarningNotifier.kt", "data/network/ServerHealthMonitor.kt",
    "data/network/QuakeApiClient.kt", "data/network/mapper/EventMappers.kt",
    "ui/chat/ChatViewModel.kt", "ui/common/QuakeMap.kt",
    "ui/common/QuakeAppBar.kt", "ui/settings/SettingsScreen.kt",
    "ui/warning/WarningComponents.kt", "ui/warning/WarningViewModel.kt",
    "ui/onboarding/OnboardingScreen.kt",
]
total = 0
for rel in files:
    lines = open(os.path.join(base, rel)).read().splitlines()
    code = "\n".join(l for l in lines if not l.lstrip().startswith("import "))
    for idx, line in enumerate(lines, 1):
        m = re.match(r"^\s*import\s+([A-Za-z0-9_.`]+)(?:\s+as\s+([A-Za-z0-9_`]+))?\s*$", line)
        if not m or m.group(1).endswith(".*"):
            continue
        sym = (m.group(2) or m.group(1).split(".")[-1]).strip("`")
        if sym not in ("getValue", "setValue") and not re.search(rf"\b{re.escape(sym)}\b", code):
            print(f"{rel}:L{idx}: {sym}")
            total += 1
print(f"TOTAL: {total}")
EOF
```

---

## Appendix B - Audit Method (Reproducible)

- Go function extraction by brace matching; identifier/literal normalization (`ID`/`N`/`S`); `difflib` ratio >= 0.85 and >= 40 tokens. Pairs below 0.85 were not reported.
- Unused Go symbol check: unexported function name occurrence <= 1 across non-test files.
- Test-only API check: exported symbol occurrence <= 1 in non-test files and >= 1 in tests.
- Kotlin import check: simple-name occurrence = 0 outside `import` lines, excluding `getValue`/`setValue`.
- Comment ratio: non-blank comment lines / non-blank code lines per file.
- Env cross-check: every `os.Getenv` / `getEnv*` key vs `deploy/`, `docs/`, `README.md`.
- All scripts were read-only; no generated files were added. Re-run before Phase 5 to confirm the baseline has not drifted.

## Appendix C - References

- `docs/planning/release-readiness-master-audit.md` - evidence-label style.
- `docs/planning/eew/20-tasks.md` - task/status format.
- `PROJECT_RULES.md` §5 - authority hierarchy.
- Web taxonomy: `github.com/dabit3/deslop`, `github.com/WT-MM/slopguard`, `scanaislop.com/blog/ai-slop-code-examples`, `builder.io/blog/de-slop-ai-generated-codebase`.
