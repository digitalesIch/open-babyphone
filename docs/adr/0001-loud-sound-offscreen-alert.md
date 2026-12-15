# ADR 0001: Off-screen loud-sound alert on the parent device

- **Status:** Proposed
- **Date:** 2026-12-15
- **Issue:** https://github.com/digitalesIch/open-babyphone/issues/128 (Explore visual loud-sound indicators and lock-screen/off-screen parent alerts)
- **Deciders:** Klara (tech lead, service/notification), Mira (detector), Jonas (accessibility), Peter (scope)

## Context

Open Babyphone already shows loud sound in the parent listen screen: `AudioSignalState.LoudSound`
in `ListenScreen.kt` is driven by `rollingLoudness()` over `VolumeHistory` / `VolumeStatistics`
with a threshold of `0.56`, and a screenshot baseline `listenLoudDark` exists.

What is missing is the case the feature is actually for: the parent device is locked or the screen
is off. In `ListenService.kt` the high-importance alert channel
(`connection_lost_alert_channel`, with vibration pattern) is posted only for connection trouble
(`ListenAlert.ConnectionLost`, `Interrupted`, `Stopped`, guarded by `lossAlertSent`) — never for
loud audio. Loud sound never reaches a notification, the lock screen, or vibration.

Upstream Child Monitor solves the problem differently (reviewed in `enguerrand/child-monitor`,
`master`): its listen layout sets `android:keepScreenOn="true"` (`activity_listen.xml`), so the
display never turns off while the listen screen is open, and `VolumeView.kt` repaints the whole
background on every draw from the normalised value of the last frame — at the 0.3 floor dark blue
`rgb(0,0,85)`, above 0.5 brightening toward white. Loud sound therefore makes the entire screen
flash frame by frame. That works only while the app is in the foreground, the device is unlocked
and on power, and the per-frame colour jump can exceed 3 Hz (WCAG 2.3.1). Our in-app state is the
calmer equivalent (background mix up to 0.34 plus a "Loud sound" label). The regression versus
Child Monitor is the off-screen path, not the colour.

Two properties of the existing UI signal make it unsuitable for an alert, per Mira's review:

1. `rollingLoudness()` averages 48 frames of 20 ms (~0.96 s) with a 0.65 mean / 0.35 peak mix.
   That is shorter than any sensible sustain window.
2. The 0.56 threshold is **relative**: `VolumeStatistics` normalises every frame against
   `maxVolume`, which decays by 0.9999 per frame (half-life ~139 s) with a floor of 0.25. "Loud"
   therefore means ">= ~75 % of the RMS amplitude of the loudest frame of the last ~2–3 minutes".
   After a very loud event a softer cry can fall below the threshold (self-masking), and in a very
   quiet room a level just above the floor can read as loud (false alarm). For an overnight alarm
   on a locked device both are worse than for a visual indicator.

Constraints (from `AGENTS.md` and project policy): local-only, no cloud/accounts/analytics, English
strings in resources, `minSdk 30`, `targetSdk 34`, must not rely on device-specific lock-screen
behaviour, must preserve overnight battery life, must stay accessible for colour-blind users and
users sensitive to motion/flashing. Emulator runs are not evidence for notifications, foreground
services, OEM power or lock-screen behaviour; those are checked on real devices.

## Decision

Add an **opt-in, default-off** off-screen alert for sustained loud sound on the parent device.
Until the threshold has been measured on real devices (see "Devices & threshold"), the feature is
shipped but the alert channel is not armed for anyone.

### Considered alternative: night screen (Child Monitor-style)

Child Monitor's actual mechanism is not an off-screen alert: it keeps the display on
(`android:keepScreenOn="true"`) and repaints the full background from each decoded frame, dark blue
at rest and bright toward white above the threshold. It gives the strongest visual wake effect, so
it is recorded here as an **optional addition** to the notification, pending a product decision:

- Costs: the display stays on all night (battery, heat, OLED burn-in on static areas); it only
  works while the app is in the foreground and the device is unlocked, so it cannot replace the
  notification path for a locked or screen-off phone.
- Accessibility: frame-by-frame colour jumps can flash above 3 Hz and violate WCAG 2.3.1. Any
  variant must reuse the detector's sustain window (2 s) and cooldown instead of per-frame changes,
  stay calm (no pulsing), respect reduce-motion, and carry a text label — never colour alone.
  Full-screen brightness in a dark room needs a dim idle colour rather than white.
- If accepted, it gets its own follow-up issue and is not part of the notification MVP; the
  opt-in stays separate from the alert switch and can be turned off quickly.

### Detector (Mira; pure Kotlin, no Android imports)

- Input: **absolute** frame level in **dBFS RMS**, computed from the received, decoded PCM
  (`AudioCodecDefines.CODEC.decode(...)` result in the `ListenService` playback loop, i.e. what the
  alert path actually hears). Concealment frames (`!realFrame`) are excluded from detection.
  The metric is independent of `VolumeStatistics` / `rollingLoudness`; the UI indicator keeps its
  existing behaviour.
- State machine: `Idle -> Loud (sustain >= 2 s) -> Alerted (emit once) -> Cooldown (30 s)`.
  Re-arming requires the level to drop below the threshold (hysteresis) after the cooldown. No
  repeated alerts per cooldown window; a second sustained loud event after re-arming alerts again.
- Hysteresis band: separate release threshold below the trigger threshold to prevent chattering at
  the boundary.
- Delivered as a pure function/class (timestamped frames in, states out) with replay tests built
  from synthetic fixtures (noise/sine bursts at defined dBFS). Unit tests must not need audio
  hardware.

### Service and notification (Klara)

- `ListenService` feeds the detector from the decoded frame path and posts on a **separate**
  notification channel "Loud sound" (distinct from `connection_lost_alert_channel`):
  `IMPORTANCE_DEFAULT`, **no default sound**, `VISIBILITY_PUBLIC` so the text shows on the lock
  screen where the user allows it, silent ongoing update while the condition holds.
- Optional vibration **per opt-in** (see accessibility: deaf/hard-of-hearing parents need the
  haptic channel). Default off. On API 26+ `setVibrate()` on the builder is ignored: the channel's
  `enableVibration` is authoritative and cannot be changed by the app once the channel exists.
  Therefore two channels are created up front — `loud_sound` (vibration off, the default) and
  `loud_sound_vibrate` (vibration on) — and the settings switch selects which one the alert is
  posted to. Neither channel is deleted or mutated after creation, and the user's system
  notification settings for the channel still override both. `setSilent(true)` is not used as the
  off-switch because it would also suppress the heads-up presentation.
- **No** `USE_FULL_SCREEN_INTENT`, **no** screen wake, **no** activity launch. Both are unreliable
  across OEM lock screens and policies (Android 14+ restricts full-screen intents to calling/alarm
  apps); not waking the screen also avoids stealing focus at night.
- The alert is cleared when the loud condition ends and when the listen session ends.
- Settings: one switch, default off, placed with the existing listen settings; strings via
  resources. The switch has a visible text label ("Alerts while the screen is off") and a
  plain-language description, announced by TalkBack/Switch Access — never an unlabelled,
  colour-only switch. The foreground notification itself stays the session indicator; the loud state is an
  additional alert notification rather than a re-purposing of the ongoing one, so silence during a
  loud event remains distinguishable from "no audio".
- Permissions already present in the manifest: `POST_NOTIFICATIONS`, `VIBRATE`,
  `FOREGROUND_SERVICE_MEDIA_PLAYBACK`. No new permission is requested for the MVP.

### Accessibility requirements (Jonas; WCAG 2.2 AA)

Carried over from Jonas's review comment (German originals; labels rendered in the project's
English strings, criteria unchanged). The UI PR is checked against these with screenshot and
contrast evidence.

1. **Not colour alone** (1.4.1): every loud state carries a text label (plain language: "Quiet" /
   "Loud" / "Very loud") and/or a shape/symbol. Waveform height alone is not a sufficient
   distinction.
2. **Contrast** (1.4.3 / 1.4.11): indicator text >= 4.5:1, state surface >= 3:1 against the
   background. No red/green pair without a label (deuteranopia) — the label carries the meaning.
3. **No flashing** (2.3.1): no blinking/pulsing state surfaces above 3 Hz; calm colour/label
   change instead of a pulse.
4. **Reduce motion**: with animations disabled (Android animation scale 0 / "Remove animations",
   Compose `LocalMotionDurationScale`) the state stays statically readable. No state may be
   conveyed by animation alone.
5. **Screen reader**: the notification text names the state in words ("Loud sound detected"), not
   icon-only; channel name and texts from string resources (i18n); no repeated accessibility
   announcements — state lives in the notification.
6. **Vibration** opt-in as decided, but kept: deaf/hard-of-hearing parents need the visual/haptic
   channel; respect system settings.
7. **Controls** (pause/mute alert) >= 48 dp touch targets, reachable by keyboard/switch access,
   visible focus.
8. **No full-screen intent / no wake** (decision above) is also the accessible choice: no focus
   theft at night.

## Devices & threshold (Mira; provisional values)

The threshold must not be guessed. Initial value is explicitly **provisional**; the feature is
opt-in and default off until the measurement series exists, so the channel is not armed for anyone.

Why measurement is required: `AudioIo.kt` opens `MediaRecorder.AudioSource.MIC` without
`NoiseSuppressor`/`AutomaticGainControl` calls, and the stream is G.711 µ-law at 8 kHz. Mic gain
and vendor DSP differ per device, so dBFS values are **not transferable between devices**. The
block needs either a per-device-class curve or a deliberately conservative start value.

Measurement plan:

- Measurement point: the **received, decoded PCM** (what the alert path sees), not the raw signal on
  the child device.
- Quantities: p50/p95/p99 of frame-RMS dBFS, sustain duration, time to trigger.
- Scenarios: night quiet with breathing/rustling, crying, screaming at 1 m and 3 m; targets
  >= 95 % detection at 2 s sustain and <= 1 false alarm per night.
- Privacy: unit-test fixtures are synthetic (noise/sine bursts at defined dBFS); the measurement
  series yields only aggregated statistics, no audio and no level logs.
- State boundaries from the series feed the UI labels ("Loud"/"Very loud"); starting values are
  provisional. Labels and documentation must not claim health or prevention benefits: as the
  README and user guide put it, Open Babyphone is "not a medical or safety-certified device and is
  not a replacement for responsible supervision".

| Level | Provisional frame-RMS threshold (dBFS) | State / label |
|---|---|---|
| Quiet | < placeholder | Quiet |
| Loud | >= placeholder (start value, provisional) | Loud / "Loud sound detected" |
| Very loud | >= placeholder | Very loud |

**Open blocker:** which device (model + Android version) is available as the child device for the
measurement series? Without hardware this section stays a placeholder and the channel stays off.

## Consequences

- Positive: closes the off-screen regression without depending on OEM lock-screen behaviour; no
  cloud, no storage (level state in memory only), trivial DSGVO surface; reuses existing
  permissions; detector is testable without hardware; UI indicator unchanged.
- Negative: the alert is best-effort — lock-screen display depends on the user's notification
  settings and DND; we do not wake the screen, so a phone lying face down or in DND may stay quiet.
  This limitation belongs in the user guide (follow-up issue).
- Risk: threshold calibration is the hard part; until the series exists the feature is off, which
  is intentional. Wrong start values would cause false-alarm fatigue or missed events.
- Rollback: the feature is a single settings switch plus the alert notification; disabling the
  switch and cancelling the notification restores today's behaviour. Removing the channels deletes
  them for existing installs, which is acceptable while the channels are unreleased.

## Follow-up issues

Filed in the fork, because issues on this repository are read-only for the working account
(`permissions.push=false`, `triage=false`). Each references this repository's #128. Re-file or
transfer them here once write access exists.

1. Detector implementation + replay tests (Mira): absolute dBFS state machine, sustain 2 s,
   30 s cooldown, re-arm below threshold; pure Kotlin —
   https://github.com/diegokhorinis/open-babyphone/issues/1
2. Service/notification wiring + settings switch (Klara): feed decoded frames, separate
   "Loud sound" channel, opt-in vibration, clear on session end —
   https://github.com/diegokhorinis/open-babyphone/issues/2
3. Measurement series "Devices & threshold" (Mira): real child device, per-device curve, fill the
   table above, derive provisional start values —
   https://github.com/diegokhorinis/open-babyphone/issues/3
4. Accessibility verification of the UI states (Jonas): labels, contrast, reduce motion,
   screenshot baseline; check against the list above —
   https://github.com/diegokhorinis/open-babyphone/issues/4
5. User-guide note on lock-screen/DND limits (docs) —
   https://github.com/diegokhorinis/open-babyphone/issues/5
