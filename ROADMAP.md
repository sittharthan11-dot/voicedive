# Roadmap / to-do

Status of the VoiceDive project. Newest decisions at the top.

## Now
- [ ] Owner tests 0.2 on the Oppo tablet and shares the "Last run log" for anything that fails.

## Next ideas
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
- Free Gemini plan allows only a few requests per minute; long tasks pause while the limit resets.
- Play Protect blocks installing apps that use Accessibility from a browser in India: turn
  Play Protect scanning off just while installing, then back on.
- Android "restricted settings": App info → ⋮ → Allow restricted settings before turning on Accessibility.

## Decisions
- Phone-only build: code is written by Claude, built by GitHub Actions, installed from Releases.
- Model: Gemini API (free key from AI Studio). A Claude or Gemini app subscription does not include API use.
- Based on ideas from Freefall (MIT): plan-then-act, safety gate before risky actions, kill switch.
