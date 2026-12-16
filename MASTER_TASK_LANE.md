# MASTER TASK - LANE 2.0 REALTIME ENGINE

BASELINE: 04e1a2d
BRANCH: lane/auto-development
REPOSITORY: chutich3344/EVCarHUD_Android

## R1.0 - Latency Diagnostic
- Measure 70mai 720p end-to-end latency.
- Add frame IDs and monotonic timestamps.
- Measure RTSP, decoder, queues, AI and HUD.
- Record FPS, dropped frames and thermal data.
- Preserve Wi-Fi and wired Android Auto.
- Do not claim real vehicle tests without evidence.

## R2.0 - Low Latency Engine
- Optimize measured bottlenecks only.
- Prefer latest decoded frames.
- Prevent stale AI and HUD results.
- Preserve QNN and MediaCodec.
- Compare before and after.

## R3.0 - Thermal and Screen Off
- Optimize CPU, GPU and NPU workloads.
- Validate foreground service lifecycle.
- Test screen-off operation.
- Stop processing when trip ends.

## R4.0 - Traffic Light AI
- Detect red, yellow, green and arrows.
- Validate applicable traffic lane.
- Reject stale and uncertain detections.
- Never issue unsafe departure guidance.

## R5.0 - EVCarHUD 3D Map
- Evaluate shared 3D Map integration.
- Preserve GPS, routing and navigation.
- Preserve offline fallback.
- Validate Android Auto compatibility.

## R6.0 - Android Auto Experience
- Improve HUD and map synchronization.
- Preserve map interaction.
- Keep alerts from obscuring navigation.

## R7.0 - Automatic Trip Engine
- Automatic camera connection.
- Automatic trip lifecycle.
- Minimize phone interaction.

## R8.0 - Final Regression
- Validate all modules.
- Build test APK.
- Document remaining limitations.

## RULES
- One writing agent at a time.
- Start with R1.0 only.
- Do not modify Play or main branches.
- Do not force push or auto merge.
- Do not purchase credits.
- Do not publish to Google Play.
- Do not expose credentials.
- Preserve existing working features.
- Save checkpoints and AUTO_PROGRESS.md.
- Real vehicle tests remain NOT TESTED
  until verified by the owner.

## BUILD
gradlew.bat :app:testDebugUnitTest :app:assembleDebug --no-daemon

## APK
artifacts/LANE-R1.0-<build>-test.apk