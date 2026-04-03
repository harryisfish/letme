# LetMe

Lightweight remote phone control — adjust volume, brightness, lock screen, pause media, take screenshots, all without streaming video.

```
Your PC (letme-ctl)  ←──WebSocket──→  Relay Server (letme-server)  ←──WebSocket──→  Phone (Android App)
```

The phone runs a tiny background service (~10-15MB RAM) that maintains a heartbeat connection to the relay server. Commands are JSON messages — no video stream, no screen mirroring, minimal battery impact.

## Project Structure

```
letme/
├── server/         Relay server (Rust)
├── controller/     CLI controller (Rust)
└── android/        Android app (Kotlin)
```

## Quick Start

### 1. Build

```bash
cargo build --release
```

Produces two binaries:
- `target/release/letme-server` (2.4MB)
- `target/release/letme-ctl` (1.4MB)

### 2. Deploy Relay Server

**Direct:**

```bash
LETME_HOST=0.0.0.0 LETME_PORT=9900 ./target/release/letme-server
```

**Docker:**

```bash
docker compose up -d
```

The server is a stateless WebSocket relay. It routes messages between phones and controllers that share the same token. Put it behind nginx/caddy for TLS.

### 3. Install Android App

Open the `android/` directory in Android Studio, build the APK, and install it on the target phone.

First-time setup on the phone:
1. Enter the server URL (`ws://your-server:9900`) and a secret token
2. Grant permissions:
   - **Screenshot** — for remote screen capture
   - **Device Admin** — for remote screen lock
   - **Write Settings** — for brightness control
3. Tap **Start**

The service runs in the background with a persistent notification.

### 4. Control

```bash
./target/release/letme-ctl ws://your-server:9900 your-token
```

Or use environment variables:

```bash
export LETME_SERVER=ws://your-server:9900
export LETME_TOKEN=your-token
./target/release/letme-ctl
```

### Commands

| Command | Description |
|---------|-------------|
| `vol <0-100>` | Set volume percentage |
| `vol+` / `vol-` | Volume up / down |
| `mute` | Toggle mute |
| `bright <0-100>` | Set brightness percentage |
| `bright+` / `bright-` | Brightness up / down |
| `screenoff` | Lock screen |
| `screenshot` | Capture and save screenshot |
| `pause` / `play` | Media playback control |
| `status` | Get phone status (volume, brightness, battery, screen state) |

## Environment Variables

### Server

| Variable | Default | Description |
|----------|---------|-------------|
| `LETME_HOST` | `0.0.0.0` | Bind address |
| `LETME_PORT` | `9900` | Bind port |

### Controller

| Variable | Description |
|----------|-------------|
| `LETME_SERVER` | Server WebSocket URL |
| `LETME_TOKEN` | Authentication token |

## Security

The token is a shared secret between the phone and controller. Anyone with the token can control the phone. Use a strong, random token and TLS (wss://) in production.

## License

MIT
