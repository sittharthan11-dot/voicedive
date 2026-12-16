# VoiceDive

Talk to your Android tablet and it does things for you. A small, phone-only take on
OpenAI Skydive, inspired by the open-source [Freefall](https://github.com/walidboulanouar/freefall) (MIT).

**Download the latest build:** [VoiceDive.apk](../../releases/latest/download/VoiceDive.apk)

## How it works

- An Android **accessibility service** shows a floating 🎤 bubble on every screen.
- You tap it and speak. Android's speech engine turns your voice into text.
- Each step, VoiceDive takes a screenshot, reads the list of buttons and text fields,
  and asks **Gemini** for one next action (tap, type, scroll, open app, back…).
- It carries the action out, then looks again, up to 25 steps.
- Before anything that sends, deletes, pays, buys, posts or calls, it shows **Yes / No** and waits.
- Stop any time with **■ Stop** or **Volume Down**.

## Setup on the tablet

1. Install `VoiceDive.apk` (allow "Install unknown apps" for your browser if asked).
2. Open VoiceDive, paste a free Gemini key from https://aistudio.google.com/apikey, tap **Save and test key**.
3. Tap **Allow microphone**.
4. Tap **Open Accessibility settings** → Downloaded apps → VoiceDive → On.
   If it's greyed out: App info → ⋮ → **Allow restricted settings**, then try again.
5. Tap **Don't restrict battery**, and in App info → Battery allow background activity / auto-launch.

## Code

| File | What it does |
|---|---|
| `app/src/main/java/com/voicedive/app/AgentService.kt` | Floating mic, voice, screenshot, screen reading, the agent loop, the safety check, taps/typing |
| `app/src/main/java/com/voicedive/app/Gemini.kt` | Talks to the Gemini API |
| `app/src/main/java/com/voicedive/app/MainActivity.kt` | Setup screen |
| `.github/workflows/build.yml` | Builds the APK on every push and publishes it as a release |

`app/debug.keystore` is a throwaway signing key kept in the repo so every new build installs as an update.

## Privacy

Screenshots and the on-screen text are sent to Google's Gemini API only while a task runs.
On Gemini's free tier, Google may use that data to improve its products, so don't run it on
screens with private information. Your key stays on the device.
