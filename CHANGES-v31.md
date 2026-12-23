# v31: TheTVDB for Israeli titles

**What you get.** Where TMDB lacks a Hebrew name, description, episode name or episode text for an Israeli title, it now comes from TheTVDB. Searching in Hebrew also asks TheTVDB, so a show TMDB doesn't know by that name is still found on your media server. TMDB's own texts and posters stay as they are.

**Key.** Supabase → Edge Functions → Secrets: `TVDB_API_KEY`. If your key is a "subscriber" (end-user) one, TheTVDB also needs your own subscription PIN: add it as `TVDB_PIN`. The apps never receive either.

**Install.** 1) run `1-database.sql` 2) deploy the `nachos` function (Verify JWT off) 3) upload `index.html` 4) Dashboard → Settings → "Israeli details (TheTVDB)" → **Check the key** 5) build Android. `subtitles` (v28) and `telegram` (v25) are unchanged.

**Credit.** TheTVDB requires to be named with a link: it is on a title page that used its texts, in Android Settings → About, and in the dashboard.

**Tested.** 28 new server checks and the earlier server and dashboard suites pass; Android compiles and the Nachos tests pass.

**Not tested.** The real TheTVDB service: it can't be reached from here, so it was imitated from its published API description. "Check the key" is the first real test. Nothing was run on a TV. The new Android credit line wasn't drawn or viewed.

**Limits.** A title page waits up to 3.5 seconds for TheTVDB the first time; a slower answer shows on the next visit. Home rows are filled for names and descriptions only when their cards are renewed.
