# Gemma Chat — Android native app

Kotlin + Jetpack Compose (Material 3) client for the local Gemma 4 mobile harness (`mobile/server.py`, port 8787).
Package: `com.mikan256.gemmachat` / minSdk 26 / compileSdk 35 / targetSdk 35.

## Features (v0.1)

- Pair with PC harness URL + token (SharedPreferences; HTTP cleartext allowed for local LAN MVP)
- Sessions: create/list/open/rename/delete
- Chat: SSE streaming via OkHttp, stop generation, regenerate, delete last turn, edit last user message
- Characters: name, system prompt, user persona; assign to session
- Settings: temperature / top_k / top_p / min_p / repeat_penalty / presence_penalty / max_tokens; switch chat/dev mode
- Status: mode, model, context length, busy/generating

## Build (GitHub Actions only)

No Android SDK or Gradle is installed locally. CI builds signed release APK:

- Workflow: `.github/workflows/android-build.yml`
- Release signing reads env vars: `ANDROID_KEYSTORE_PATH`, `ANDROID_KEYSTORE_PASSWORD`, `ANDROID_KEY_ALIAS`, `ANDROID_KEY_PASSWORD`
  (set by workflow from GitHub Secrets; falls back to debug signing if absent)
- APK output: `android/app/build/outputs/apk/release/*.apk`
- Trigger: push to `main` touching `android/**`, `workflow_dispatch`, or tag `android-v*`
- Tag pushes create a GitHub Release with the APK attached.

Create keystore + secrets (PC, `keytool` only):
```bash
./scripts/create-android-keystore.sh
# run the printed `gh secret set ...` commands
```

## Notes / limitations

- MVP connects over HTTP + Bearer token on the home LAN (cleartext permitted via network security config).
- For QR pairing, use the URL/token output of `scripts/mobile-pair.sh` (manual entry in MVP; camera QR scanner is planned for Phase 2).
- Only one of chat (port 9932) / dev (port 9931) llama-server can be active at once on 8GB VRAM; `POST /api/mode/chat` switches automatically.
- Stop stores no partial assistant response on the PC; app reloads canonical session after stop.
- No local build artifacts are tracked (`.gitignore`: `.gradle/`, `android/build/`, `android/app/build/`, `local.properties`).
