# Roadmap / to-do

Status of the VoiceDive project. Newest decisions at the top.

## Now
- [ ] Owner tests 0.8.1 listening on the tab: pauses, accuracy, names.
- Windows version is on hold (owner, 24 Dec).
- [ ] Owner tests 0.8: a chess app, a CapCut trim, a drawing on the tab; the video and Blender examples on Windows.
- [ ] Owner tests 0.7 on the Oppo Pad: smoothness, battery, card position, look of the liquid mic.
- [ ] Then hook up the other friends: bunny = new messages, kitten = bedtime, frog = music.
- [ ] Test 0.5: hands-free on tab and phone; phone remote mode; "tell the tab to …".
- [ ] Next big step: **Live mode** with Gemini Live (two-way voice, interruptions, actions while talking).
- [ ] Owner pairs the Vibe One and tests: power on/off, open apps, YouTube search, remote pad.
- [ ] Owner installs on the Find X9 too, sets the same link code, tests "on tab, …" / "on phone, …".
- [ ] Check: does the projector wake from standby over Wi-Fi? If not, add IR power via the Find X9's IR blaster.

## Next ideas
- [ ] Music mode: phone plays music to the projector's speaker over Bluetooth (picture off).
- [ ] Scenes editor: create named scenes by voice ("when I say movie night, …").
- [ ] Hand the projector pairing from one device to the other so you only pair once.
- [ ] Give Gemini more direct "tools" (Android intents) instead of tapping through screens:
      calendar events, contacts/calls, share text, open a specific settings toggle.
- [ ] More shortcuts: WhatsApp message to a contact (with confirm), call a contact (with confirm),
      play/pause media, volume, brightness, flashlight, screenshot.
- [ ] Let the owner move the bar (top / bottom) and shrink it to a small dot.
- [ ] Tamil / Hindi speech: choose the speech language in settings.
- [ ] Wake without tapping (e.g. long-press Volume Up) instead of tapping the mic.
- [ ] Skip the screenshot when the element list is clear enough (fewer tokens, faster).
- [ ] Gemini Live (streaming voice + screen) for a true Skydive-style feel; needs testing on the free tier.
- [ ] "Guide" mode: point and explain on screen without tapping (like Freefall's Guide mode).

## Known limits
- **ColorOS 17 (Find X9)** switches accessibility off when a sideloaded app performs any action.
  The phone runs as a remote; the tab (ColorOS 16) does screen tasks.
- Free Gemini plan allows only a few requests per minute; long tasks pause while the limit resets.
- Play Protect blocks installing apps that use Accessibility from a browser in India: turn
  Play Protect scanning off just while installing, then back on.
- Android "restricted settings": App info → ⋮ → Allow restricted settings before turning on Accessibility.

## Decisions
- Phone-only build: code is written by Claude, built by GitHub Actions, installed from Releases.
- Model: Gemini API (free key from AI Studio). A Claude or Gemini app subscription does not include API use.
- Based on ideas from Freefall (MIT): plan-then-act, safety gate before risky actions, kill switch.
