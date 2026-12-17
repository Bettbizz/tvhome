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

---

# Round 2: Orbit home and paused player (2026-12-16)

## What was done
- **Orbit** (concept A, improved) is now a single file: `docs/designs/orbit.html`. It has:
  - a dial with a centre gear that turns with the dial; the gear opens a Settings view (Home style, Trending strip, Launcher updates; demo only);
  - an **Apps** grid with the focused app on the left (matches the Orbit theme);
  - a **trending feature**: one large dimmed banner that cycles titles every 6 s, bleeding off the bottom-left edge and stopping at the outer ring;
  - a **picture-in-picture** rectangle at top-left (press `H` to show or hide it, which stands in for pressing Home while a video plays).
- **Paused player options**: `docs/designs/player-options.html` (also published as an artifact: https://claude.ai/artifact/TJxF26dhez7WTJJ7WEx5WK). Five visuals:
  1. Timeline Orbit: the ring is the progress arc, the gear is play/pause (recommended for movies and series).
  2. Scene Ribbon: a frozen frame with a thumbnail ribbon.
  3. Glass Pause: a frosted card with the title, time and controls.
  4. Time-shift Live: a red rewind ring with "behind live".
  5. Timeline Orbit, live: option 1 adapted for live channels, with a red window.
- The live Orbit artifact (private): https://claude.ai/artifact/NoEvQsDcbcGUm3ULbBHzod

## Where it lives
- `docs/designs/orbit.html`: the Orbit concept, one file, no build step.
- `docs/designs/player-options.html`: the five paused-player visuals, one file.
- `docs/designs/launcher-concepts.html`: round 1 (A to D), unchanged.
- Branch: `design-handover`. Not merged into `main`.

## What is untested
- Nothing here runs on the TV. All of it is web mock-ups.
- Orbit's PiP does not work the way the mock shows on Android unless the streaming app supports picture-in-picture. The launcher can't force it. This needs a check with Bizzflix (and other apps) on the Vitron.
- Trending banner images are colour gradients with placeholder titles. Real posters come from the existing trending feed.
- Gear, Settings, Apps and the trending cycle are demo behaviour. Nothing is saved.
- Option 5's ring is a rough "behind live" window, not tied to a real buffer.
- Not checked at TV size or with a real remote. The layout was tuned on a desktop-sized preview.

## What's next
1. Pick the paused player: the recommended option is 1 for movies and series, and 5 for live (or 4, if you want a separate look for live).
2. Check whether Bizzflix and the other streaming apps support picture-in-picture on the Vitron. The PiP idea depends on it.
3. Map Orbit onto `MainActivity.kt` as a new `homeStyle` value (`orbit`), next to `aurora`, `glow` and `classic`. Add it to `nextHomeStyle()` and `homeStyleMenuLabel()`.
4. Replace the placeholder content with live data: trending from the existing feed, Continue from MovieBox history, and live channels.
5. Test with the TV remote on the Vitron before it ships through the Update button.

## Notes for the next agent
- Orbit's dial, apps grid, settings and trending cycle are all in one HTML file. Keep the same single-file pattern for future rounds.
- Settings in the concept is a separate view. The real launcher keeps settings in the existing overlay panel. The gear is a visual cue only; it doesn't have to be the way in on the TV.
- The Home style setting cycles Aurora → Glow → Classic today. Add Orbit to that cycle.
- Real backdrops come from the trending feed already used by `updateGlowHero()` in `MainActivity.kt`.
- Genre isn't in the trending feed. The concepts show "Movie" or "Series" only.

---

# Round 3: paused player, second set of five (2026-12-16)

The first five paused-player options were judged too plain. This round replaces them with bolder ones.

## What was done
- `docs/designs/player-options-2.html`: five new options, numbered 6 to 10 so they don't clash with the first round. Also published as an artifact: https://claude.ai/artifact/TaJjG4KjT5bnhGGJuRUEVp
  - **6 · Projector Beam**: the paused frame is projected onto a screen with a warm beam from the top-left and drifting dust. Enter resumes.
  - **7 · Iris Shutter**: the paused frame sits behind a closing iris. The aperture tracks progress.
  - **8 · Chapter Vinyl**: the title is a spinning-disc label with grooves and a chapter list. Suits series.
  - **9 · Constellation Scrub**: each scene is a star. The current one glows, and the dotted line shows what's left.
  - **10 · Monolith Numeral**: a giant elapsed time over a blurred frame, with a single hairline for progress. The most editorial option.
- Round 1 options (1 to 5) are still in `docs/designs/player-options.html`. They stay for comparison.

## Where it lives
- `docs/designs/player-options-2.html`: round 3, one file.
- `docs/designs/player-options.html`: round 2, one file.
- `docs/designs/orbit.html`: the Orbit concept.
- Branch: `design-handover`. Not merged into `main`.

## What is untested
- Web mock-ups only. Nothing runs on the TV.
- Option 7's aperture is drawn with a single hexagon mask. An Android version would need a real shutter animation.
- Option 9 has hand-placed stars. A real version would place stars from the scene or chapter list.
- Option 10 needs the numeral to scale for hours (e.g. "1:12:40" versus "12:40"). Check on the TV.
- Not checked at TV size.

## What's next
1. Pick one paused player. If nothing from round 3 fits, go back to round 2, option 1 (Timeline Orbit).
2. Check whether Bizzflix and the other streaming apps support picture-in-picture on the Vitron. The PiP idea depends on it.
3. Map the chosen player onto the Orbit home in `MainActivity.kt`, as a new `homeStyle` value (`orbit`) next to `aurora`, `glow` and `classic`.
4. Test with the TV remote on the Vitron before it ships through the Update button.

---

# Round 4: paused player with movie info (2026-12-16)

Requested: one paused-player design that shows movie information in a unique, premium way.

## What was done
- `docs/designs/player-dossier.html`: the **Dossier** design. Also published (private): https://claude.ai/artifact/DA1kLshTwXgUzDcSkigNDf
  - Left side: kicker with the paused time, the title in large Unbounded, year, runtime and rating, genre chips, a two-line synopsis, director, a row of cast monograms (the lead in amber), and an act timeline with the playhead.
  - Right side: the paused frame mounted like a film print, with sprocket edges, a "PAUSED" stamp and a scene caption.
- All movie details are placeholders: the title, director, cast initials and synopsis are invented.

## Where it lives
- `docs/designs/player-dossier.html`: one file.
- Branch: `design-handover`. Not merged into `main`.

## What is untested
- Web mock-up only. Nothing runs on the TV.
- The metadata has to come from a real source. The trending feed doesn't include runtime, cast or synopsis, so the launcher would need a metadata lookup for each title. Check the source and its licence before building that in.
- The sprocket edges and the stamp are decorative. Check legibility on a TV at distance.
- Not checked at TV size.

## What's next
1. Decide whether Dossier replaces the earlier candidates or is kept as the movie variant beside a simpler live player.
2. Confirm where the movie metadata will come from before building it into the launcher.
3. Check whether Bizzflix and the other streaming apps support picture-in-picture on the Vitron. The PiP idea depends on it.

---

# Round 5: Dossier refined, and a live version (2026-12-16)

## What was done
- `docs/designs/player-dossier.html` now has two frames, both in the same layout:
  - **Movie or series, refined:** less on screen. The left side has a kicker, title, one facts line (year, runtime, genre), a two-line synopsis, three cast monograms with the director, a progress line and the time. The right side has the still with a quiet film edge and a scene caption. The genre chips, act labels, PAUSED stamp and cast list from round 4 are gone.
  - **Live channel:** the same layout, with the progress line in red. It shows "Behind live −03:12" and a "Back to live" button, and the next programme in place of the cast. This is option 4 from the first set (Time-shift Live), in the Dossier layout.
- Published (private): https://claude.ai/artifact/DA1kLshTwXgUzDcSkigNDf (version 2).

## Where it lives
- `docs/designs/player-dossier.html`: one file, both frames.
- Branch: `design-handover`. Not merged into `main`.

## What is untested
- Web mock-up only. Nothing runs on the TV.
- Live data is placeholder. A real version needs the channel's current programme and its position in the live buffer. The "−03:12" figure in the mock is not tied to any real buffer.
- Movie details are still invented placeholders, and the metadata source is still undecided (see round 4).
- "Back to live" is a button in the mock. On the TV it needs focus and remote handling.
- Not checked at TV size.

## What's next
1. Confirm the refined movie layout and the live layout, or ask for another pass.
2. Decide the metadata source for runtime, cast and synopsis (see round 4).
3. Check whether the live channel source exposes a buffer or rewind window, so the "behind live" figure is real.
4. Check whether Bizzflix and the other streaming apps support picture-in-picture on the Vitron. The PiP idea depends on it.

## Round 5 addendum: stamp (2026-12-16)
- Added a rectangular, diagonal (−14°) PAUSED stamp to the right-hand still in both frames. It is amber on the movie frame and red on the live frame. Published version 3: https://claude.ai/artifact/DA1kLshTwXgUzDcSkigNDf
- Untested: whether the stamp reads clearly from a sofa and doesn't cover the scene caption on the TV.
- Stamp now sits centred on the still (version 4). Still untested on the TV.

---

# Decision: chosen designs (2026-12-16)

The owner has picked two designs to build:

1. **Orbit home**: `docs/designs/orbit.html`. The dial with the centre gear, the Apps grid, the trending feature that bleeds to the lower edge, and the picture-in-picture rectangle at top-left. Artifact: https://claude.ai/artifact/NoEvQsDcbcGUm3ULbBHzod
2. **Dossier paused player** (movie and live variants): `docs/designs/player-dossier.html`. The movie layout has the title, facts, synopsis, cast and progress on the left and the still with a centred diagonal PAUSED stamp on the right. The live variant uses the same layout with the behind-live window in red and a "Back to live" button. Artifact: https://claude.ai/artifact/DA1kLshTwXgUzDcSkigNDf

Parked, not chosen: the first paused-player set (`docs/designs/player-options.html`), the second set (`docs/designs/player-options-2.html`), and the round 1 concepts (`docs/designs/launcher-concepts.html`). They stay in the repo for reference.

## Build order for the next agent
1. Add `orbit` to the Home style cycle in `MainActivity.kt` (`nextHomeStyle()`, `homeStyleMenuLabel()`), next to `aurora`, `glow` and `classic`.
2. Port the Orbit dial, Apps grid, trending feature and PiP rectangle to Android Views. Keep settings in the existing overlay panel. The gear is a visual cue only.
3. Build the Dossier player for movies and series. Movie metadata (runtime, cast, synopsis) needs a source. The trending feed doesn't include it. Decide and check the licence first.
4. Build the live variant for channels. It needs a real live buffer or rewind window before the "behind live" figure can be shown.
5. Check whether Bizzflix and the other streaming apps support picture-in-picture on the Vitron. The PiP rectangle depends on it.
6. Test everything with the TV remote on the Vitron before shipping through the Update button.

## Open items
- Picture-in-picture support in Bizzflix and other streaming apps (see step 5).
- Metadata source for movie details.
- Live buffer or rewind window for channels.
- Everything has only been checked as web mock-ups, not at TV size.

---

# Round 6: Bizflix sidebar (2026-12-16)

Requested: make the Bizflix left sidebar more interactive and colourful, and add Animation and Kids sections.

## What was done
- `docs/designs/bizflix-sidebar.html`: a web mock-up of the sidebar and the content beside it. Also published (private): https://claude.ai/artifact/6n8d8zTi9vgegFppWz9CSk
  - Each section has its own accent colour (icon tile and focus pill). Nav sections: Home, Movies, Series, **Animation** (new), **Kids** (new), Live TV, My List.
  - A focus pill slides between items.
  - The content preview changes colour with the section, and its tiles take the section tints.
  - Right moves into the content, and Left returns to the sidebar. The sidebar shrinks to icons while the content has focus.
  - Mouse: hover focuses, click opens the section.

## Where it lives
- `docs/designs/bizflix-sidebar.html`: one file.
- Branch: `design-handover`. Not merged into `main`.

## What is untested
- Web mock-up only. Bizflix's own code is not in this repo, so this design can't be applied to the Bizflix app from here.
- Section counts and titles are placeholders.
- The colour set is one per section, kept muted. Check it reads well on the TV at distance.
- Remote focus behaviour is only a keyboard-equivalent mock.

## What's next
1. Confirm the palette and the section order.
2. Get Bizflix's source (or its developer) before any change to the real sidebar. The launcher's Orbit and Dossier work doesn't touch Bizflix.
3. Decide whether Animation and Kids are separate sections or filters inside Movies and Series.

## Round 6 revision: Netflix theme (2026-12-16)
- The first sidebar mock used a different colour per section. That was wrong for Bizflix. The owner's TV photo shows a dark, Netflix-style layout, so the sidebar was redrawn to match it.
- Now: a dark icon rail (B logo, Search, Home, Browse, Live TV, Animation, Kids, My List, Exit) with a small label under each icon. Red marks only the active item and the progress bars. The hero, Play / More Info buttons and the Continue Watching and My List rows follow the photo.
- Animation and Kids sit in the rail beside Live TV.
- Version 2 of https://claude.ai/artifact/6n8d8zTi9vgegFppWz9CSk. File: `docs/designs/bizflix-sidebar.html`.
- Untested: whether the labels stay readable on the TV at distance. Bizflix's own code is not in this repo.

---

# Round 7: Kids and Animation screen ideas (2026-12-16)

Ideas only, nothing built yet. Each keeps the Netflix layout (dark rail, hero, rows, red for the active item) and changes the personality.

## Kids
- **Storybook shelves:** rows look like bookshelves. Cards are book spines with chunky titles. Play is a big round "Read" button.
- **Bedtime mode:** after a set time the hero dims to deep indigo with a moon, and a "Wind down" row offers short episodes with a countdown ring.
- **Sticker cards:** cards have die-cut white edges and a small wiggle on focus. Focus targets are bigger than on the adult screens.
- **Character rail:** rail icons are friendly characters that wave on focus. Labels get bigger.

## Animation
- **Pencil to colour:** cards start as line art and fill with colour when focused. The red progress bar becomes a pencil underline.
- **Storyboard row:** stills sit in a storyboard grid with panel numbers and speech-bubble captions.
- **Motion hero:** the hero has foreground and background layers that shift slightly with focus, like a parallax scene.
- **Film-strip progress:** the progress bar is a strip of frames, filled left to right.

## Suggested pairing
- Kids: storybook shelves plus bedtime mode.
- Animation: pencil-to-colour reveal plus storyboard row.

## Open questions
- Which ideas to build first?
- Should Kids use the same rail icons with bigger labels, or the character rail?

## Round 7 visuals (2026-12-16)
- Visuals for the Kids and Animation ideas: `docs/designs/kids-animation-ideas.html`. Published (private): https://claude.ai/artifact/6yoP5t7Tug8mrjdAgXGXEo
- Four frames, all in the Netflix layout: Kids storybook shelves, Kids bedtime variant, Animation pencil-to-colour, and Animation storyboard row.
- Untested: the storybook and bedtime frames need checking for legibility at TV distance. The rounded font is "Baloo 2" from Google Fonts.

## Round 7 revision: shelf and sketchbook (2026-12-16)
- Kids shelf rebuilt as a wooden shelf: a dark wood back panel, a lit top edge, a shadowed plank, and spines of different heights and widths with coloured bands and emblems. The focused book slides forward with a red ribbon, and a short stack sits at the end.
- Animation rebuilt as a sketchbook: paper sheets pinned to a board. Each starts as pencil line art. The focused sheet is coloured in with a wipe, and a flip-book strip shows the position in the sequence.
- Storyboard row kept as the third Animation option.
- File: `docs/designs/kids-animation-ideas.html`. Published (version 2, private): https://claude.ai/artifact/6yoP5t7Tug8mrjdAgXGXEo
- Untested: how legible the spine titles are at TV distance, and whether the pinned-sheet colour wipe is smooth enough on the Vitron.

## Round 8: new Kids and Animation directions (2026-12-16)
- The wooden shelf and the sketchbook were judged not visually appealing or not unique. Two new directions:
  - **Kids · Balloon row:** each title is a balloon tied to a string over a "story garden" ground. The focused balloon rises and glows.
  - **Animation · Zoetrope:** cards become frames on a spinning drum behind a dark slit mask. Only the focused frame faces the viewer.
- Also listed in brief, not drawn: Kids crayon tray and stacking blocks; Animation lightbox and multiplane.
- File: `docs/designs/kids-animation-ideas-2.html`. Published (private): https://claude.ai/artifact/3vkwYFxYfASrz9pDs3MdVd
- Untested: the zoetrope's 3D positioning in the TV browser (CSS 3D is heavier than flat layouts). The balloon strings are decorative.

## Round 9: Kids TV row and type-led Animation (2026-12-16)
- **Kids · Telly row:** keeps the round 2 idea (titles lift when focused, Read button) but swaps the balloons for little TV sets on a stand. The focused set rises, its screen warms and its antennas wiggle, so it still reads as TV.
- **Animation · Squash and stretch:** starts from the typeface. The title is set in Anybody (variable width and weight, Google Fonts), with each letter squashing or stretching and bobbing, ghost outlines as a motion trail, and a row of title words beneath. Not used before in any round.
- File: `docs/designs/kids-tv-and-type-animation.html`. Published (private): https://claude.ai/artifact/5k34541dtTpLraLojCCnfo
- Untested: whether Anybody's width axis renders on the Vitron browser (the squash and stretch depends on it), and whether the antenna and screen glow read well at distance.

## Round 10: practical Kids and Animation screens (2026-12-16)
- Both screens now follow one structure: a backdrop (gradient stand-in for the trending still), a title block with a type line and runtime or episode info, Play / More, and two rows.
  - **Kids:** series info (3 seasons, 24 min, ages 4–7), the Telly row of TV sets with the focused one switched on, and a Quick reads row.
  - **Animation:** movie info (1 h 32 min, 7+), Continue watching with progress bars, and Animated originals. The squash-and-stretch title (Anybody) sits on the backdrop.
- File: `docs/designs/kids-animation-v2.html`. Published (private): https://claude.ai/artifact/WUfgcRLVaCeYimPTat4fgY
- Untested: the two-row fit on a real TV (the rows are sized to the 16:9 frame and may need tuning), backdrops are placeholders, and the Anybody title on the Vitron.

## Round 10: Kids and Animation v3 (2026-12-16)
- Both screens now share one structure: a backdrop of key-art shapes behind the text, movie or series information (match or age, year, type, runtime, rating), the title, a synopsis, credits, practical buttons, and two rows.
- **Kids:** the telly row from round 9 is kept. It sits below a "Continue reading" row with progress bars.
- **Animation:** the title is set in Anybody. Actions are Play, Resume with the saved time, and add to list. Rows are "Continue watching" and "New animation this month".
- File: `docs/designs/kids-and-animation-v3.html`. Published (private): https://claude.ai/artifact/JvUGnBQ5Kq77AenuG2wq2i
- Untested: whether the backdrops read well once real key art replaces the shapes, and whether the two rows fit at TV size without crowding the telly sets. All titles, names and ratings are placeholders.

## Round 11: Kids bedtime screen v4 (2026-12-16)
- The bedtime screen now has the same structure as the other Kids and Animation screens: a night backdrop with a moon and stars, story information (age, length, rating), the title, a synopsis, credits, a wind-down timer ring with the lights-out time, and two rows (short stories with progress, and lullabies).
- File: `docs/designs/kids-bedtime-v4.html`. Published (private): https://claude.ai/artifact/1LsStvwcToeLJ8dsBnhy2q
- Untested: whether the timer ring and the two rows fit at TV size, and whether the dim night palette reads well on the Vitron. Titles and credits are placeholders.
- Bedtime screen (version 2): the movie-style details are gone. The rating badge is removed, the meta line now reads "Ages 4–7 · Read aloud · 5 min story", and the credits line is "Narrated by Ama Lind". The bedtime screen holds stories and lullabies only, with no movie or series titles.

---

# Round 12: Kids screen decision (2026-12-16)

## Decision
- The **Kids screen** is the bedtime variant from the earlier Kids and Animation excerpt, without the storybook shelf. The shelf idea is dropped.
- File: `docs/designs/kids-bedtime-v4.html` (story-only, version 2). Published (private): https://claude.ai/artifact/1LsStvwcToeLJ8dsBnhy2q
- It has a night backdrop with a moon and stars, story facts (age, length, "Read aloud"), the title, a synopsis, a narrator credit, a timer ring with the lights-out time, a "Read" button, and two rows: short stories and lullabies.

## Open items
- No daytime Kids screen exists yet. The only daytime idea was the shelf, now dropped. A new daytime idea is needed if one is wanted.
- The caption in `kids-bedtime-v4.html` still says "rating" and "credits". The on-screen content is correct, so this is only a caption fix.
- Untested: the timer ring and the two rows at TV size, and the night palette on the Vitron. Titles and names are placeholders.

---

# Round 13: 24/7 screen ideas (2026-12-16)

## What was asked
Five ideas for the 24/7 screen. Each idea has three switchers: **Pluto 24/7**, **Live TV**, and **Sports** (live matches, each with its own stream options). Each idea has a screen for each switcher.

## The five ideas
1. **Broadcast Wall**: a 3-column grid of live tiles. Good for scanning and for sports, where every match sits on one screen.
2. **Guide Timeline**: a TV guide with channel or match rows, time blocks, and a red now-line.
3. **Hero Preview**: a large preview with stream chips on the left, and a list on the right. Selecting an item updates the preview.
4. **Card Deck**: a fanned deck with the focused card in front. Playful, suits kids too.
5. **Multiview**: four panes at once. Best for sports, with four matches side by side.

## Where it lives
- File: `docs/designs/screen-24-7-ideas.html` (single page, no build step).
- Published (private): https://claude.ai/artifact/K2anY3Jk1AiZbtduqqSGGs (version 1).

## Checked
- Loaded headless: five screens render, switchers respond, and there are no script errors.
- The only failed request was Google Fonts, which the sandbox blocks. The page falls back to the system font there.

## Untested
- Layouts at TV size on the Vitron (text sizes are set in container units, so they should scale, but this has not been seen on the TV).
- Stream choices for sports are placeholders. Real stream sources are not part of this design, and any source must be licensed.
- The Hero and Deck layouts were not checked for overlap at phone width.

## Next
- Pick one or two layouts for each switcher.
- Decide how the sports streams are chosen (the design shows them as chips; the data source is still open).

---

# Round 14: Sports screen v2 (2026-12-17)

## Why
The Sports list on the TV shows one match per full-width bar. Team names are small and centred, and only four matches fit on screen. There are no crests, no kick-off times and no live scores.

## What changed
- Featured live match at the top left: crests, score, minute, and stream chips (HD English, Spanish, Highlights).
- "Starting soon" list at the top right: kick-off time, time to go, teams, league, and crests.
- Grid of eight match cards below: league and status (live minute, HT, kick-off time or FT), two teams with crests and scores, and a gold outline for the focused card.
- League filter chips across the top (Live now, Today, then the leagues).
- Top bar keeps the 24/7, Live TV and Sports switchers.

## Where it lives
- File: `docs/designs/sports-screen-v2.html`
- Published (private): https://claude.ai/artifact/7sC64wDf7CDYbXXNxsfW97 (version 1)

## Untested
- Crests are placeholder monograms. Real club logos need a licensed sports data feed. The sandbox cannot fetch logos.
- Fixtures and scores are sample data. The team names come from the TV photo. The scores are invented.
- Not yet checked at TV size on the Vitron, or with the TV remote's focus movement.
- Live scores, kick-off times and stream lists need a data source. Stream sources must be licensed.

## Next
- Decide the sports data source for fixtures, live scores and crests.
- Build the card focus order for the remote (left/right moves across cards, up/down moves between rows).
