# Nachos for Android v27

Contains everything from v26 (CHANGES-v26.md), so v26 doesn't have to be installed first. Copy these files over the
repository (same folders), commit, and let GitHub Actions build it. Run the v27 database file and deploy the v27 `nachos`
and `subtitles` functions first.

## Collections
- Collections and Home rows filled from an add-on's list (Xperience and others) are shown like any other; the app itself
  needs no add-on for them.
- If the download of the collections failed, the app tries again at its next check. Before, it kept the old ones until the
  next change in the dashboard.

## Subtitles
- The app starts an AI translation only when the server says that no real subtitle fits.
- "The sites are refusing right now" no longer repeats during the same video.
- After about two minutes of watching, the app tells the server which subtitle is on, for the shares in the dashboard. An
  add-on's address is never sent.

## Hebrew and English
- Names and descriptions from the dashboard follow the app's language, also right after the language is changed.
- Messages made outside a screen came in the TV's language instead of the app's. They now follow the app.
- Errors that come from a server, the system or the player in English are shown in Hebrew, in plain words, with a short code.
- "Live TV" and "On Demand" in the middle of Hebrew sentences are now in Hebrew (VOD for the second).

## Posters
- In Hebrew: the title's Hebrew poster from TMDB; none there: the BetterPosters one. In English nothing changed.
- `{lang}` in the poster address becomes `he` or `en`.
