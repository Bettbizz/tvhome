# Launcher design handover

## What was done
- Four new interactive launcher concepts, in one page: `docs/designs/launcher-concepts.html`.
  Open it in any browser. Arrow keys or click move through each concept, Enter opens (demo only).
  - **A · Orbit**: a dial. The focused item sits at three o'clock and glows. Chrome: charcoal and amber, Unbounded and Manrope.
  - **B · Ledger**: a kinetic index. The focused row grows and a panel shows its details. Chrome: cool light grey and electric blue, Archivo (condensed width) and JetBrains Mono.
  - **C · Deck**: a 3D card stack. The front card lifts. Chrome: deep violet with coral, gold, mint, blue and lilac cards, Syne and DM Mono.
  - **D · Field**: an ambient field of drifting dots that takes the focused item's colour. Chrome: near-black green and mint, Instrument Sans and DM Mono.
- A live copy is published as an Artifact (private to the owner): https://claude.ai/artifact/3L3Q6E4jJETobWWwQmob3o

## Where it lives
- `docs/designs/launcher-concepts.html`: the whole page, one file, no build step. Fonts come from Google Fonts; there are no other external scripts.
- This file: `docs/design-handover.md`.
- Branch: `design-handover`. Not merged into `main`.

## What is untested
- Not run on the TV. The concepts are web mock-ups, not Android code.
- Not checked on a phone-width screen or with a real TV remote. Arrow keys are the only input path that was designed for.
- Reduced-motion and focus styles are only the basic rules in the file.
- Field (D) draws a canvas every frame. Watch CPU on the TV browser if it's ever ported.

## What's next
1. Pick one concept (or a mix) to build into the launcher.
2. Map the concept onto the existing launcher code. Most likely place: a new `homeStyle` value next to `aurora` and `glow` in `MainActivity.kt`.
3. Replace the placeholder content with live data (trending from Brody's TV, last watched from MovieBox, live channels).
4. Test with the TV remote on the Vitron before it ships through the Update button.

## Notes for the next agent
- The launcher's Home style setting cycles Aurora → Glow (new) → Classic. Add the new style there too.
- Backdrops in the concepts are solid colours. Real backdrops come from the trending feed already used by `updateGlowHero()` in `MainActivity.kt`.
- Genre isn't in the trending feed; the concepts show "Movie" or "Series" only.
