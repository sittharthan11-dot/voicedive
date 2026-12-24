# VoiceDive

Talk to your Android tablet and it does things for you. A small, phone-only take on
OpenAI Skydive, inspired by the open-source [Freefall](https://github.com/walidboulanouar/freefall) (MIT).

**Download the latest build:** [VoiceDive.apk](../../releases/latest/download/VoiceDive.apk)

**Windows (test version):** [VoiceDive-Windows.exe](../../releases/download/windows/VoiceDive-Windows.exe), code in `windows/`

## How it works

- An Android **accessibility service** shows a 🎤 bar at the bottom of every screen.
- You tap it and speak. Android's speech engine turns your voice into text.
- Common requests (open an app, search, weather, YouTube, alarm, timer, settings, directions)
  run **instantly** with no AI call.
- Anything else: VoiceDive takes a screenshot, reads the list of buttons and text fields,
  and asks **Gemini** for a short plan (a few taps/typing steps), carries it out, and looks again.
- The screen edge glows while it works, and a ring shows where it taps.
- **Projector**: pairs with Google TV (e.g. XGIMI Vibe One) like the Google TV phone remote, then
  turns it on/off, opens apps, searches YouTube and works as a remote.
- **Phone ⇄ Tab**: with VoiceDive on both and the same link code, say "on tab, …" or "on phone, …".
- **Triggers**: NFC tags and automation apps can start commands with `voicedive://run?cmd=...`.
- Before anything that sends, deletes, pays, buys, posts or calls, it shows **Yes / No** and waits.
- Stop any time with **■ Stop** or **Volume Down**.

## Setup on the tablet

1. Install `VoiceDive.apk` (allow "Install unknown apps" for your browser if asked).
2. Open VoiceDive, paste a free Gemini key from https://aistudio.google.com/apikey, tap **Save and test key**.
3. Tap **Allow microphone**.
4. Tap **Open Accessibility settings** → Downloaded apps → VoiceDive → On.
   If it's greyed out: App info → ⋮ → **Allow restricted settings**, then try again.
5. Tap **Don't restrict battery**, and in App info → Battery allow background activity / auto-launch.

See [CHANGELOG.md](CHANGELOG.md) for versions and [ROADMAP.md](ROADMAP.md) for what's next.

## Code

| File | What it does |
|---|---|
| `app/src/main/java/com/voicedive/app/AgentService.kt` | Floating mic, voice, screenshot, screen reading, the agent loop, the safety check, taps/typing |
| `app/src/main/java/com/voicedive/app/Shortcuts.kt` | Instant no-AI shortcuts |
| `app/src/main/java/com/voicedive/app/Apps.kt` | Finding/launching apps and links |
| `app/src/main/java/com/voicedive/app/GlowView.kt` | Edge glow and tap ring |
| `app/src/main/java/com/voicedive/app/Router.kt` | Sends each command to projector / other device / scene / this screen |
| `app/src/main/java/com/voicedive/app/Tv.kt`, `TvCert.kt`, `Proto.kt` | Google TV remote protocol (pairing + remote) |
| `app/src/main/java/com/voicedive/app/TvCommands.kt` | Projector commands (instant + Gemini) |
| `app/src/main/java/com/voicedive/app/Link.kt` | Phone ⇄ tab link |
| `app/src/main/java/com/voicedive/app/RunActivity.kt` | `voicedive://run` trigger links |
| `app/src/main/java/com/voicedive/app/Gemini.kt` | Talks to the Gemini API |
| `app/src/main/java/com/voicedive/app/MainActivity.kt` | Setup screen |
| `.github/workflows/build.yml` | Builds the APK on every push and publishes it as a release |

`app/debug.keystore` is a throwaway signing key kept in the repo so every new build installs as an update.

## Privacy

Screenshots and the on-screen text are sent to Google's Gemini API only while a task runs.
On Gemini's free tier, Google may use that data to improve its products, so don't run it on
screens with private information. Your key stays on the device.
