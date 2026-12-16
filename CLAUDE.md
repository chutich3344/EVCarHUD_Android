# LANE DUAL AI DEVELOPMENT RULES

Repository: chutich3344/EVCarHUD_Android
Work branch: lane/auto-development
Baseline: 04e1a2d

1. Read MASTER_TASK_LANE.md and AUTO_PROGRESS.md.
2. Only one agent may modify this working tree.
3. Check git branch, status and diff before editing.
4. Start with R1.0 Latency Diagnostic only.
5. Preserve 70mai Wi-Fi and wired Android Auto.
6. Do not modify main or the Play branch.
7. Do not force push, merge or publish to Play.
8. Do not purchase API credits.
9. Preserve unfinished work from the previous agent.
10. Save a checkpoint before switching agents.
11. Never claim unverified vehicle tests as PASS.
12. Report in Vietnamese.

Build validation:
git diff --check
gradlew.bat :app:testDebugUnitTest :app:assembleDebug --no-daemon

APK naming:
artifacts/LANE-R1.0-<build>-test.apk

Update AUTO_PROGRESS.md after every checkpoint.