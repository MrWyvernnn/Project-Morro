# Ghost Bypass & Puzzle Depth — Phase 0 Recon

Date: 2026-11-29  
Scope: Inspection of current manifest, service, scheduler, activity lifecycle, chess bank, sudoku generator, and unit tests.

---

## 1. `app/src/main/AndroidManifest.xml`

### Ringing Activity Declaration (`lines 75-85`)
```xml
<activity
    android:name=".AlarmActivity"
    android:exported="false"
    android:showWhenLocked="true"
    android:showForAllUsers="true"
    android:turnScreenOn="true"
    android:launchMode="singleTask"
    android:taskAffinity="com.morro.alarm.ring"
    android:excludeFromRecents="true" />
```
- `android:excludeFromRecents="true"`
- `android:showWhenLocked="true"`
- `android:turnScreenOn="true"`
- `android:launchMode="singleTask"`
- `android:taskAffinity="com.morro.alarm.ring"` (isolated from launcher task affinity)

### Foreground Service Declaration (`lines 131-137`)
```xml
<service
    android:name=".AlarmForegroundService"
    android:exported="false"
    android:stopWithTask="false"
    android:foregroundServiceType="mediaPlayback" />
```

### Permissions (`lines 21-22`)
- `<uses-permission android:name="android.permission.USE_FULL_SCREEN_INTENT" />`

---

## 2. `AlarmActivity.kt` Lifecycle & Exit Paths

- **`onCreate` (`lines 200-220`)**: Applies `setShowWhenLocked(true)`, `setTurnScreenOn(true)` (on API 27+) and `FLAG_KEEP_SCREEN_ON`; requests `KeyguardManager.requestDismissKeyguard(...)` on API 26+.
- **`onResume` (`lines 666+`)**: Sets `isForegroundActive = true` and ensures `AlarmSoundPlayer` is active for `PUZZLE` / `MISSION_QR` / `MISSION_PHOTO`. Before Phase 1, it did not re-apply `setShowWhenLocked(true)` / `setTurnScreenOn(true)` and did not persist a resume timestamp.
- **`onPause`**: Sets `isForegroundActive = false` and calls `restoreVolumeUnconditional()`. Before Phase 1, it did not persist a pause timestamp.
- **`onUserLeaveHint`**: Not overridden prior to Phase 1.
- **Back & Volume Suppression (`lines 727-745`, `841`)**: `BackHandler(enabled = true)` inside Compose + deprecated `onBackPressed()` no-op; `dispatchKeyEvent` intercepts `KEYCODE_VOLUME_DOWN` / `UP` / `MUTE` while `isGateUnsolvedAndRinging()`.
- **Gate Exit Paths**:
  - `submitAnswer` / `ChessBoardView(onPuzzleSolved)` / `SudokuGateScreen(onGateSolved)` -> `completePuzzle()` -> `AlarmForegroundService.stopFloorWatchdog(this)`, `restoreVolumeUnconditional()`, `gateState = PLAYING_MEMO`, `AlarmSoundPlayer.stop()`, `startMemoPlaybackOrFallback()` -> `promptForTomorrowMemo()` -> `finishAlarm()`.
  - `QrMissionScreen` / `PhotoMissionScreen` -> `onMissionComplete()` -> `AlarmForegroundService.stopFloorWatchdog(this)`, `graceJob?.cancel()`, `AlarmSoundPlayer.stop()`, `promptForTomorrowMemo()` -> `finishAlarm()`.
  - `finishAlarm()` (`lines 519-558`) -> `cancelAlarm()` (or `cancelForegroundNotification()` on `isWakeUpCheckRing`), `AlarmForegroundService.markRingDismissedOrSnoozed(this)`, `MissedAlarmLog.recordCompleted(this)`, `rearmNextWakeUp()`, `WakeUpCheck.arm(this)`, `finishAndRemoveTask()`.

---

## 3. `AlarmForegroundService.kt` & Earlier Hardening Verification

All 4 earlier reliability fixes confirmed present in `AlarmForegroundService.kt`, `AlarmVolumeGuard.kt`, and `AlarmScheduler.kt`:
1. **Stale floor keyed by `ringId` + output route**: `RingFloorStore` stores `ring_floor_ring_id`, `ring_floor_volume`, `ring_floor_route` synchronously via `commit()`; `resolveFloorForRing(...)` only restores if both `ringId` and `currentRoute` match.
2. **`ringAlreadyActive` real value**: `onTaskRemoved` computes `(watchdogJob?.isActive == true) && AlarmActivity.isForegroundActive && AlarmSoundPlayer.isPlaying()`.
3. **`watchdogReleasedForCurrentRing` per-ring**: `shouldStartWatchdogForRing(ringId, releasedRingId, isRecovery, persistedRingActive)` compares against `persistedReleasedRingId` (`watchdog_released_ring_id` / `releasedRingIdInProcess`).
4. **`setBypassDnd` removed from channel creation**: `AlarmForegroundService.createNotificationChannel()` explicitly omits `setBypassDnd(true)` (note: `AlarmReceiver.postFallbackNotification()` still contains `setBypassDnd(true)` on line 201 — harmless fallback, documented).

Notification & ring keys in `AlarmForegroundService.kt`:
- `CHANNEL_ID = "morro_alarm_service"`
- `NOTIFICATION_ID = 1002`
- `KEY_IS_ALARM_RINGING = "is_alarm_ringing"`
- `KEY_RING_ID = "ring_session_id"`
- `KEY_WATCHDOG_RELEASED_RING_ID = "watchdog_released_ring_id"`
- Before Phase 1, `buildNotification()` used `PendingIntent.getActivity(..., requestCode = 2002, ...)` once on service start and never re-posted FSI when buried via lock+fingerprint unlock.

---

## 4. `AlarmScheduler.kt` Request Codes

| Code | Constant / Site | Purpose |
|---|---|---|
| `1001` | `ALARM_REQUEST_CODE` | Daily alarm, snooze, re-arm, locked-boot `armWithoutPersisting` |
| `1002` | `AlarmForegroundService.NOTIFICATION_ID` | Foreground service ongoing alarm notification |
| `1003` | `WakeUpCheck.REQUEST_CHECK` | Wake-up check notification |
| `1004` | `WakeUpCheck.REQUEST_ALERT` | Wake-up escalation re-ring |
| `1005` | `WakeUpCheck.NOTIFICATION_ID` | Wake-up check notification ID |
| `1006` | `CATCH_UP_REQUEST_CODE` | Locked-boot catch-up trigger |
| `1007` | `RECOVERY_REQUEST_CODE` | `onTaskRemoved` 1s swipe recovery |
| `2002` | `AlarmForegroundService.buildNotification` / `AlarmReceiver` | Base FSI `PendingIntent` |
| `2003` | Available | Reserved for Phase 1 liveness relaunch `PendingIntent` |

---

## 5. Chess Bank & Rules (`PuzzleRepository.kt`, `ChessRules.kt`, `ChessEngine.kt`)

- Current assets in `app/src/main/assets/puzzles/`:
  - `mate_in_1.csv.gz` — 1,200 rows, rating `1100..1149`, themes `mateIn1 tactical` (2-token moves).
  - `mate_in_2.csv.gz` — 800 rows, rating `1300..1649`, themes `mateIn2 tactical` (4-token moves).
  - `LICENSE.txt` — Lichess CC0 attribution.
- No Lichess database CSV exists on local workspace disk; `tools/filter_lichess.py` filters Lichess CSVs when supplied, while bundled puzzles currently use `PuzzleId,FEN,Moves,Rating,Themes`.
- `PuzzleRepository` only loads 2 assets (`mate_in_1.csv.gz` and `mate_in_2.csv.gz`), maps `STANDARD -> mateIn1`, `HARD -> mateIn2`, tracks `RECENT_HISTORY_SIZE = 20` IDs (`last_puzzle_ids_std` / `last_puzzle_ids_hard`), and has no family rotation.
- `ChessRules` supports full legal move generation including castling, en passant, promotion, check/checkmate/stalemate pinning, `hasMateInOne`, `isForcedMateInTwo`, `mateInOneMoves`.
- `ChessBoardView` (`line 275`): assumes `totalUserMoves = if (puzzleMoves.size > 2) 2 else 1` and line 304 requires `isCheckmate` for `totalUserMoves == 1` — which rejects non-mate tactical/promotion puzzles unless updated.

---

## 6. Sudoku Generator (`SudokuGenerator.kt`, `SudokuGrid.kt`, `SudokuSolver.kt`)

- Prior to Phase 3:
  - `SudokuMode.EASY`: `4×4` (`2×2` boxes), `6` removed.
  - `SudokuMode.MEDIUM`: `9×9` (`3×3` boxes), `6` removed (visibly identical size to Hard, no `6×6`).
  - `SudokuMode.HARD`: `9×9` (`3×3` boxes), `10..12` removed.
- `SudokuGrid` and `SudokuSolver` already support arbitrary `size == boxRows * boxCols` (including `6×6` with `2×3` boxes), `countSolutions(grid, limit)`, `isLogicallyDeducible(grid, row, col)`, and `isLogicallySolvable(grid)` (naked + hidden singles).
- `SudokuKeypad` prior to Phase 3 restricted `require(maxDigit == 4 || maxDigit == 9)`.
- Single random cell-removal order; no removal patterns and no recent seed/pattern no-repeat history.

---

## 7. Existing Test Inventory (`app/src/test/`)

All 25 existing unit test files under `app/src/test/kotlin/com/morro/alarm/`:
`AlarmSchedulerContractTest`, `AlarmSchedulerTest`, `AlarmVolumeGuardTest`, `CatchUpTest`, `GateSilenceControllerTest`, `GraceWindowTest`, `MathDifficultyTest`, `MathEngineTest`, `MemoStorageTest`, `MissedAlarmLogTest`, `OemGuidanceTest`, `RingRecoveryTest`, `WakeUpCheckTest`, `mission/PhotoTargetPoolTest`, `puzzle/chess/ChessEngineTest`, `puzzle/chess/PuzzleRepositoryTest`, `puzzle/sudoku/SudokuTest`, `ui/motion/MotionMathTest`, `ui/onboarding/IntroSequenceTest`, `ui/onboarding/OnboardingQuestionsTest`, `ui/onboarding/PaywallPlansTest`, `ui/puzzle/ChessBoardUiTest`, `ui/puzzle/CognitiveChallengeTest`, `ui/puzzle/SudokuUiTest`, `ui/theme/MorroPaletteTest`.
