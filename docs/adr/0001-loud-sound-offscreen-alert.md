# ADR 0001: Making the first sound noticeable on the parent device

- **Status:** Accepted (2026-12-17)
- **Date:** 2026-12-15, revised 2026-12-16 after the maintainer's product direction in
  https://github.com/digitalesIch/open-babyphone/issues/128#issuecomment-7765051417 and
  2026-12-17 to match the implementation in PR #346
- **Issue:** https://github.com/digitalesIch/open-babyphone/issues/128 (Explore visual loud-sound indicators and lock-screen/off-screen parent alerts)
- **Deciders:** Klara (tech lead, service/notification), Mira (detector), Jonas (accessibility), Peter (scope)

## Context

A waveform helps once you are looking at the phone. In everyday use with Child Monitor, a parent
often noticed the screen brighten out of the corner of their eye **before** they consciously heard
crying. That early cue is the value we are missing: a cue that gets attention while the parent is
looking elsewhere.

So the priority is reversed from an earlier draft of this record:

1. **First priority: the visible Listen screen.** A brief rise above the background sound should
   brighten a large area promptly, then fade more slowly toward a dim resting state. Audio stays
   continuous and low latency. No two-second wait and no thirty-second cooldown for live feedback —
   that kind of hysteresis would swallow short, separate sounds. No strobing, no repeated automatic
   flashes, no information carried by colour alone. Missing audio must never be presented as quiet.
   Connection loss and playback failure remain their own, distinct warnings.
2. **Separate, optional follow-up:** notifications and vibration when the device is locked or the
   screen is off. They may benefit from filtering and an adjustable sensitivity, but they cannot
   replace the visible cue.

Current state in `ListenScreen.kt`: `AudioSignalState.LoudSound` is driven by `rollingLoudness()`
over `VolumeHistory` / `VolumeStatistics` (threshold 0.56, background mix up to 0.34, screenshot
baseline `listenLoudDark`). That signal cannot deliver the new priority: it averages 48 frames of
20 ms (~0.96 s) and normalises against a decaying session maximum (`maxVolume`, decay 0.9999 per
frame, half-life ~139 s, floor 0.25), so "loud" means "close to the loudest sound of the last few
minutes" rather than "above the room background". After a loud event a softer whimper is masked;
in a quiet room a small noise can look loud.

In `ListenService.kt`, the high-importance alert channel (`connection_lost_alert_channel`, with
vibration pattern) is posted only for connection trouble (`ListenAlert.ConnectionLost`,
`Interrupted`, `Stopped`, guarded by `lossAlertSent`) — never for loud audio, so on a locked or
screen-off device nothing happens today.

### Child Monitor, reviewed

`enguerrand/child-monitor` (`master`, GPL-3.0): the listen layout sets
`android:keepScreenOn="true"` (`activity_listen.xml:6`), and `VolumeView.kt:49-71` repaints the
entire canvas on every draw (`canvas.drawColor(rgb)`) from `r = volumeNorm x last frame`, triggered
by `postInvalidate()` after each decoded block (`ListenActivity.kt:51`, `ListenService.kt`). The
colour is a continuous curve, not a threshold: r 0.3 → `rgb(0,0,85)`, r 0.5 → `rgb(0,0,255)`,
r 0.75 → `rgb(127,127,255)`, r 1.0 → white. `VolumeHistory` raises `maxVolume` without any decay,
so the reference is the loudest event of the whole session: the same cry paints the screen white
early in the night and only light blue later. There is no lock-screen or wake code; the effect
exists only while the app is in the foreground and the device is unlocked, and the per-block jumps
can exceed 3 colour changes per second (WCAG 2.3.1).

What we take from it is the principle — a large bright surface that rises fast and fades slowly —
not the session-maximum reference and not the block-wise flicker.

## Decision

Two separate paths with different detectors and different timing.

### Priority 1: live feedback on the visible Listen screen

- **Detector (Mira; pure Kotlin, no Android imports).** Level relative to the room background, not
  to a session maximum and without a state machine, implemented in `LiveLoudEnvelope.kt`:
  - frame RMS in dBFS per 20 ms; the opening frame caps the initial background at −55 dBFS, so a
    stream that connects or reconnects while the child is already loud cues within 60 ms instead
    of staying "Quiet";
  - background `B` follows the frame with τ 3 s **only** while the frame is ≤ B + 3 dB; above that
    B is frozen, so a cry does not raise its own reference;
  - a separate sustained reference `S` (τ 10 s) tracks `level − 10 dB` for frames above
    `B + 3 dB`, never below `B`; the effective reference is `max(B, S)`. A sustained fan or long
    cry settles at about 0.75 instead of full scale, keeping headroom for the next louder sound;
  - delta above the reference maps 4–12 dB to target 0–1; envelope with attack τ 80 ms,
    release τ 1.2 s, drawn directly without a second animation;
  - start values 4 dB / 12 dB, the −55 dBFS ceiling and the 10 dB / 10 s sustain reference are
    provisional and must be calibrated from real recordings (whimper at 1 m and 3 m, night quiet);
    the device is still the blocker.
  - Synthetic check (noise floor −58 dBFS): two 1 s whimpers with a 30 s pause both reach 1.00
    with no self-masking; 50 % brightness after ~60 ms; a 10 s cry stays at 0.99–1.00 and settles
    at 0.75 over a minute; a loud opening stream cues within 200 ms; a sustained fan at −48 or
    −40 dBFS leaves at least 0.15 headroom for a brief louder sound; 8 Hz bursts ripple below
    0.07 of the scale; 60 s silence returns to 0.00; rustling up to σ 2 dB stays at 0.21.
  - Known limit: a permanently noisy room (fan) stays visibly bright — deliberately fail-loud;
    belongs in the user guide.
- **Screen (Jonas; measured).** Only the large card surface is colour-lerped between rest and
  alarm; title, chip and description sit on a solid scrim so text never runs through the
  brightness ramp (a through-ramp has a zone where neither light nor dark text reaches 4.5:1).
  - Dark: `#1A2235` → `#FFD27A` (ΔL 0.671). Scrim: title 14.81:1, description 7.40:1; chip
    solid `#5FF2D2`/`#080B12` 14.17:1; waveform `#5FF2D2` → `#1E1600` with hysteresis at
    L 0.18/0.155, minimum 3.31:1.
  - Light: `#E8ECF2` → `#B07817` (ΔL 0.608). Scrim: title 14.98:1, description 4.64:1; chip
    `#006B5E`/`#FFFFFF` 6.43:1; waveform `#006B5E` → `#1E1600` with hysteresis at L 0.46/0.50,
    minimum 3.15:1.
  - Ripple 0.07 of the scale gives max ΔL 0.092 (dark) / 0.066 (light) — below the 0.10 flash
    threshold. No animation on top of the envelope: the envelope is the smoothing; draw E directly.
  - Label "Loud sound" from E ≥ 0.30, back below 0.20. "No recent audio" gets its own dimmed
    surface and never reads as quiet: dark `#141A28` (description 8.11:1), light `#D5DBE5`
    (title `#101827`, description `#4A596E`, waveform `#006B5E`).
- **Acceptance (maintainer's field test, quoted verbatim from
  https://github.com/digitalesIch/open-babyphone/issues/128#issuecomment-7765051417):**

  > **Practical acceptance check:** Place the parent phone off to one side in a dim room. Try a
  > short whimper, a pause, then another one-second whimper within 30 seconds. Can you notice both
  > without reading the screen? Check that a steady sound stays steady, rapid bursts do not
  > flicker, and the screen settles when the room goes quiet. Compare against the current Listen
  > screen on the same phones and volume settings.

  Both whimpers must be noticeable without looking at the screen; that is the pass criterion.

### Optional follow-up: alert when locked or screen-off

**Separate, optional follow-up — not a prerequisite for the live screen.** The design sketch from
the earlier draft stands for this path only. It is opt-in and default off, and the channels stay
unarmed until the threshold is measured on a real device. **The 2 s sustain and 30 s cooldown are
notification policy for this path only; they do not apply to live feedback on the visible screen.**

- **Detector (Mira).** Absolute frame RMS in dBFS from the received, decoded PCM
  (`AudioCodecDefines.CODEC.decode(...)` in the `ListenService` playback loop); concealment frames
  (`!realFrame`) excluded. State machine `Idle -> Loud (sustain >= 2 s) -> Alerted (emit once) ->
  Cooldown (30 s)`, re-armed when the level drops below a release threshold. Pure function,
  independent of the live visual feedback and of audio playback, with replay tests from synthetic
  fixtures.
- **Notification (Klara).** Separate channels from `connection_lost_alert_channel`:
  `IMPORTANCE_DEFAULT`, no default sound, `VISIBILITY_PUBLIC`, silent update while the condition
  holds. Vibration per opt-in: on API 26+ the channel's `enableVibration` is authoritative and
  cannot be changed once created, so two channels are created up front, `loud_sound` (default) and
  `loud_sound_vibrate`, and the switch selects the channel; neither is mutated or deleted, system
  settings still win. **No** `USE_FULL_SCREEN_INTENT`, **no** screen wake, **no** activity launch.
  Alert cleared when the condition ends and when the session ends.
- **Settings:** switches default off, with a visible text label and plain-language description,
  announced by TalkBack/Switch Access — never an unlabelled, colour-only switch. **Hidden or
  disabled while `LoudSoundAlertThresholds.current()` returns `null`**, so a parent cannot enable
  alerts and vibration and receive neither. The label must match actual behaviour: the setting
  says screen-off, so the service must check screen/lock state (or the label must change), and
  the behaviour must be verified on a real phone with the screen on, locked and off, including
  notification restrictions, before it is enabled.
- **Permissions** already declared: `POST_NOTIFICATIONS`, `VIBRATE`,
  `FOREGROUND_SERVICE_MEDIA_PLAYBACK`. No new permission.

### Considered alternative: night screen (Child Monitor-style)

Keeping the display on all night (`keepScreenOn`) with a full-background response is the original
Child Monitor mechanism. With the live-screen path in place it is no longer a separate idea: the
same large surface, same detector, and same measured colours apply — the remaining extra is only
"screen stays on". It stays a **separate opt-in**, pending a product decision, with:

- Costs: display on all night (battery, heat, OLED burn-in on static areas); foreground and
  unlocked only, so it cannot replace the off-screen path.
- Accessibility: only detector states drive the colour (no frame-by-frame jumping, no animation),
  nearly black rest colour and a dim warm alarm colour instead of white, text label stays visible,
  `reduce motion` changes nothing. The settings description says honestly that it keeps the screen
  on all night.
- Abort criteria before building: alarm visible ≤ 2 s after the detector fires; no state change
  above 3/s; screen stays on all night without crash or overheating; wake effect only from a small
  opt-in field trial, not derived from the measurement series.
- Provenance: behaviour described here for comparison only; no code was taken from Child Monitor.
  Both projects are GPL-3.0; if code or constants are ever adopted, GPLv3 section 5a applies (keep
  the copyright notice, state the change).
- If accepted it gets its own issue/card; the switch is separate from the alert switch and can be
  turned off quickly.

### Accessibility requirements (Jonas; WCAG 2.2 AA)

Criteria from Jonas's review (German originals; English labels, criteria unchanged). The UI PR is
checked against these with screenshot and measured contrast evidence.

1. **Not colour alone** (1.4.1): every loud state carries a text label (plain language: "Quiet" /
   "Loud" / "Very loud") and/or a shape/symbol. Waveform height alone is not enough.
2. **Contrast** (1.4.3 / 1.4.11): indicator text ≥ 4.5:1, state surface ≥ 3:1 against the
   background. No red/green pair without a label (deuteranopia) — the label carries the meaning.
3. **No flashing** (2.3.1): no blinking/pulsing state surfaces above 3 Hz; calm colour/label
   change instead of a pulse. Measured for the live screen: max ΔL 0.092 (dark) / 0.066 (light),
   below the 0.10 flash threshold.
4. **Reduce motion**: with animations disabled (Android animation scale 0 / "Remove animations",
   Compose `LocalMotionDurationScale`) the state stays statically readable. No state may be
   conveyed by animation alone.
5. **Screen reader**: notification text names the state in words ("Loud sound detected"), not
   icon-only; channel name and texts from string resources; no repeated accessibility
   announcements — state lives in the notification.
6. **Vibration** opt-in as decided, but kept: deaf/hard-of-hearing parents need the visual/haptic
   channel; respect system settings.
7. **Controls** (pause/mute alert) ≥ 48 dp touch targets, keyboard/switch access, visible focus.
8. **No full-screen intent / no wake** is also the accessible choice: no focus theft at night.
9. **Live screen has no hidden colour-only channel**: the colour ramp is always paired with the
   text label and waveform; the label thresholds (0.30 / 0.20) are the hysteresis, not the colour.

## Devices & threshold (Mira; provisional values)

Values must not be guessed. Both detectors' start values are **provisional**; the live path ships
with defaults calibrated only once real recordings exist, and the off-screen channels stay unarmed
until then.

Why measurement is required: `AudioIo.kt` opens `MediaRecorder.AudioSource.MIC` without
`NoiseSuppressor`/`AutomaticGainControl` calls, and the stream is G.711 µ-law at 8 kHz. Mic gain
and vendor DSP differ per device, so dBFS values are **not transferable between devices**.

Measurement plan:

- Measurement point: the **received, decoded PCM** (what the app actually hears), not the raw
  signal on the child device.
- Live path: calibrate the background-follow threshold (3 dB), the delta that triggers (start
  4 dB), attack/release (80 ms / 1.2 s) against whimpers at 1 m and 3 m, crying, night quiet with
  breathing and rustling; check two whimpers 30 s apart and the field acceptance above.
- Off-screen path: p50/p95/p99 of frame-RMS dBFS, sustain duration, time to trigger; targets
  ≥ 95 % detection at 2 s sustain and ≤ 1 false alarm per night.
- Privacy: unit-test fixtures are synthetic (noise/sine bursts at defined dBFS); measurements
  yield only aggregated statistics, no audio and no level logs.
- Labels and documentation must not claim health or prevention benefits: as the README and user
  guide put it, Open Babyphone is "not a medical or safety-certified device and is not a
  replacement for responsible supervision".

| Level | Provisional frame-RMS threshold (dBFS) | Label |
|---|---|---|
| Quiet | < placeholder | Quiet |
| Loud | ≥ placeholder (start value, provisional) | Loud / "Loud sound" |
| Very loud | ≥ placeholder | Very loud |

**Open blocker:** which device (model + Android version) is available as the child device for the
calibration? Without hardware this section stays a placeholder and the off-screen channels stay off.

## Consequences

- Positive: the visible cue gets the fast-rise / slow-fade behaviour the product needs; the
  relative-to-room level avoids the self-masking of the session-maximum normalisation; the live
  path needs no new permission, no lock-screen dependency and publishes the envelope through
  `ListenServiceRepository` instead of extending the 4 Hz waveform snapshot; contrast and flash
  limits are measured, not assumed; the optional off-screen path reuses the same frame-level
  helper and stays opt-in.
- Negative: calibration of the live thresholds needs a real child device; a permanently noisy room
  stays bright (fail-loud, documented); the off-screen alert remains best-effort (DND, notification
  settings, no wake).
- Risk: two detectors with different semantics — live (relative to room background, no state
  machine) and off-screen (absolute dBFS, 2 s / 30 s). They must not share a threshold or a
  hysteresis; PR #344 (off-screen detector) and PR #345 (service wiring) stay as the optional
  path, not as the prerequisite for the live screen.
- Rollback: live screen changes are local to `ListenScreen.kt`, `LiveCueColors.kt`,
  `LiveLoudEnvelope.kt`, `Theme.kt`, `ListenService.kt`, `ListenServiceRepository` and the
  ViewModel; the optional off-screen alert is one settings switch plus notification channels;
  disabling both restores today's behaviour.

## Follow-up work

- Live screen (owner Jonas, measurement Mira): card `t_981e697a` — implemented in PR #346
  (https://github.com/digitalesIch/open-babyphone/pull/346); the field acceptance check above and
  real-device calibration remain open.
- Night screen (optional, pending product decision): card `t_d9b65278`.
- Off-screen alert (optional, on hold as the second priority): card `t_a1a46267`;
  PRs https://github.com/digitalesIch/open-babyphone/pull/344 (detector) and
  https://github.com/digitalesIch/open-babyphone/pull/345 (service).

Fork issues from the earlier draft, still open but re-scoped to the optional off-screen path:
#1 detector https://github.com/diegokhorinis/open-babyphone/issues/1, #2 service
https://github.com/diegokhorinis/open-babyphone/issues/2, #3 measurement series
https://github.com/diegokhorinis/open-babyphone/issues/3, #4 accessibility verification
https://github.com/diegokhorinis/open-babyphone/issues/4, #5 user guide
https://github.com/diegokhorinis/open-babyphone/issues/5.
