# Performance harness (I-65)

- Debug builds enable StrictMode thread policy (disk/network on
  main thread logged) — see MainActivity.onCreate.
- Baseline profile: app/src/main/baseline-prof.txt (hand-written;
  regenerate with Macrobenchmark BaselineProfileRule when the
  startup journey changes, verify with `adb shell cmd package
  compile -m speed-profile`).
- Manual startup trace: `adb shell am start -W -n
  com.bogala.paramauto/.MainActivity` (TotalTime), compare before/
  after changes on the same device; record in the PR.
- Frame timing on device: `adb shell dumpsys gfxinfo
  com.bogala.paramauto framestats` after a drive.
