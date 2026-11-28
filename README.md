# RemotePC

Control a Windows PC from an Android phone, through a relay you host yourself.
No session time limits, no account, no third-party service seeing your screen.

* **`server/`** — a small Node relay you deploy to Render (free plan is enough).
* **`agent/`** — a Python program that runs on the Windows PC being controlled.
* **`android/`** — the native Android app. A prebuilt APK is at `RemotePC.apk`.

---

## How it works

```
   Android app  ──wss──▶   Render relay   ◀──wss──  Windows agent
   (viewer)                 (dumb pipe)              (your laptop)
```

Both ends dial *out* to the relay, so neither needs a public IP, port forwarding
or a firewall change. The relay joins them by **room id** and copies bytes
between them.

The relay cannot read the session. The pairing key never leaves your devices:

```
room id = SHA-256("remotepc-room-v1" + key)[:16]     ← all the relay ever learns
AES key = SHA-256("remotepc-enc-v1"  + key)          ← never transmitted
```

Every frame and every keystroke is AES-256-GCM encrypted with that key before
it is sent. The relay sees only ciphertext and a hash.

**Screen encoding.** The desktop is downscaled, cut into 128 px tiles, and only
tiles whose pixels changed since the last frame are re-sent as JPEG. Normal
desktop work costs a few KB per frame rather than a few hundred. Measured on a
1920×1080 desktop at 1280 px / quality 55: **~4.6 KB per frame**.

Because a delta is only valid if every earlier frame arrived, the agent uses
stop-and-wait flow control — it will not capture a new frame until the phone
acknowledges the previous one (max 2 in flight). A slow phone gets a lower
frame rate instead of a progressively corrupted image.

---

## Setup

### 1. Deploy the relay to Render

Push this repository to GitHub, then on [render.com](https://render.com):

**Blueprint (easiest):** New → *Blueprint* → pick the repo. `render.yaml` at the
repo root configures everything.

**Or by hand:** New → *Web Service* → pick the repo, then set

| Field | Value |
|---|---|
| Root directory | `server` |
| Runtime | Node |
| Build command | `npm install` |
| Start command | `node server.js` |
| Health check path | `/health` |
| Plan | Free |

Nothing else to configure — there are no secrets or environment variables,
because the relay has no idea what it is relaying.

When it is live, open `https://YOUR-APP.onrender.com/health`. You should see:

```json
{"ok":true,"service":"remotepc-relay","rooms":0,"agents":0,"viewers":0}
```

### 2. Run the agent on the Windows PC

**Easiest:** double-click `RemotePC.bat` in the repo root. First run installs
and asks for the relay URL; every later run just starts the agent.
`RemotePC.bat key` shows the pairing key, `RemotePC.bat stop` stops the agent.
The manual PowerShell steps below do the same thing.

```powershell
cd agent
powershell -ExecutionPolicy Bypass -File install.ps1
```

It asks for the relay URL, installs into a private virtualenv, prints your
**pairing key**, and registers a logon task so the agent restarts with Windows.

```
  Pairing key : XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX-XXXX
```

Then start it:

```powershell
.\start.ps1
```

Useful afterwards: `.\show-key.ps1`, `.\start.ps1 --reset-key`, `.\uninstall.ps1`.
Logs are at `%APPDATA%\RemotePC\agent.log`.

### 3. Install the app on the phone

Copy `RemotePC.apk` to the phone and open it. Android will ask you to allow
installing from this source — this is normal for an app not from the Play Store.

Enter the relay URL and the pairing key, then tap **Connect**.

---

## Using it

| Gesture | Action |
|---|---|
| Tap | Left click |
| Long press | Right click |
| Double-tap, then drag | Click and drag (move windows, select text) |
| Drag | Move the pointer |
| Two-finger drag | Scroll wheel |
| **Pan** mode | One finger pans, pinch zooms — no input is sent |

**Keys** opens a bar with Esc, Tab, arrows, Del, F5, F11 and combinations like
Alt+Tab and Ctrl+C. Ctrl / Alt / Shift / Win are *sticky*: tap one, then tap
another key or type a letter, and they are sent together and released.

**Keyboard** opens the phone's soft keyboard. Typed characters are sent as
Unicode, so the PC's keyboard layout does not matter.

---

## Limits you should know about

- **Latency is dominated by where the relay runs.** Render's default region is
  Oregon; from India that is a ~500 ms round trip per frame ack. The agent sizes
  its in-flight window from the measured RTT so throughput stays smooth, but
  click-to-pixel delay still pays the full trip. For a nearer relay, create the
  service in Singapore (a region cannot be changed on an existing service).

These are inherent to a user-mode agent, not bugs:

* **The Windows lock screen, UAC prompts and Ctrl+Alt+Del cannot be
  controlled.** They run on Windows' secure desktop, which no ordinary program
  can reach. If the PC locks while you are away, you are locked out until you
  return. Disable auto-lock and sleep before you leave:
  *Settings → System → Power* → screen and sleep **Never** (plugged in), and
  *Settings → Accounts → Sign-in options* → do not require sign-in on wake.
  The agent also asks Windows to stay awake while it runs, but that cannot
  override a policy that locks the session.
* **It cannot start before someone logs in.** The logon task runs after sign-in.
* **Closing the lid still sleeps the laptop** unless you change the lid action.
* **Audio is not forwarded.** Video and input only.
* **Render's free plan sleeps** after about 15 minutes with no HTTP traffic, and
  a cold start takes roughly 30–60 seconds. The agent pings `/health` every
  9 minutes to prevent this, and the app shows "Waking server…" and retries for
  40 seconds if it happens anyway. Free-plan bandwidth is finite — at ~4.6 KB
  per frame an hour of active use is on the order of a few hundred MB, so check
  your usage if you use it heavily.

## Security

Anyone holding the pairing key has full control of the PC — treat it like a
password. It is generated randomly on the PC and is never sent anywhere, not
even to the relay. If it leaks, run `.\start.ps1 --reset-key` and re-pair.

The relay accepts any well-formed room id, so it is effectively a public
rendezvous point; its security rests entirely on the room id being an
unguessable 128-bit hash and on payloads being encrypted end-to-end. Do not
rely on the relay itself keeping anyone out.

The APK is signed with the Android debug key so it can be sideloaded. Replace
it with a real keystore before distributing it to anyone else.

## Building the app yourself

Requires JDK 17–21 and the Android SDK (compileSdk 36).

```bash
cd android
./gradlew test assembleRelease
# → app/build/outputs/apk/release/app-release.apk
```

`./gradlew test` runs the cross-language conformance tests: they decrypt and
parse a frame produced by the Python agent and check the Kotlin encoders emit
byte-identical messages, so the two implementations cannot drift apart
unnoticed.
