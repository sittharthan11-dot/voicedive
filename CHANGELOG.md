# Changelog

## 0.3 (build 3)
Owner report: "set an alarm" opened the Clock app's new-alarm screen; the agent couldn't work the
time wheel and saved an alarm at the current time.
- Alarm shortcut now understands everyday phrasing: "wake me up at 6", "set alarm for six thirty",
  "7 tomorrow morning", "10 tonight", "5:30 in the evening", "7 o'clock".
- Gemini gets direct `set_alarm` / `set_timer` tools and is told never to use the Clock screens.
- New rule for Gemini: don't fight time wheels/sliders (ask instead) and never press Save unless
  every field shows the requested value.

## 0.2 (build 2)
Owner feedback on 0.1: "open Chrome and check today's weather" took ~2 minutes, then stopped with a
message that couldn't be read. The corner bubble didn't feel like Skydive.

**Faster**
- Instant shortcuts with no AI call: open an app, web search, weather, YouTube search, alarm, timer,
  settings pages, directions.
- Gemini now returns a short *plan* (up to 6 actions), not one tap per call. Later steps find buttons
  by their visible text after the screen changes.
- Minimal thinking for Gemini 3 models (`thinkingLevel`), smaller screenshots.
- Default model is now `gemini-3.5-flash-lite` (existing 0.1 installs are moved over once).
- Waits for the screen to stop changing instead of fixed 1.2 s pauses.
- New actions: `web_search`, `open_url`.

**Looks like Skydive**
- Bar at the bottom centre: big mic, large readable status text that wraps fully.
- Glowing screen edge while it works; a ring flashes where it taps.
- Big "Yes, do it" / "No" buttons for risky steps.
- Our bar is hidden from screenshots and lets taps pass through, so it never blocks the agent.

**Debugging**
- "Last run log" in the app with Show and Copy, including every Gemini reply and timing.
- Errors show the full message.

## 0.1 (build 1)
- First version: floating mic, Android speech, screenshot + element list to Gemini, one action per call,
  confirm before risky actions, Volume Down to stop. Built by GitHub Actions, installed as an APK.
