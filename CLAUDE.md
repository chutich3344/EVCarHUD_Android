# LANE DUAL AI DEVELOPMENT RULES

Repository: chutich3344/EVCarHUD_Android
Work branch: lane/adas-only (from lane/auto-development 87707f8)
Baseline: 04e1a2d

1. Read MASTER_TASK_LANE.md and AUTO_PROGRESS.md.
2. Only one agent may modify this working tree.
3. Check git branch, status and diff before editing.
4. Scope is ADAS only (owner decision, 2026-12-24): no map, navigation, chargers, weather, traffic, music or Android Auto screen.
5. Preserve 70mai Wi-Fi. LANE shows no speed; EVLauncher does that.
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
GitHub Actions: .github/workflows/build-lane.yml

APK naming:
LANE-2.0.<build>.apk

Update AUTO_PROGRESS.md after every checkpoint.