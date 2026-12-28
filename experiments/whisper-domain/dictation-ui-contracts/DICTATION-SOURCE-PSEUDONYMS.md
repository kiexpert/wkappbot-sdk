# Anonymous source labels and optional spatial annotation

Source audit: official SDK main `848b61fcebe9d184d70b1b2404447ea577383f77`
(#1271). This is a future presentation contract, not a released source
separation or localization feature.

## Current production evidence

- The only current production `DictationLiveRows.Row` creators are
  `OwnerOfflineDictation.liveSnapshot` and the explicit preview in
  `PrivateDictationTimeline`. Both supply null stream IDs. The owner capture
  comments explicitly describe one unclassified stream.
- `DictationLiveRows.project` can project independent genuine producer IDs,
  and existing synthetic tests exercise two keys with independent updates.
  No production provider currently emits those independent keys.
- `AndroidDictationPcmSource` can negotiate verified stereo; the existing
  `StereoCaptureContract` feeds the single ASR path. Stereo configuration is
  not a speaker count, independent track ID, location or direction.
- `DictationAcousticEvidence` describes amplitude cells, explicitly not
  source range/direction/coordinates. `DictationOrientationSample` provides
  screen-relative rotation, not geographic heading, translation or a direction
  to a person. No corroborated bearing-to-source association is present.
- `PrivateDictationArchive.Entry` has no speaker field. Existing history must
  not be retroactively relabeled by guessing.

Therefore the present unknown mono/mixed source and existing historical rows
remain **익명**. Giving each endpoint a new name, assigning positions from
amplitude or phone rotation, or treating each channel as a speaker would
fabricate multiple sources. Do not add an unused name allocator to product
just to make names appear.

## Future live pseudonym allocator

When a real multi-source provider proves its genuine, nonblank, independent
track IDs, allocate anonymous display aliases in a route/capture-local table:

- Example sequence: 별빛, 달빛, 새벽, 물결, 은하, 노을. Names are arbitrary
  playful pseudonyms, not names of humans or voiceprints. Allocate in stable
  producer creation order, with numeric suffixes for later entries if needed;
  never reuse a label within the authorized capture for another track.
- Key by the genuine opaque track ID **within the current capture and route**,
  not by the text, audio amplitude, a face, a guessed position, or a hash of
  personal data. The display table resolves collisions by reserving unique
  labels; do not expose raw IDs. A duplicate update uses the same alias.
- Null, blank, invalid, unverified, mixed or ambiguous source evidence stays
  anonymous. A missing live row is not evidence that a new speaker arrived.
  A track replacement that is not demonstrably the same source cannot inherit
  the previous alias. Clear all aliases on capture/route revocation, service
  replacement, Stop, or new session. Do not use them to identify anyone in a
  later session. No persistence, archive, IME labels, network, telemetry, or
  biometric enrollment changes in this presentation feature.
- A genuine spatial estimate may later add an independent optional short
  annotation, e.g. 별빛 (3시), only while a proven stable source association,
  calibrated reference frame, and sufficiently corroborated current bearing
  all remain valid. Moving source/phone, reflection, overlap, stale estimate,
  contradictory direction or ambiguous association removes the annotation,
  not the alias. Do not infer a person's distance/identity from the estimate.
- Keep one compact row per actual stream, stable row key and horizontal text
  scrolling. A source-local alias does not change recognized text, evidence,
  row count, archive contents, or microphone/Stop visibility.

## Clock-face position annotation (optional future presentation)

Use an explicitly calibrated, session-relative screen/listener-facing reference:
front is 0시, right is 3시, rear is 6시, left is 9시. Clockwise positive
bearing is partitioned into 12 sectors of 30° each, centered on 0°, 30°,
60° … 330°. This is a relative direction annotation, not a geographic
position, distance, person identity or source count. The phone's orientation
alone does not establish the bearing. The clock label is separate from the
track's anonymous alias: 별빛 (3시) may later become 별빛 (4시), not a new
speaker. Two independently proven tracks can share the same clock sector.

For a measured and corroborated bearing **b**, normalize it into [0°, 360°).
The nominal sector is floor(((b + 15°) mod 360°) / 30°), yielding 0–11.
This mathematical mapping is presentation only. Never derive b from a mono
amplitude, channel count, waveform texture, guessed face or phone quaternion.
If the position source is unknown/mono/unverified, show no clock label.

Require the verified source association and uncertainty interval to lie
strictly inside the proposed sector; an interval that crosses a 15° boundary
abstains. Circular intervals wrap correctly around 0°. An existing stable
label must not flap near a boundary: require corroborated confidence and a
validated angular margin/temporal support inside the new sector before
switching. When an estimate becomes stale, ambiguous or outside its valid
support, remove the clock label rather than hold a misleading old direction.
The alias remains stable. No hardcoded production confidence, margin or
duration until held-out evidence supports tuning.

Synthetic geometry examples (not acoustic localization results):

| Bearing / uncertainty | Nominal sector | Display decision |
| --- | --- | --- |
| 359° ± 2°, verified | 0시 | Interval wraps through 0°, still inside front sector |
| 0° ± 2°, verified | 0시 | Same sector as 359° |
| 14° ± 3° | 0시 | Abstain: interval crosses 15° boundary |
| 15° exact | 1시 by nominal formula | Abstain at sector boundary |
| 90° ± 2°, verified | 3시 | Right |
| 180° ± 2°, verified | 6시 | Rear |
| 270° ± 2°, verified | 9시 | Left |
| Existing 0시; 16° ± 2° | 1시 nominal | No switch: boundary uncertain |
| Existing 0시; 33° ± 2°, validated stable support | 1시 | Switch only if actual margin/temporal support passes |
| Unknown mono or no source association | n/a | Anonymous alias/익명, no direction |

## Stable source colors

All dictation glyphs use the same readable, high-contrast foreground for the
current theme, independent of source. Only a genuine track with an allocated
anonymous alias receives a source-specific **shadow** color.
Use the alias's stable first-allocation ordinal, starting at zero, and cycle
red → orange → yellow → green → blue → indigo → violet (ordinal mod 7).
The eighth genuine track repeats red; aliases stay unique. Apply the hue only to a subtle
text shadow with slight blur; do not change foreground glyph color or use a
colored row background. Choose the blur internally by actual theme and font
size, not an extra user control, and tune it with real visual evidence.
Never use a colored background, oversized glow, or blur that obscures Hangul,
punctuation, adjacent memo rows, or the original text. Reordering rows,
temporary absence, moving clock bearing or simultaneous speech does not
rerank or recolor existing tracks. A new authorized capture/route resets the
table exactly as for aliases. Never use hue as evidence of identity or location.

Use a neutral gray shadow for anonymous/unclassified text and an actually
established noise class, with the same readable foreground as other text. A low-confidence advisory noise hint is not a confirmed noise
class: it retains its original text and explicit uncertainty marker. Use the
existing error/status colors for actual warnings and loss, not source colors.
Labels and text remain the primary accessible distinction; never require
color perception. Tentative/confirmed status must likewise remain textual or
accessible, not color-only. No separate noise row without actual production
classification. Do not infer one from a gray row.

Candidate shadow palettes for synthetic white and dark reference surfaces:

| Ordinal hue | Light on #FFFFFF | Dark on #121212 |
| --- | --- | --- |
| Red | #A31515 | #FF8A80 |
| Orange | #994D00 | #FFB86B |
| Yellow | #756000 | #FFE066 |
| Green | #216B37 | #83D69B |
| Blue | #1558B0 | #80B8FF |
| Indigo | #43409C | #A9A4FF |
| Violet | #793C90 | #E4A3FF |
| Anonymous / noise gray | #555555 | #BDBDBD |

These are proposed shadow reference values, not foreground colors or a
shipped theme. Use one shared high-contrast theme glyph foreground and
validate its contrast **without** any shadow against the actual
light/dark/dynamic or translucent surface (normal text at least 4.5:1);
use the same readable on-surface fallback for all sources if necessary.
A colored, slightly blurred shadow is an optional decorative accent only:
disable or adjust its blur, opacity or hue if it reduces readability. A missing shadow cannot
change semantics. Maintain memo density and existing accessibility semantics.
Test eight or more distinct tracks, repeated hue with unique labels, stable
color through reordering/bearing changes, unknown/noise gray, actual theme
contrast, and color-vision-independent labels. In a disposable actual Android
fixture compare light/dark/dynamic theme and large font scales, Korean/Latin
glyphs and punctuation, narrow viewport and adjacent compact rows, shadow
on/off, focus/accessibility and readable contrast, with no colored background
or extra row height. Approve the accent only if those visual tests show an
improvement over the already legible foreground.

Current product does not yet have a genuine source-color table. Timeline
confirmed text uses normal theme text colors; tentative/acoustic and the
advisory noise summary use `onSurfaceVariant`, which is theme-dependent,
not guaranteed literal gray. Uncertainty markers use `tertiary`; these are
not confirmed noise classes. No change to released colors is part of this spec.

## Acceptance before implementing the product change

1. A real multi-source provider test demonstrates genuine independently
   updateable track IDs; current mono and unclassified controls produce no
   aliases or spatial claims.
2. Two simultaneous tracks get distinct aliases; updates and temporary row
   absence preserve the correct alias; many tracks do not collide or impose a
   new audio/source cap. No duplicate-name reuse inside the active scope.
3. Null/blank/ambiguous IDs, stale route, source replacement, Stop and new
   capture tests verify no false or cross-session identity.
4. Direction requires separately measured bearing plus track association;
   moving/reflecting/uncertain cases abstain, unknown mono never gets direction.
5. Actual Android fixture verifies stable row names/height and no added rows
   or scroll churn; confirmed text, archive and IME eligibility remain exact.

Research experiments and synthetic projection tests are not proof of a
production multi-source or position-estimation provider.
