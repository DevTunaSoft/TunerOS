# Multiview two-tile player + audio wiring — verification evidence

Task: t_2d7d6eb4
Branch: agent/multiview-20261211
Workspace: C:/c/Users/X2/TunerOS-wt/multiview

## Implementation under verification
- `app/src/main/java/com/devtunasoft/tuneros/multiview/MultiviewTileController.kt` — bounded two-tile controller, single audible tile, strict decoder capacity, deterministic release.
- `app/src/main/java/com/devtunasoft/tuneros/multiview/MultiviewUiPolicy.kt` — opt-in two-slot UI policy.
- `app/src/main/java/com/devtunasoft/tuneros/multiview/ExoPlayerMultiviewPlayer.kt` — one ExoPlayer/PlayerView per tile.
- `app/src/main/java/com/devtunasoft/tuneros/MainActivity.kt` — wiring (toggle, playMultiview, onTileClicked, lifecycle teardown).

## Unit tests (JVM)
- `:core:test` — BUILD SUCCESSFUL.
- `:app:testDebugUnitTest` (multiview package) — BUILD SUCCESSFUL.
  - `MultiviewTileControllerTest`, `MultiviewWiringPolicyTest`, `MultiviewUiPolicyTest` all green.
- Memory/decoder constraints: at most 2 live players; exactly one audible tile; release on stop verified by controller tests (idempotent stop, no double release).

## Device acceptance (MV-03)
Command: `scripts/mv03_ui_acceptance.sh`
Device: sdk_gphone64_x86_64
Result: 6/6 PASS, 0 FAIL.

```
MV-03 two-tile multiview UI acceptance | device=sdk_gphone64_x86_64 | checks=6 | failures=0
PASS	mv03-loopback-import	three scratch channels imported from 127.0.0.1
PASS	mv03-two-bounded-tiles-shown	tile 1 audible; tile 2 muted; both visible
PASS	mv03-third-tile-refused	third channel refused; two tiles and one audible tile unchanged
PASS	mv03-single-audible-tile	focus promoted one tile and released the other; exactly one audible
PASS	mv03-tiles-released-cleanly	tile row hidden and both tile players detached
PASS	mv03-relaunch-has-no-tiles	fresh MainActivity is Classic Cable with no attached tile player
SUMMARY	6 PASS	0 FAIL
```

## Build
- `:core:test` — BUILD SUCCESSFUL.
- `:app:assembleDebug` — BUILD SUCCESSFUL.

## Unverified
- Physical audio output / speaker state not measurable; assertion is app-level single audible tile.
- Physical-device (non-emulator) acceptance not run.
