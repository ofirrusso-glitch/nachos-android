# Nachos for Android v28

Copy these files over the repository (same folders), commit, and let GitHub Actions build it. Run the v28 database file and
deploy the v28 `nachos` and `subtitles` functions first; until then the new parts wait quietly.

## Subtitles
- Hebrew subtitles are turned on by themselves in cases that were missed: a track named "Hebrew" with no language, one that is
  drawn by the server, and after a profile was made or changed. Your own choice, also "off", stays.
- A translation made on the iPhone plays here too. Titles opened from collections or search had no IMDb number, so their
  subtitles and translations weren't found.
- While AI translates, a small sign shows it, with the real share that is done, then "ready", or what went wrong.

## Shared between devices
- Continue Watching, watched marks, likes and "not for me" are shared with the person's other devices, removals too.
  Works offline: changes wait and are sent later.
- If Trakt is chosen as the source of progress in the settings, Continue Watching keeps coming from Trakt.

## Signing in with a code
- A lost answer no longer leaves a dead code on the screen. The TV keeps asking, and gets a new code when the old one is over.

## Search
- Finds titles on the server under their Hebrew, English and original names, also when the server knows them by another one.
  The list of what is on the server is read again every hour.

## Posters
- One language everywhere: posters made in the dashboard, then Hebrew ones, then the English one. Changing the app's language
  changes all posters.

## Collections
- Cards inside cards, up to three levels.
- Numbers 1 to 10 only where the dashboard says "Top 10", by the real order.
- The TV tells the dashboard which cards it really shows.

## Look
- A new pause screen: the title's artwork and its colours, the cast with pictures, the clock.
- A title's page takes a soft light from the colours of its artwork.
