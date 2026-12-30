# ClawFS Android Client

Native Android (Kotlin + Jetpack Compose) client for [`clawfs(4)`](https://github.com/caerwynj/limbo-claw) over the **9P2000 / Inferno Styx** protocol with automatic service discovery via the **Inferno Registry** (`registry(4)`).

## How Discovery & Connection Works

1. Connects over TCP to the Inferno registry at `192.168.0.201:6675` (configurable in the **Daemon** tab).
2. Negotiates `9P2000` (`Tversion`) and attaches with `auth none` (`Tattach`).
3. Reads `/index`, parses Inferno `unquoted` key/value service lines, and locates `resource claw`.
4. Connects directly over Styx/9P2000 to the discovered `clawfs` host and port, then clones a private request slot via `/clone` (`/req/<N>`).
5. Multiplexes concurrent 9P2000 RPCs on the single TCP socket:
   - Live blocking tail of `/stream`
   - Prompt submission on `/req/<N>/prompt` (enqueued on `Tclunk`) + blocking read on `/req/<N>/reply`
   - Real-time polling of `/status`, `/meter`, and `/ctl`
   - FTS5 memory queries on `/memory`
   - Full scheduled job management on `/jobs/`

## Features

- **Chat & Live Stream**: Switch between the multi-host live `/stream` feed (with styled prompt, `[shell]` tool, reply, job, meter, and error cards) and your device's private `/req/<N>` conversation. Includes `mode voice` / `mode text` toggle and slash commands (`/status`, `/reset`, `/model`, `/trim`, `/memory`, `/jobs`, `/clear`, `/reconnect`).
- **Jobs**: Browse `/jobs/`, create new recurring (`every`) or one-shot (`once`) jobs via `/jobs/clone`, toggle `enable`/`disable`, trigger `run`, inspect `/jobs/<J>/output`, edit, or `remove`.
- **Memory**: Query SQLite3 FTS5 `turns_fts` via `/memory` with highlighted `[...]` snippet matches.
- **Daemon & Registry**: Inspect `/ctl`, switch models, trim or reset live context, inspect all services published in `/mnt/registry/index`, and configure registry host/port or a direct `clawfs` address override.

## Build & Install

```bash
./gradlew testDebugUnitTest assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
