# Nachos for Android v26

Install it the usual way: copy these files over the repository (same folders), commit, and let GitHub Actions build it.
Run the v26 database file and deploy the v26 `subtitles` function first.

## Subtitles
- Hebrew subtitles inside the video (or from the media server) are used at once, with no search. "Foreign parts only"
  tracks don't count.
- Otherwise the app sends the server what it knows about the exact file: its name, length, spoken language, and the timing of
  the subtitles inside it. It shows only a subtitle the server says belongs to this file.
- Nothing about searching is shown while watching: no provider names, scores, progress or failures. The only thing that
  can appear on the picture is a small "translating" badge, while an AI translation is really being made. The current
  state is written in the subtitle settings.
- Several tries of "Try another subtitle" save nothing until the person has watched the last one for a minute.
- Subtitles from add-ons can't be proven to fit, so they are only in the list; the app doesn't choose them by itself.
- Opening a title's page no longer starts a subtitle search. It begins when the video plays and the file is known.

## StreamGram
- Asked last, only after every other source finished without anything that plays. An empty answer, an error or no answer in
  20 seconds means "nothing there".
- Entries that lead to its tagging page (`/tag/`) are never listed or played.
- Addresses of add-ons aren't written to the log any more, because StreamGram's holds a private token.

## Sign-in page
- New design for the TV: the logo's colours, larger text, clear focus, the form beside the QR code, a spinner inside
  the button, and errors under the field with focus back on the password. Works in Hebrew (right to left) and on a
  narrow touch screen.

## Collections
- Collections stand on Home where the dashboard puts them, the owner's own and the built-in ones together.
- Cards can hold hand-picked movies and shows.

Checks: the app compiles (full version). 305 of 308 subtitle, player, source and Nachos tests pass; the other 3 fail the same way
without these changes (SubtitleCredentialScope, SubtitleRouting, and one AutoSync test). The sign-in page was looked at in
rendered pictures, in English and Hebrew. Not tried on a TV or with the real services.
