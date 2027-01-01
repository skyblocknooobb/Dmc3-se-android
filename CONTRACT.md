# M1 contract: changes to Gemini's draft (paste to Gemini)
Accepted: JNI signatures, probe.json v1 layout, Rust diag role. Changes:
1. `runProbe` returns only: id, name, vendorId, deviceId, apiVersion, driverVersion, formats, missingDxvk262 (partial list), tests, nonBlackRatio, loaded, error, durationMs. The host adds tier, source, sha256, crashed, crashCount, exitDetail. Fields after a failure may be absent.
2. Driver IDs: `system-vk` (driverPath = null) and `panvk-kbase` (driverPath = "libvulkan_panfrost.so"). Tier A is PanVK; B or C is derived from the one system run.
3. After writing the fragment (temp file, then rename), `:probe` must kill its own process, or Android may reuse it.
4. Add a watchdog (30 s) for hangs. Read `<workDir>/stage.txt` after a crash and put it in `exitDetail`. Use a fresh workDir per driver.
5. Crash count is keyed by driver sha256 + appVersion.
6. Read `soc`, `pageSize` and versions at runtime. The sample values are placeholders. Open `/dev/mali0` from `:probe` for `maliDev`.
7. `surface` is ignored in M1 (offscreen only).
8. Gradle: module `:app`, root `settings.gradle.kts`, `app/build.gradle.kts`, Gradle 8.11.1, minSdk 29, `packaging.jniLibs.useLegacyPackaging = false`. CI places the .so files in `app/src/main/jniLibs`.
