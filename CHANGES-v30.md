# Nachos for Android v30

Copy these files over the repository (same folders), commit, and let GitHub Actions build it. Run the v30 database file and
deploy the v30 `nachos` function first; until then the new parts wait quietly.

## Playback
- A picture of the place you are moving to: from the media server's own seek pictures (also when it sends HLS), and otherwise
  made by the app, for movies, episodes, catch-up and Live TV. Where there is none only the time shows, with no message.
- In Hebrew the Live TV picture stood on the wrong side of the bar. It now follows the bar.

## Title page
- "Trailers & more" is a row straight under the title's information: trailers, teasers, clips, behind the scenes, and what
  your media server has next to the title. The separate trailer button, its tab and its setting are gone.

## Posters and ratings
- Every row uses the dashboard's design. "במיוחד בשבילך" lacked the genre, date and votes, so it was drawn without it.
- One rating out of several platforms, worked out on the server, the same on every device.

## Collections
- Titles of a list that your server doesn't have are shown darker and marked "לא בשרת" instead of being left out. Lists of one
  or two titles, and lists somebody made with titles that aren't out yet, are shown whole.
- "Movies" or "Shows" on every card and list, by what it holds.
- A grid only where the dashboard says grid. A collection that said nothing became one.
- A list opens with what the TV knows and asks for all missing titles in one request.

## Search
- A title your server labels with another title's number is recognised by its name and year and opened as what it is
  (הכוכב הבא, TMDB 99407). Nothing is changed on the server.

## הNachos שלי
- Watching status (watching, finished, on hold, planned), totals, and a fuller taste part, worked out on the server from the
  profile's shared history. Taste shows only from ten titles up.
- One background over the whole screen, here and in Live TV, also behind the menu.

## Settings
- New Playback and Subtitles pages. These choices, the language, the poster size and pure black follow the profile to every device.
- What belongs to the TV itself (layout, remote buttons) stays on it and comes last.
- A choice made by the person is no longer replaced when the owner changes the defaults in the dashboard.
- The app's languages are Hebrew, English, or the TV's own.
