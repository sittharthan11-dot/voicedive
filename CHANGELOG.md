# Changelog

## 0.9 (build 15)
Owner sent a video with a character style they like: one simple glowing ball with pill eyes, all character in the motion.
- **The liquid mic is now the character** (own design: water-drop colours, its own floating droplet). The mic symbol
  splits into two eyes; it crouches, jumps to the top with a liquid trail, a card opens and it sits on it and acts.
- Moods: message (reads along the lines), charging (fills up to the real level), low battery, music, bedtime.
- Real triggers: charger plugged in, battery low. A happy hop when a task is done. Eyes open while listening and working.
- Replaces the bunny, bear, kitten and frog. Much lighter to draw (no 3D ray marching).

## 0.8.1 (build 14)
Owner: it cut in before the sentence was finished, and got many words wrong.
- **New listener (`Ear`, `SpeechGate`)**: VoiceDive records by itself; Gemini writes the speech down and
  judges whether the sentence is finished. Finished: goes after a 1.4 s pause. Unfinished: waits up to 5 s.
- Gemini is told about Indian English, mixed languages, the installed app names and the question it just asked.
- Tap the mic again to send at once. Music and videos pause while listening.
- Android's speech engine is only the backup (no key, no internet, free limit), now set to English (India).
- The run log shows how each command was heard.
- Windows version put on hold: the owner found it didn't work well. Focus is the tablet.

## 0.8 (build 13) and the first Windows version
Owner asked for complex jobs (games, video editing, 3D) compared with Skydive, and the gaps closed.
**Tablet**
- **Fixed: taps by position missed.** Gemini answers in 0-1000 positions; they were read as pixels.
  This broke every screen without labelled buttons (games, timelines, 3D canvases).
- New touches: drag (with hold), double tap, pinch, two-finger twist and pan, freehand drawing, up to 5 fingers.
- Long jobs: a plan with step numbers, notes it keeps between looks, up to 45 looks, then asks to go on.
- **Talk while it works**: tap the mic mid-task to correct it. Stop = the Stop button or Volume Down.
- Compares pictures to see whether an action had any effect (the old check misfired in games).
- Sharper picture and extra know-how for games, video editors and 3D/drawing apps.
**Windows** (`windows/`, release tag `windows`)
- Same brain with mouse and keyboard. Ctrl+Alt+Space talks, Ctrl+Alt+Q or grabbing the mouse stops.
- `look_at_video` + `edit_video`: sees and cuts video files directly with ffmpeg; originals are never changed.
- `make_3d`: Gemini writes a Blender script, it is checked (no files, internet or programs), then built in Blender.
- Every build runs a self-test on a real Windows desktop before it is published.

## 0.7 (build 12)
Owner's design direction after several rounds: no big mascot. The mic itself is liquid, flows up to
the status bar, and small, cute, high-detail characters pop out of the notification.
- **Liquid mic** (`LiquidView`, `assets/liquid.agsl`, Android 13+): a liquid creature swirls around
  the mic, ripples with the owner's real voice level, spins faster while working.
- **Tiny friends**: the mic flows up, opens into a card, and a 3D-shaded friend pops out.
  Bear = charging (real trigger). Bunny, kitten and frog are previews in the app.
- Resting costs no drawing: it swims for a few seconds, then holds still until needed.
- Falls back to the plain mic on older Android, or via "Use the plain mic" in the app.

## 0.6.1 (build 11)
Owner log (tab): Gemini Flash sometimes took 30–60 s or timed out; "go back" waited a minute;
"search in YouTube for AI videos" became a Google search; Stop didn't stop a slow request.
- **Instant screen commands (no AI)**: back, home/close/minimise, recents, notifications, screenshot,
  scroll up/down, play/pause/next/previous.
- **YouTube search phrasing**: "search (in) YouTube for X", "YouTube search X", "find X on YouTube".
  Searches mentioning "here"/"this" go to Gemini (they need the current screen).
- **Never hang**: a Gemini answer slower than 20 s counts as busy → retry → other model.
- **Short, simple requests use Flash-Lite first** (fast); multi-step ones use Flash.
- **Stop aborts** a Gemini request in progress immediately.
- `save_note` tries Google Keep, then the device's Notes app, then a picker.

## 0.6 (build 10)
Owner testing on tab + phone: answers to VoiceDive's questions piled up and swallowed new commands;
the log lost earlier tasks; it asked the owner to take screenshots/seek videos; a tap on Chrome's
"Images" was ignored; searches opened Chrome while in Brave; Flash-Lite was weak and often busy.
- **Follow-up questions**: an answer only counts for 90 s, only one level deep, and anything that
  sounds like a new command (projector, tab, open/play/search…) is treated as a new command.
- **Activity log** kept across tasks and restarts (last ~300 lines), with results of every command.
- **New tools**: `screenshot`, `paste`, `set_progress` (seek bars/sliders, e.g. jump to minute 30),
  `media` (play/pause/next/previous/forward/rewind). Sliders show their position to Gemini.
- **Web pages** get a real finger-tap instead of an accessibility click.
- **Typing is visible**: text appears progressively, like a keyboard.
- **Browser**: web searches stay in the browser you're using (or the one you name, e.g. Brave).
- **Model**: standard is gemini-3.8-flash again; if it's busy, VoiceDive tries Flash-Lite once.
- **Status bubble**: shows the last 3 updates, older ones dimmed, newest bold, on a shaded card.
- Clearer message when the other device's VoiceDive is off.

## 0.5 (build 9)
Owner logs: on the Find X9 (ColorOS 17) the system switches accessibility off ~2 s after ANY action
(screenshot, scroll, opening an app), even with screenshots off. The tab (ColorOS 16) works but
looped tapping the same link 8 times and once sent a malformed step.
- **Phone = remote mode**: no accessibility needed. From the app it opens apps, searches, sets alarms,
  and controls the projector and the tab.
- **Hands-free**: after each answer VoiceDive speaks and listens again (app and floating mic).
  Say "stop"/"thanks" or stay quiet twice to end.
- **Stuck detection**: the same action on an unchanged screen is blocked and Gemini is told to try
  something else; if it keeps happening it switches to gemini-3.8-flash for the rest of the task.
- **Tolerant steps**: accepts `{"open_app":"Keep"}` as well as `{"do":"open_app","app":"Keep"}`.
- **New tools**: `save_note` (Google Keep or any notes app) and `copy` (clipboard).
- **Routing**: understands "tell the tab to …", "tab: …", "on my tablet", and common mishearings
  of projector ("protector", "projecter").

## 0.4.4 (build 8)
Find X9 logs: each time, the system switched screen control off ~2 s after VoiceDive took a
screenshot for Gemini (tab on ColorOS 16 is fine).
- "Screenshots to Gemini" setting. When off, VoiceDive reads the screen's text and buttons only.
- Automatic: if the system stops VoiceDive within 6 s of a screenshot, screenshots are switched
  off on that device and it's noted in the history.
- Gemini "busy" errors (503 etc.) are retried twice with a short wait.

## 0.4.3 (build 7)
Find X9 log: "screen control started" then "system unbound" 3 s later, no crash. The system is
switching it off on purpose.
- Removed key-event filtering (the Volume Down stop). Intercepting keys is a classic keylogger
  capability and the most likely thing ColorOS 16 / Android 16 objects to. Stop is the ■ button.
- Startup is staged and logged step by step (basics → floating mic after 1.5 s → link after 6 s).
- The full-screen glow window is now created only when a task runs, not at startup.

## 0.4.2 (build 6)
- Floating mic can be hidden: hold it for a second, or use "Hide floating mic" in the app.
- "Turn VoiceDive off" button (switches its screen control off without uninstalling).
- Records when screen control starts/stops, shown in the log, to diagnose the Find X9 switching it off.

## 0.4.1 (build 5)
Owner report: on the Find X9 (ColorOS 16 / Android 16) the Accessibility switch turned itself off
after ~2 seconds, a sign the service crashed on start.
- Every startup step is guarded so a failure can't crash the service.
- Phone/tab discovery callbacks are guarded.
- Crashes and startup errors are saved and shown in the app with "Copy report".

## 0.4 (build 4)
Goal: phone, tab and projector controlling each other.
- **Projector control** using the same protocol as the Google TV phone remote: find on Wi-Fi,
  pair once with the 6-character code, then power on/off, buttons, volume, open apps
  (Netflix, YouTube, JioHotstar, Prime Video, Spotify, YouTube Music, Play Store, Settings, or any
  app by package), YouTube search, typing, and "install X" (opens the Play Store; you press Install).
  Anything unusual for the projector goes to Gemini as a short list of remote steps.
- **Phone ⇄ Tab link** over Wi-Fi: "on tab, open YouTube" from the phone; "on phone, …" from the tab.
  Devices find each other automatically; every command is signed with a shared link code.
- **Router**: every spoken or typed command goes to the projector, the other device, a scene,
  or this screen's agent. The floating mic uses it too.
- **Scene "my setup"**: projector on, then "What should I put on?" with big app buttons and the mic listening.
- **Trigger links for NFC tags / automation apps**: `voicedive://run?cmd=...`. Projector commands,
  scenes and instant shortcuts run directly; anything that would act on the screen asks first.
  Web pages can't fire these links.
- **New home screen**: dark card layout with a big mic, "Send to" chips, quick actions,
  projector remote pad, Devices (pairing + link), collapsible Setup, and the run log.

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
