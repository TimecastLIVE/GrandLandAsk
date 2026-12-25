# GrandLandAsk

Personal AI Helper Parrot companion for Paper servers (pure Java 17 / Paper API, zero NMS, zero Citizens).

## Features
- **`/ask <question>`:** Spawns a personal **Grand Land Helper** parrot `3.5` blocks in front of the player (visible **only** to that player via Paper's native `hideEntity`).
- **Smooth Gaze & Puff-of-Smoke Despawn:** Continuously turns to look at the player's eyes; disappears in a puff of smoke if the player walks `>12` blocks away, switches worlds, runs `/ask dismiss`, or after `60s` idle.
- **Zero-Lag Async AI Bridge:** Sends questions off the main thread to `GrandLandDiscordBot`'s localhost-only `/ask` endpoint (`127.0.0.1:25568`), sharing the exact same read-only `Grand-Land-Guide` AI, Flash-Lite models, per-player spacing, and daily cap.

## Commands & Permissions
| Command | Permission | Description |
| :--- | :--- | :--- |
| `/ask <question>` | `grandlandask.use` | Summon the helper parrot and ask a question |
| `/ask dismiss` | `grandlandask.use` | Dismiss your helper parrot early |
| `/ask reload` | `grandlandask.admin` | Reload `config.yml` |

## Build
```bash
node build.mjs
```
Produces `dist/GrandLandAsk-1.0.0.jar`.
