<img src="assets/icon.svg" width="64" height="64" alt="">

# simply

**Your phone, from your PC — in seconds, with your permission.**

Pair your phone with your PC using a 6-digit code (or QR scan), then — only
what *you* allow on the phone — share:

- 🎥 **Camera** — turn your phone into a live webcam for your PC
- 🎤 **Microphone** — live audio feed
- 🖥️ **Screen sharing** — where the browser supports it (Android Chrome, desktop)
- 📁 **Files & photos** — pick on the phone, download on the PC (peer-to-peer, never uploaded to a server)
- 📍 **Location** — live GPS updates with a Maps link on the PC
- 📋 **Clipboard** — send/receive text between devices
- 🔔 **Alerts** — PC can send a notification to the phone
- ℹ️ **Device info** — battery, browser, screen, connection

Works on **Android and iPhone** in the mobile browser — no app-store install
(the phone app is also installable to the home screen as a PWA).

## Run it (30 seconds)

```bash
npm start          # no dependencies to install — Node built-ins only
```

Then open <http://localhost:3000> on your PC → **Open PC dashboard** →
scan the QR with your phone (or open the link / type the 6-digit code) →
tap the toggles you want to share on the phone.

> **Same-Wi-Fi tip:** a QR generated from a `localhost` page points your phone
> at itself. The server prints a `Same Wi-Fi: http://192.168.x.x:3000/` address
> at startup (the dashboard reminds you too) — open *that* on your PC so the
> QR works from your phone.

## ⚠️ Camera/mic/location need HTTPS

Browsers (correctly) block camera, microphone and location permission prompts
on plain-HTTP pages — except `localhost`. Files, clipboard and device info
work over HTTP on your home Wi-Fi, but for the *full* experience use HTTPS.
Two easy ways:

### Option A — deploy free (works from anywhere 🌍)

1. Push this repo to GitHub.
2. [render.com](https://render.com) → **New → Blueprint** → pick the repo
   (there's a ready-made `render.yaml`), *or* Railway / Fly.io with `npm start`.
3. Open your `https://…` URL on your PC, scan the QR on your phone from
   **any network** — no same-Wi-Fi requirement.

### Option B — tunnel your PC (also works from anywhere)

```bash
# pick one:
npx cloudflared tunnel --url http://localhost:3000
# or:  ngrok http 3000
```

Open the HTTPS tunnel URL on your PC and QR-pair your phone as usual.

## How it works

```
Phone (browser) ◄── WebRTC (encrypted media + files, peer-to-peer) ──► PC (browser)
      ▲                                                                  ▲
      └────────────── pairing + signalling only ─────────────────────────┘
                              server.js (zero dependencies)
```

- `server.js` — pairs devices with a 6-digit code and relays the WebRTC
  handshake (offer/answer/ICE) and small control messages over SSE.
  **Media and files never pass through the server.**
- `public/pc.html` + `pc.js` — PC dashboard: QR pairing, live feed, file
  downloads, location, clipboard, alerts.
- `public/phone.html` + `phone.js` — phone app: permission toggles for
  camera/mic/screen/location, file sending over a WebRTC data channel,
  clipboard sharing.
- `public/common.js` — shared relay client and helpers.

## Honest limitations ("anything from the mobile"?)

iOS and Android sandbox every browser page: a web app **cannot** silently
read SMS, call logs, WhatsApp/other-app data, or other apps' notifications —
and it never should without the owner's explicit tap. That's by design.
Everything above requires the phone owner's permission tap, and every stream
stops instantly when you toggle it off.

## Phase 2 — Android companion app (`android/`)

A small native Kotlin app (`dev.simply.companion`, framework-only, no
third-party dependencies) that pairs with **the same dashboard** using the
same 6-digit code, and unlocks the deeper Android-only access the browser
can't reach. Everything is behind Android's own permission prompts — grant
only what you're comfortable sharing:

| Capability | How |
|---|---|
| 🔔 **Notification mirror** | Grant "Notification access" in Settings (app deep-links you there); phone notifications stream live to the PC dashboard |
| 💬 **Recent SMS** | `READ_SMS` (runtime grant) → PC dashboard **Recent SMS** button |
| 📞 **Recent calls** | `READ_CALL_LOG` → **Recent calls** button |
| 👥 **Contacts search** | `READ_CONTACTS` → type a name/number on the PC, get matches |
| 📍 **Location once / live** | `ACCESS_FINE_LOCATION` |
| 📋 **Clipboard** read/write | foreground app, same protocol as the web app |
| 🧩 **Installed apps** | list of launchable apps |
| 📁 **File send** | system file picker → uploads to the server (`POST /api/upload`), PC downloads it peer-session-locally |
| ℹ️ **Rich device info** | model, Android version, battery, storage, local IP |

Camera/mic/screen **live streaming** still uses the browser phone app
(WebRTC) — open `phone.html` on the phone for that; the companion covers
device data. The two can even pair to the same PC session era (one at a time
per code).

### Build & install the companion

The debug APK is prebuilt at [`releases/simply-companion.apk`](releases/simply-companion.apk).
To rebuild from source (needs JDK 17+ and the Android SDK):

```bash
cd android
./gradlew assembleDebug        # → app/build/outputs/apk/debug/app-debug.apk
# or with a phone connected over USB debugging:
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Then: open the app → tap **Grant …** for the permissions you want →
**Notification mirror access** if you want mirrored notifications →
enter your server URL (your PC's LAN address while testing, or your
deployed HTTPS URL from anywhere) + the 6-digit code from the PC dashboard → **Connect**.

## Paired = trusted (one-time setup, then hands-free)

After pairing, you do **one** setup pass on the phone; after that your PC can
request everything without you tapping again:

- **Android companion:** on Connect (trusted mode is on by default) it asks
  for SMS / call-log / contacts / location / camera / mic permissions in one
  flow. Android keeps grants until you revoke them, so later PC requests
  (SMS, calls, contacts, location, photo, screenshot, voice clip, clipboard,
  alerts) run silently — including auto-retry if a PC request was the thing
  that triggered the prompt. Three Settings grants are also one-time and
  unlock the rest: **notification mirror**, **All-files access** (browse &
  send any file with no picker dialog), and **background location**, plus a
  battery-optimisation exemption so the connection survives in the pocket.
  The app shows a live ✓/○ access checklist. Turn trusted mode **off** in the
  app if you want a confirm dialog on the phone for sensitive requests instead.
- **Browser phone app:** tap *“Grant camera, mic, location & alerts — once”*
  and keep *Trusted mode* on. Browsers remember site permissions per origin,
  so PC-initiated camera/mic/location requests then start without prompts.

Two things no app can bypass — the operating system owns these, for any app:

- **Screen recording** always needs Android's / the browser's one consent per
  session (after that, screenshots are tap-free).
- **File picker & screen-share choosers** in a browser need a tap on the
  phone (the Android companion avoids the picker entirely with All-files access).

> Tip: over plain-HTTP LAN addresses browsers block camera/mic/location
> entirely. The Android companion has no such restriction; for the browser
> app use the free HTTPS deploy/tunnel (above).

## Security notes

- Pairing codes are single-room (6 digits, rooms expire after 2 hours).
- Keep the code private — anyone with it can pair *as the phone* to your PC
  session. Start a **New pairing code** to invalidate the old one.
- Camera/mic/screen/file transfers are encrypted in transit (WebRTC DTLS/SRTP).
- The server stores nothing about you; rooms live only in memory.

## Scripts

| Command | What |
|---|---|
| `npm start` | Run the server (default port 3000, `PORT` env to override) |
