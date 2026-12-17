# Open Babyphone — App UI Redesign

This document captures the Open Design brand-based redesign of the Open Babyphone
Android app. It is a design handoff snapshot; the rendered mockups live in
`app-ui-redesign.html` (open in a browser).

## Brand palette

| Role | Token | Hex |
| --- | --- | --- |
| background (dark) | Night monitor canvas | `#080B12` |
| surface (dark) | Deep panel | `#101827` |
| foreground (dark) | Soft white text | `#F6F7FB` |
| muted (dark) | Quiet blue-grey | `#A5B2C8` |
| accent (live audio) | Live audio cyan | `#5FF2D2` |
| accent (network) | Network blue | `#5DA8FF` |
| background (light) | Soft white | `#F6F7FB` |
| foreground (light) | Deep panel | `#101827` |

## Layout tokens

- Radius: 8px (controls), 12px (mark), 28px (phone/large cards)
- Border: 1px translucent hairline
- Spacing: 2 / 4 / 8 / 12 / 16 / 24 / 32 dp

## Compose mapping

| OD concept | Compose target |
| --- | --- |
| Night canvas background | `ColorScheme.background` (dark) |
| Deep panel surface | `ColorScheme.surface` (dark) |
| Soft white text | `ColorScheme.onBackground` / `onSurface` (dark) |
| Quiet blue-grey muted | `ColorScheme.onSurfaceVariant` |
| Live audio cyan | `ColorScheme.primary` |
| Network blue | `ColorScheme.secondary` |
| Monitoring and listening state cards | `MonitorScreen`, `ListenScreen` |
| Audio history waveform | `ListenScreen` `AudioSignalIndicator` and `VolumeWaveform` |
| QR code card | `MonitorScreen` setup section |
| Paired CTA cards | `StartScreen` |

## Screens covered

1. Start — brand logo tile, tagline, two CTA cards
2. Child Setup — device name, pairing code + QR, Start Monitoring
3. Child Monitoring — monitoring state, parent count, pairing access, Stop Monitoring
4. Parent Discover — trusted child states, discovery, and advanced connection options
5. Parent Listen — verified playback state, audio history waveform, Disconnect

## Note

Android 12+ dynamic color is disabled by default so the brand palette is stable.
A future "Use system colors" setting is tracked in issue #137.

The current Compose implementation and screenshot-test references are the source
of truth when this handoff differs from shipped UI details. Primary buttons are
solid theme colors, the launcher mark uses overlapping filled phones, and the
listening screen uses a 30-second audio history waveform. The newest audio is
anchored on the right; the card surface follows the live loudness envelope
without flashing.

## Live loud-sound cue (#128)

The Listen screen indicator (`AudioSignalIndicator`, colours in `LiveCueColors.kt`)
interpolates only the large card surface in sRGB between rest and alarm; title, chip
and description sit on a solid scrim equal to the rest colour, and the waveform is
drawn on the animated surface with a luminance-hysteresis colour switch. See
`docs/adr/0001-loud-sound-offscreen-alert.md` for the detector and the measured
contrast table.

| State | Dark | Light |
| --- | --- | --- |
| rest surface | `#1A2235` | `#E8ECF2` |
| alarm surface | `#FFD27A` | `#B07817` |
| scrim (title `#F6F7FB` / `#101827`, description `#A5B2C8` / `#5A6A82`) | `#1A2235` | `#E8ECF2` |
| chip (solid, content `#080B12` / `#FFFFFF`) | `#5FF2D2` | `#006B5E` |
| waveform (accent / ink, hysteresis at L) | `#5FF2D2` / `#1E1600` (0.18 / 0.155) | `#006B5E` / `#1E1600` (0.46 / 0.50) |
| no recent audio surface (title, description, waveform) | `#141A28` (`#F6F7FB`, `#A5B2C8`, `#5FF2D2`) | `#D5DBE5` (`#101827`, `#4A596E`, `#006B5E`) |

![Live cue colour tokens](live-cue-states.png)

## Preview

![App UI redesign](app-ui-redesign-preview.svg)
