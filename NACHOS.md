# Nachos for Android TV

Nachos for Android TV is a modified version of [Nuvio + IPTV](https://github.com/homelessbrian/NuvioPlusIPTV) (itself based on [Nuvio TV](https://github.com/NuvioMedia/NuvioTV)),
licensed under the GNU General Public License v3.0 (see `LICENSE`). Anyone you give the APK to is
entitled to this modified source, so keep this repository (or the patch) available for them.

## What round 1 changes

- Name, package and look: app name "Nachos" in every language, package `com.nachos.tv`
  (debug builds: `com.nachos.tv.debug`), so it installs next to Nuvio. Launcher icon, TV banner,
  wordmark and splash come from the Apple app's icon. A new "Nachos" colour theme (the purple-to-blue
  of the Apple apps on near-black) is the default, and corners match tvOS: cards 18, buttons 20,
  panels 28.
- Removed from the interface (the code stays, switched off in `NachosFeatures.kt`):
  debrid services, built-in Usenet, torrent / P2P playback, the debrid "Cloud" library view and
  the Nuvio account settings page.
- The in-app updater is off; it downloads Nuvio releases.
- Debug builds are signed with Android Studio's own debug key, so no `nuviotv.jks` is needed.

## Round 6: explore, profiles, QR sign-in, Telegram
* **Home** comes from TMDB in the app's language: picked for you, trending, popular, new, top rated,
  Israeli, hidden gems, family. With a media server, each row keeps only what's on it. Cinemeta's
  English rows, "Last videos"/"Calendar videos" and the server's library rows are off Home.
* **Collections**: streaming services, genres, decades, awards (added once per profile).
* **Profiles**: kept on the backend, the same on every TV. A **kids profile** (Edit profile →
  "Kids profile", or in the dashboard) sees only children's rows, no Live TV, and opens only titles
  rated for children.
* **Recommendations**: 👍 / 👎 on a title's page, and titles watched to the end, build each profile's
  "Picked for you" row (stored on the backend, so it follows the profile).
* **QR sign-in**: the sign-in screen shows a QR code. Publish `docs/link.html` with GitHub Pages:
  repository → Settings → Pages → *Deploy from a branch* → your branch, folder `/docs`. The default
  address is `https://<owner>.github.io/<repo>/link.html`; another one can be set in the dashboard.
* **Seek previews**: on by default; Jellyfin's ready-made trickplay images are used when the server
  has them (Jellyfin → Dashboard → Libraries → Trickplay), otherwise the TV makes its own.
* **TMDB key** now comes from the dashboard (Settings), so builds without the secret still work.
* **Telegram source**: see `telegram/README.md` in the backend package.

## Build in the cloud (recommended)

Every push to `main` builds the APK on GitHub (Actions tab → latest run → **Artifacts → Nachos-APK**).
Repository secrets needed (Settings → Secrets and variables → Actions → New repository secret):
`NACHOS_BACKEND_KEY` (publishable key), and optionally `TMDB_API_KEY`, `TRAKT_CLIENT_ID`,
`TRAKT_CLIENT_SECRET`. Builds are signed with `keystore/nachos-debug.jks`, so each new APK installs
over the previous one.

## Automatic updates
Every push to `main` builds a release signed with your private key and publishes it under
**Releases** as `v1.0.<build number>`. Each installed Nachos checks your releases on start and
every 3 hours, downloads the newest one in the background, and installs it when nothing is
playing (Android 12 and newer, after "Install unknown apps" is allowed once for Nachos).

One-time setup:
1. Create the release key (Android Studio → Terminal), and keep the file and passwords safe:
   `keytool -genkeypair -v -keystore nachos-release.jks -alias nachos -keyalg RSA -keysize 4096 -validity 10000`
   If this key is lost, installed apps can't be updated any more (they'd need a reinstall).
2. Turn it into text (PowerShell, in the same folder):
   `[Convert]::ToBase64String([IO.File]::ReadAllBytes("nachos-release.jks")) | Set-Clipboard`
3. GitHub → repository → Settings → Secrets and variables → Actions → New repository secret:
   `NACHOS_KEYSTORE_BASE64` (paste), `NACHOS_KEYSTORE_PASSWORD`, `NACHOS_KEY_ALIAS` (`nachos`),
   `NACHOS_KEY_PASSWORD`.
4. Never commit `nachos-release.jks` to the repository.

## IPTV (from Nuvio + IPTV)

IPTV sources assigned in the dashboard are added to Live TV automatically (M3U or Xtream, with the
EPG address), replaced when changed and removed when unassigned. Kept: Live TV guide, catch-up,
Multiview and Recordings/Downloads. Hidden (switches in `NachosFeatures.kt`): VPN, Sports hub,
On Demand (provider movies/series), Music, Videos, Nuvio account sync.

## Build and run on the Google TV Streamer (local)

1. In Android Studio: File > Open, and pick this folder. Let it finish "Gradle sync". If it offers
   to install an SDK, NDK or CMake version, accept.
2. Put your own keys in `local.properties` in this folder (Android Studio creates the file with
   `sdk.dir`; add lines below it). The file is git-ignored; never commit it.

   ```
   TMDB_API_KEY=...
   TRAKT_CLIENT_ID=...
   TRAKT_CLIENT_SECRET=...
   NACHOS_BACKEND_KEY=sb_publishable_...   (Supabase → Project Settings → API Keys → publishable key)
   ```

   Without a TMDB key the app runs but shows no artwork or details.
3. On the Streamer: Settings > System > About, press "Android TV OS build" 7 times to unlock
   developer options. Then Settings > System > Developer options: turn on USB debugging and
   Wireless debugging. Wireless debugging shows an IP address and port.
4. In Android Studio: the device menu > Pair Devices Using Wi-Fi (or run
   `adb connect IP:PORT` in the Terminal tab). Accept the prompt on the TV.
5. Pick the run configuration `app`, build variant `fullDebug` (View > Tool Windows > Build Variants),
   and press Run. To get an APK file instead: Build > Build App Bundle(s) / APK(s) > Build APK(s);
   it lands in `app/build/outputs/apk/full/debug/`.

## Accounts (Nachos backend)

People are managed in the Nachos dashboard (your Supabase project). The app only asks for a name and
password; everything else comes from the dashboard and updates by itself (on launch, when the app
returns to the front, and every 15 minutes).

- `NACHOS_BACKEND_URL` defaults to your project; `NACHOS_BACKEND_KEY` must be the **publishable**
  key. The build refuses a secret key.
- Media servers are connected with tokens the backend gets for each device; their passwords never
  reach the device. Add-ons and IPTV details assigned to the person are sent to their device.
- Turned off, expired, signed out by you, or deleted: the app removes that person's sources and goes
  back to the sign-in screen with a message.
- Settings → Nachos account shows who is signed in, "Check for changes" and "Sign out". Source
  settings (add-ons, servers) are hidden on every device.

## Switches

`app/src/main/java/com/nuvio/tv/NachosFeatures.kt` holds the switches for the removed features.
