## Opening: logo impact + sound in the fallback (2026-12-24, v1.6.26)
- Owner heard no voice after updating to 1.6.24/25. Likely causes: the video
  took over 2 s on the first launch after an update, and the text fallback
  had no sound at all; or the ringer was on vibrate/silent (sound is off
  then, by design). Now the video gets 3.5 s, and the fallback plays the
  same audio (`assets/intro/*.m4a`, extracted from the videos).
- `logEvent` also prints to logcat (`RetroVerse: ...`, tag flutter); the
  intro logs `intro: video|text fallback, sound on|off`. Emulator check:
  "intro: video, sound on".
- Logo impact (owner asked for sound fx when the logo appears): `impact()` in
  `tool/intro/sound.py`: riser into a deep boom, crack and shimmer (Ember at
  1.3 s, Pixel at the lock, 1.1 s). Voice moved to 1.45 s (`VOICE_AT`).
  Rebuild: `sound.py ember x.wav`, mux over the video, then `voice.sh`, then
  `ffmpeg -i X.mp4 -vn -c:a copy X.m4a`.

## Preview sound waits for the opening (2026-12-24, v1.6.25)
- When the opening (BootSting) finishes, and on every page load after it,
  the app runs `window.__sswIntroDone = true` + `ssw-intro-done` event
  (`_tellIntroDone`). Site 3.199 keeps the Home preview clip silent until
  then (7 s fallback for older apps), so game audio never plays under the
  "Grab a beer, and play." voice.

## Opening voice "Grab a beer, and play." (2026-12-24, v1.6.24)
- Owner asked for a deep male voice saying the line at startup. Both intro
  videos (`assets/intro/*.mp4`) now carry it from 1.3 s to ~3.2 s over the
  sting (sting at 55%). Made with Piper `en_US-ryan-high` (downloaded with
  the owner's OK to `~/.local/share/piper/voices/`), pitched down ~14%.
  Recipe + credit in `tool/intro/voice.sh`; the voice is
  `tool/intro/voice-grab-a-beer.wav`. RyanSpeech is CC BY-NC-SA 4.0: keep
  the app free / never sell it with this voice. Re-renders of the intro must
  run `voice.sh` after muxing the sting, or the voice is lost.
- Plays only with the existing rules: intro sound on, ringer not silent.



## Background notifications survive Samsung freezing (2026-12-23, v1.6.23, RELEASED)
- On the S24 Ultra, One UI froze the backgrounded app ~10 s after HOME
  (logcat "freezing <pid> com.shadowswords.shadowswords"), so the activity's
  Handler poll ran once and never again: no invite or night notifications.
- Now `InviteWatchService` (foreground, `specialUse`, channel
  `retroverse_watch`, IMPORTANCE_MIN "Listening for invites") polls every
  20 s while the app is in the background; started/stopped by the existing
  `startInviteWatch`/`stopInviteWatch` calls, stops on task removal. Android
  17 allowed the start on leaving the screen ("Background started FGS:
  Allowed"). Both Notification switches off = no service, no notification.
- Phone-tested with the live "test" account on the PC (headless browser):
  invite notification in 16 s, tap joined Contra Force as P2 (33-40 ms), the
  phone's buttons reached the host (inputsApplied 0 -> 101); game night
  reminder in 18 s (night cancelled after). Opening plays muted on vibrate.

## Start/stop from the phone, game night reminders (2026-12-23, v1.6.22, RELEASED)
- `lib/starter.dart` talks to `retroverse-starter` on the PC
  (`https://<site host>:8719`, tailscale serve -> 127.0.0.1:8719; NOT 8712,
  that is netplay). `GET /status`, owner-token `POST /start|/stop`
  (`x-ssw-auth`). The site sends `auth` + `owner` in its `SSNotify` message;
  the app keeps the owner token as `settings.starterToken`.
- Settings -> "RetroVerse on the PC" (Start/Stop, "Stop anyway" when someone
  plays) and "Notifications" (Invites, Game night reminders).
- With RetroVerse off, tailscale serve answers 502. `onHttpError` now shows
  our error screen ("RetroVerse isn't running" + Start) instead of Android's
  raw page; `_httpErrorAt` stops the following page start from clearing it.
  `_checkPcOff()` on launch/resume shows a "RetroVerse is off" bar with Start
  when the site still renders from cache.
- MainActivity background watch sends `x-ssw-auth`; `/play/invites` returns
  `reminders` (nights 15 min ahead) -> channel `retroverse_nights`.
- Phone-tested on the S24 Ultra: stop and start from Settings, from the bar
  and from the error screen; release cert `9a70fda7…` installs over 1.6.21.
  Night reminder checked on the sandbox server (invited/declined/not invited).

## Intro styles + sound (2026-12-23, released in v1.6.22, RV-19)
- Opening moved to `lib/intro.dart` (`BootSting`, `introStyles`,
  `previewIntro`). Two styles: **Ember** (`retroverse-intro.mp4`, the
  original animation) and **Pixel** (`retroverse-intro-pixel.mp4`,
  `tool/intro/intro-pixel.html`: mosaic resolves, lock flash + square
  sparks, typed tagline). Both now carry an original synthesized sound
  (`tool/intro/sound.py ember|pixel out.wav`, ~-3 dBFS peak, AAC 112k).
- Settings → Opening: style picker, Preview, "Sound with the opening"
  (default on). Volume 1 only when that is on AND the ringer is normal
  (native `ringerNormal`, AudioManager.ringerMode; unknown -> silent);
  media volume applies. `mixWithOthers` kept.
- Encode: same as below plus `-i <style>.wav -c:a aac -b:a 112k -ac 2 -shortest`.
  Emulator check: both styles play (swiftshader decoder stutters), Preview
  returns to Settings, saved style used on a cold launch. Sound not checked
  (emulator ran with -no-audio). Released in v1.6.22.

## Animated logo intro (2026-12-16, v1.6.20)
- `_BootSting` now plays `assets/intro/retroverse-intro.mp4` (3.5 s, 720x1280,
  30 fps, H.264 Main 3.1, silent) via `video_player`, tap to skip, 250 ms
  fade out. If the video hasn't started within 2 s it falls back to the old
  text fade. 60 fps 720x1280 was rejected by the emulator decoder ("Format
  exceeds codec capabilities"), hence 30 fps / Main 3.1.
- Source: `tool/intro/intro.html` (canvas animation using the site's
  `docs/assets/img/logo.webp`) + `tool/intro/render.mjs` (Playwright frame
  capture), then ffmpeg (command in the CHANGELOG-style note below).
  `ffmpeg -framerate 60 -i frames/f%04d.png -vf "fps=30,scale=720:1280:flags=lanczos" -c:v libx264 -profile:v main -level 3.1 -pix_fmt yuv420p -crf 20 -preset slow -movflags +faststart retroverse-intro.mp4`
- Emulator check: plays at full brightness. Android's one-time "Viewing full
  screen" notice dims the screen behind it on first immersive launch.
- `pubspec.yaml` → `1.6.21+30` (2026-12-17): `MainActivity.dispatchKeyEvent` drops
controller *fallback* keys (Generic.kcm B/Y→BACK, A/X/Start→DPAD_CENTER)
while Dart reports a game or stream (`setPadKeysForGame`; browser play,
stream URL, or a `#/stream/` hash). Phone test: a pad button closed every
stream. Release APK signed (`9a70fda7…`),
published as GitHub release `v1.6.21` (2026-12-17, owner OK); phone retest pending.

- `pubspec.yaml` → `1.6.20+29`; release APK built, signed with cert
  `9a70fda7…`. Published as GitHub release `v1.6.20` (2026-12-16).

## Streamed consoles quit when the app leaves (1.6.18)

Leaving a Selkies page, backing out of it, or sending the app to the
background posts `POST /stream/stop` with the system id for that port
(8722 ps2, 8723 gc, 8724 xbox, 8725 wiiu, 8727 n3ds, 8731 switch). Wii
uses the GameCube port, and that one stop quits the shared Dolphin
container. The site also quits when its stream tab closes. Needs this
APK on the phone; the server change is in gamelib 3.39.

## Party leave, cold-start invites, updater resume (local, still v1.6.17)

- **Party leave no longer loops.** `partyStop` is marked from-page, so the
  service does not tell the site to leave again. A second `{party:false}`
  while the call is already down is ignored. A null sticky restart stops
  itself instead of crashing without `startForeground`.
- **Swipe-away keeps the call.** `partyStart` stores the party id, cid, and
  origin. If the activity is destroyed while that call is live, the service
  loads `/?partyEngine=` in its own WebView (same cid, so it is the same
  seat). Reopening the app calls `consumePartyEngine`, the page rejoins, then
  `partyEngineRelease` drops only that hidden page. Invite polls send
  `x-ssw-notify`. A call with no party id still ends when the activity dies.
- **Invite taps survive a cold start.** The join URL is held until Dart calls
  `consumeJoinUrl`, and last-game restore waits so it does not replace the
  invite. Every pending invite is notified, not only the oldest, and the
  link keeps the party id. `POST_NOTIFICATIONS` is requested when the watch
  starts (Android 13+).
- **Updater:** the installer reopens on resume only after `needPermission`.
  `fallback_ok` still counts as the installer opening, and the APK path is
  kept for a manual retry.

## Updater retry + party mute (2026-11-19, v1.6.17)

- **Updater:** after launching the installer, keep the downloaded APK
  (`_pendingUpdatePath`). The old post-install check compared `PackageInfo`
  to the *new* tag and cleared the path on a false "success", so a cancel
  could not retry. Also accept Kotlin's `fallback_ok` (FileProvider path)
  instead of showing `Update failed: fallback_ok`.
- **Party mute:** the site re-posts `{party:true, muted}` on mute toggles;
  the app now calls `partyMute` when already in a call (was always
  `partyStart`). `PartyService` refreshes the bubble emoji on START too.
- `pubspec.yaml` → `1.6.17+26`. Not published yet — build/release when asked.

## Streamed consoles follow the phone, and leaving quits the game (2026-10-03, v1.6.16)

- **Rotation:** Play → a streamed console (PS2/GC/Wii/Xbox/Wii U/3DS/Switch)
  navigates this WebView to `retroverse.tail51f9d6.ts.net` on ports 8722,
  8723, 8724, 8725, 8727 or 8731. That is the same host, so it stays in the
  app, but it is not a `#/play/…` URL. `_setPlaying` therefore left the
  activity locked to portrait and turning the phone did nothing. `_streaming`
  allows portrait and both landscapes (and upside-down) for those ports.
  EJS games still lock to landscape when "auto landscape" is on.
- **Closing:** back from a stream goes to the previous page, which drops
  Selkies' websocket. Quitting the emulator is the server's job
  (`shadowswords-gamelib` 3.31, `watchIdleStreams`) — this app does not call
  `/stream/stop`. Swiping the app away closes the socket the same way.
- `pubspec.yaml` → `1.6.16+25`. Published as GitHub release `v1.6.16`
  (`app-release.apk`, same cert `9a70fda7…`). The in-app updater offers it
  over 1.6.15. Site JS did not change.

## In-app updater actually works now — verified on an emulator (2026-10-02, v1.6.15)

The 2026-09-22 `PackageInstaller` fix compiled but had never run. Tested end
to end on the `pixel_api35` emulator (Android 15) with a build of the new code
labelled `1.6.13+22`, updating itself to the real GitHub `v1.6.14`:

- **It was still broken.** `commit()`'s result went to MainActivity via
  `PendingIntent.getActivity()`; Android 14+ blocks that as a background
  activity launch (logcat: `Background activity launch blocked!`), so
  `STATUS_PENDING_USER_ACTION` never arrived and the banner sat on "Opening
  installer…" forever.
- **Fix:** new `InstallStatusReceiver.kt` (manifest receiver, not exported)
  gets the result via `PendingIntent.getBroadcast(..., FLAG_MUTABLE)` and
  starts the system confirmation intent itself (allowed: the app is in the
  foreground). Failures are sent to Dart (`installStatus` method) and shown in
  the update banner; a user cancel is not reported as an error.
- **Verified:** Install → "Install unknown apps" permission → back → Install →
  system "Do you want to update this app?" → Update → installed `1.6.14`. The
  error path was verified too (the emulator was low on storage once; the
  banner showed `INSTALL_FAILED_INSUFFICIENT_STORAGE` instead of hanging).
  v1.6.15 (same release cert `9a70fda7…` as v1.6.14) installs over 1.6.14, and
  v1.6.14's own in-app updater (the older ACTION_VIEW path) updates to it — tested.
- On a phone, Play Protect may say "App blocked / hasn't seen this developer";
  it offers to install anyway. That is device policy, not this code.
- How to retest: `flutter build apk --release --build-name <older> --build-number <lower>`,
  `adb install -r`, launch, tap Install in the banner.

## Status-check note (2026-09-22, cross-project audit)

- The versionCode fix directly below is **confirmed shipped and current**:
  `pubspec.yaml` is `1.6.14+23`, matching the latest published GitHub release
  (`v1.6.14`). No further action needed on that specific bug.
- **Fixed (2026-09-22).** `installApk()`'s `PackageInstaller` session rewrite
  in `MainActivity.kt` had two real bugs (not just the API-usage one an
  earlier note here described): `createSessionParams()` isn't a real method
  — replaced with `PackageInstaller.SessionParams(SessionParams.MODE_FULL_INSTALL)`
  → `createSession(params)` (returns an `Int` id) → `openSession(id)` to get
  the actual `Session`; and `session.commit()` needs an `IntentSender`, built
  here via `PendingIntent.getActivity(this, sessionId, statusIntent,
  FLAG_UPDATE_CURRENT or FLAG_MUTABLE)` targeting this same `singleTask`
  Activity (so the result lands in `onNewIntent`, which now no-ops on it —
  Dart's existing resume-and-recheck flow already re-verifies the installed
  version independently, so no new Dart plumbing was needed). Separately —
  **the uncommitted diff had also deleted the file's final closing `}`**
  (the one closing `class MainActivity`), an unrelated brace bug in the same
  change; added back. The FileProvider/`ACTION_VIEW` fallback path was left
  as-is (it looked correct). **Verified to actually compile**: `cd android &&
  JAVA_HOME=/usr/lib/jvm/java-17-openjdk ./gradlew :app:compileDebugKotlin`
  → `BUILD SUCCESSFUL` (java-21-openjdk's toolchain lacks `javac` for Gradle
  here — same pre-existing local JDK issue `sentinel/CLAUDE.md` documents;
  point Gradle at java-17-openjdk). **Not verified on a real device** — no
  device/emulator available in this environment; the actual install-and-
  update behavior still needs a real on-device check before trusting it in
  production.
- Two stray untracked files sit in the repo root and don't belong to this
  project: `env.json` (a local Supabase demo config — URL/anon key — that
  looks like it belongs to the unrelated `peak` project, not RetroVerse) and
  `NETWORK-INCIDENT-2026-09-11.md` (a pointer stub to the real incident note
  at the workspace root, left by another agent for cross-repo coordination).
  Neither is committed; move or delete them rather than letting them linger
  — check with the user before deleting `env.json` specifically since it may
  still be in active use for local Peak testing from this directory.

## Update installs silently failing — versionCode never bumped (2026-09-22, v1.6.14)

Owner report: tapping Install starts the update, then it "just closes by
itself" — no error, installer never completes.

- **Root cause was not in the install-flow code at all.** `versionCode`/
  `versionName` are derived straight from `pubspec.yaml`'s `version:` field
  (`android/app/build.gradle` — `versionCode = flutter.versionCode`). Releases
  `v1.6.12` and `v1.6.13` were tagged and published (v1.6.12 was a re-tag of
  the identical `v1.6.11` tree; v1.6.13 added the post-install-verification
  Dart code) **without bumping `pubspec.yaml`**, which was still
  `1.6.11+22` — the same versionCode already installed on the phone.
  Android's PackageInstaller silently refuses to install an APK whose
  versionCode isn't strictly greater than the currently-installed one: the
  installer UI opens and closes immediately with no dialog. No amount of
  Dart/Kotlin install-flow fixes can matter while this holds — the app's own
  update checker (`_fetchLatestNewer` in `lib/main.dart`) compares the GitHub
  release **tag name** against the installed app version, so it correctly
  offers "update available" for v1.6.12/v1.6.13, downloads a real APK, but
  that APK can never actually install.
- Fix: bumped `pubspec.yaml` to `1.6.14+23` and cut the release from that.
  **Going forward: `pubspec.yaml`'s `version:` must be bumped for every
  release, and the release tag should match it** — don't just push a new git
  tag/commit and expect the app to update.
- The post-install verification / structured error reporting added in
  v1.6.13 (`lib/main.dart`, post-`installApk` version check) is legitimate
  and was kept — it just couldn't matter until the versionCode bug was fixed.

## Mic permission race + Live TV VLC intent bug (2026-09-16, v1.6.11)

Two bugs found from owner reports the same day as v1.6.10.

- **Mic permission race**: owner's exact words were the tell — "I see the
  popup, I allow every time, and then it tells me permissions denied."
  `MainActivity.kt`'s native `requestMic` method has two independent call
  sites (the WebView's own `onPlatformPermissionRequest`, triggered by
  `getUserMedia()`; and a fire-and-forget `SSNotify{mic:true}` ping the site
  sends to nudge the OS dialog open early) sharing one `pendingMicResult`
  slot with no queueing — whichever call registered second resolved the
  *first* with `success(false)` before the user had answered anything, so
  the dialog the user actually saw and allowed belonged to whichever call
  registered last, while the call that actually decided `request.grant()`/
  `deny()` was often already dead. Fixed: queue every pending result
  (`pendingMicResults: MutableList<MethodChannel.Result>`), resolve all of
  them with the real answer once the user actually responds. `flutter build
  apk --release` compiles clean; **not yet confirmed fixed on a real
  device** — next session should verify, not just trust the race theory.
- **Live TV: VLC said "Multiple media cannot be played"**: `_openLiveTv`
  built `Uri.parse('vlc://$url')` — literally prefixing `vlc://` onto the
  channel's own `https://` URL, a malformed nested URI. Fixed: just call the
  existing `_openExternal(url)` helper (same one every other external link
  on the site uses) with the raw stream URL; Android's app-chooser routes it
  to VLC correctly without any scheme trickery.

`pubspec.yaml` → `1.6.11+22`.

## Watch-party video wouldn't play in WebView (2026-09-16, v1.6.10)

Owner: pressed Watch on Android, saw a blank/placeholder player instead of the
host's stream (screenshot showed the native unstarted-`<video>` icon).

- Android WebView's documented default is `mediaPlaybackRequiresUserGesture =
  true` — it blocks **all** `<video>` playback, muted/autoplay included, until
  a user gesture. `main.dart` never called the setter, so the default stood.
  Netplay's own in-game video (`#np-video`) gets away with it because the user
  has already tapped through several screens by the time it needs to
  autoplay; the watch page's video is populated asynchronously off a WebRTC
  track event, which the WebView doesn't count as a gesture.
- Fix: `AndroidWebViewController.setMediaPlaybackRequiresUserGesture(false)`
  in `_initWebView()`, next to the existing mic-permission handler (same
  `if (platform is AndroidWebViewController)` block). `webview_flutter_android`
  exposes it (`lib/src/android_webview_controller.dart`); confirmed via
  `flutter analyze` only — **not yet verified on a real device**.
- Companion site fix (same session, `shadowswords-gamelib` 3.17): the watch
  page's own JS had a fallback-display bug that meant even a failed stream
  showed nothing recoverable. See that repo's `AGENT-MEMORY.md` 2026-09-16
  entry for the full diagnosis — this app-side fix alone may not be sufficient
  without it.
- `pubspec.yaml` → `1.6.10+21`.

## Party calls — foreground service + overlay bubble (2026-09-13, v1.6.7)

Owner asked for Discord-like party calls that survive leaving the app, with a
floating bubble over other apps. Also see the **netplay invite fixes (v1.6.9)**
at the bottom of this section: cold-start invites and URL-encoded join links.

- **Site (game library ≥3.0)** runs the call: room on `arcade-server.mjs`
  (`/party*`) + a WebRTC mesh in `PARTY` (`docs/assets/app.js`). It tells the
  app through `SSNotify` and exposes `window.__sswPartyAction`.
- **`SSNotify` contract** now also carries `{party:boolean, muted:boolean}` (in
  addition to `{cid,origin,on,mic}`). `party:true` → start `PartyService`;
  `party:false` → stop. Only sent for transmitting members (`!PARTY.watcher`),
  because an Android 14 microphone-type FGS is rejected when the mic isn't in
  use. Do not send `party:true` for listeners.
- **`PartyService.kt`**: foreground service (type `microphone`) + a draggable
  `TYPE_APPLICATION_OVERLAY` bubble (long-press mutes). `actionSink` sends
  `"mute"|"unmute"|"leave"` back to Dart, which calls `window.__sswPartyAction`.
- **`MainActivity.kt`**: methods `partyStart {muted}`, `partyStop`, `partyMute`,
  `canOverlay`, `requestOverlay`; forwards `partyAction` to Dart.
- Manifest adds `FOREGROUND_SERVICE_MICROPHONE` + `SYSTEM_ALERT_WINDOW` and the
  `<service android:name=".PartyService" ... foregroundServiceType="microphone">`.
- **Limitation**: the call engine is still the Activity's WebView. While a party
  is active, the back button backgrounds the app (`backgroundApp` →
  `moveTaskToBack`) instead of exiting, so the call + bubble survive; swiping the
  app away still ends it. To finish true persistence after swipe-away, host the
  call in a headless WebView owned by the service and hand it over on
  background. Tracked in `shadowswords-gamelib/FEATURE-BACKLOG.md` §A.
- **Microphone handshake**: the WebView permission handler now waits for the
  native `RECORD_AUDIO` result and dispatches `ssw-mic` `{granted}` so the site
  stops retrying. `npGetMic()` retries while the dialog is open.

## Netplay invite fixes (2026-09-13, v1.6.9)

- **Cold-start join**: `MainActivity.configureFlutterEngine` now reads the launch
  `joinUrl` extra and forwards it to Dart, because `onNewIntent` is not called
  when Android starts the process from the notification. Dart stores it in
  `_pendingInviteUrl` and loads it after the first page finishes.
- **Join URL encoding**: `startInviteWatch` URL-encodes each `sys`/`file`
  segment (ROM names have spaces/brackets/sub-dirs).
- Netplay **lag** is mostly decided by the site (`npMode`, default input/state
  sync). Android should rarely need changes for that.

## Native netplay invite notifications (2026-09-12)

## Android reliability handoff (2026-09-13)

- WebView microphone requests now wait for the native `RECORD_AUDIO` runtime
  result before calling `grant()`. This avoids the prior race where Android
  showed approval but WebView still received a denied capture request.
- Returning from the package installer or Settings rechecks GitHub Releases,
  and the updater always resolves the latest release asset rather than
  stepping through intermediate versions. Release APK for this change is
  `v1.6.6`; keep production signing consistent with `android/key.properties`.

The WebView is throttled while the app is backgrounded, so the site's 3 s
`/play/invites` poll misses invites. Fix: the site posts its presence id to the
app's `SSNotify` JS channel (`notifyApp()` in the site's `app.js`); Dart stores
it and, **only while backgrounded**, tells Kotlin to poll.

- `lib/main.dart`: `SSNotify` channel handler → `_notifyCid/_notifyOrigin/_notifyOn`;
  `_syncInviteWatch()` starts/stops the native watch from
  `didChangeAppLifecycleState` (plus when the site (re)registers). Native method
  `openInvite` loads the join URL in the WebView.
- `MainActivity.kt`: `startInviteWatch(cid, origin)` polls
  `<origin>/play/invites?cid=` every 25 s on a background thread and, on a new
  invite, posts a high-priority notification on channel `retroverse_invites`.
  Tapping it launches MainActivity with a `joinUrl` extra → `onNewIntent` →
  `_native.invokeMethod("openInvite", url)`.
- Contract: the `SSNotify` payload is `{cid, origin, on}`; `/play/invites`
  returns `{invites:[{id,fromName,name,room,sys,file}]}`. Changing either means
  changing both repos.
- **Needs an APK build** (Dart/Kotlin changed). Android 13+ requires the
  `POST_NOTIFICATIONS` runtime grant (declared in the manifest) or notifications
  are silently dropped. Only polls while the process is alive in the background —
  a killed app gets nothing (that would need FCM).

## Native netplay voice permission (2026-09-12)

Android WebView does not automatically approve `getUserMedia()`. The wrapper
therefore declares `RECORD_AUDIO`, handles the WebView platform permission
request in Dart, and asks Android for the runtime microphone grant when the
site sends `SSNotify` with `{mic:true}`. The site retries its mic request after
that prompt. Keep this bridge in sync with `npGetMic()` in the game library.

---

## App updater handoff (2026-09-11)

The updater downloads the latest GitHub release APK and invokes Android package installation. It now retains the downloaded APK path when Android requests unknown-app installation permission and retries when the app resumes. Release APKs must use the same production keystore as the installed app; a debug-signed APK cannot be updated by a release-signed APK. Netplay browser controls are fixed in `shadowswords-gamelib` commit `a8aac2f` plus the follow-up browser visibility fix.

---

## App Updater Fix Summary (2026-09-11)

**Problem:** Tapping "Install" when an update is available appears to do nothing.

**Root causes:**

1. **Two-step permission flow is invisible:**
   - User taps Install → Android requires "Install unknown apps" permission → settings page opens
   - App returns "needPermission" from native code, banner shows "Allow in Settings"
   - User grants permission in Settings, presses back
   - **App does nothing — the user must manually tap Install again**

2. **Installer failures are hidden behind generic message:**
   - FileProvider URI creation fails → silently caught
   - startActivity(intent) fails → silently caught
   - Banner always says "Couldn't download" even if the problem is the package installer

**Fixes applied:**

1. **Retain APK path** (`_pendingUpdatePath` field):
   - Store the downloaded APK file path when installation is initiated
   - Don't delete the file even if permission is denied

2. **Resume on app resume:**
   - Hook `didChangeAppLifecycleState(AppLifecycleState.resumed)`
   - If there's a pending APK path and we're not already busy, retry `installApk()`
   - User grants permission in Settings → taps back → app automatically resumes install

3. **Structured error codes from native:**
   - Kotlin's `installApk()` now returns:
     - `"ok"` → success
     - `"needPermission"` → permission required (as before)
     - `"missing"` → file not found
     - `"provider: FileNotFoundException"` → FileProvider failed
     - `"installer: ActivityNotFoundException"` → no package installer
     - `"installer: SecurityException"` → other security error
   - Dart handles these and displays specific errors (not generic "couldn't download")

**Files changed:**

- `lib/main.dart`: Added `_pendingUpdatePath`, `_resumePendingUpdate()`, and lifecycle hook
- `android/app/src/main/kotlin/com/shadowswords/shadowswords/MainActivity.kt`: Structured error codes with try-catch

**Testing:**

On an Android device:

```bash
# 1. Build and install debug APK
flutter build apk --debug
adb install -r build/app/outputs/apk/debug/app-debug.apk

# 2. Settings → Apps → RetroVerse → Permissions → Install unknown apps → OFF

# 3. In-app: Settings → Check for app updates → Install
#    → Banner shows "Allow RetroVerse to install updates, then tap Install again"

# 4. Tap notification or go to Android Settings → Apps → Special app access → Install unknown apps
#    → Toggle RetroVerse ON

# 5. Return to app (press back or switch apps)
#    → App should automatically resume install without another tap
#    → Banner updates to "Downloading 100%" → "Opening installer…"

# 6. Package installer opens; approve the update
```

**Known limitation:**

The APK file remains in `/data/local/tmp/` (temp dir) until it is installed or the app is uninstalled. This is acceptable; temp files are normal and are eventually cleaned up by the OS.

**Not yet addressed (for next agent):**

- Release keystore signing: the build can silently fall back to debug key if `android/key.properties` is missing. This makes release APKs uninstallable on devices with the previous key. The next agent should either:
  - Fail the release build with a clear error if the keystore is missing
  - Or document the requirement prominently and include setup instructions in the README
- Logcat integration: installer errors are currently only visible in-app. For debugging on real devices, run `adb logcat | grep -Ei 'PackageInstaller|RetroVerse|shadowswords'`

All changes committed and pushed as of 2026-09-11.
## Big Screen port in 1.6.19

`lib/main.dart` recognizes 8736 as `bigscreen` for streamed rotation and
leaving/background quit handling. The site preview is `/#/stream/bigscreen`;
its stream runs on :8736. Published 1.6.18 did not carry this mapping.
1.6.19 (versionCode 28) does. Physical phone and controller checks remain.
Netplay reconnect and player-seat fixes are in the live site and do not
need this APK.

## Native player (app 1.7+)
- Every console the site used to play in the WebView (EmulatorJS) now runs in `NativePlayerActivity` (LibretroDroid + libretro cores, RadialGamePad controls). Site hands off via the `SSNative` JS channel (site app.js `routePlayGame`).
- **Before a release build run `tool/fetch-cores.sh`**: it puts the 33 arm64 cores into `android/app/src/main/jniLibs/arm64-v8a/` and the PSP support zip into `assets/native/` (both gitignored, too big for git). Without it the app falls back to downloading each core on first play.
- Multiplayer: `NativeNetplay` hosts (streams the game video over WebRTC, takes Players 2-4 inputs), `NativeNetGuest` joins (video + buttons). Same protocol as the site's web netplay (`/np/room`, `/np/sig`, datachannels `np`/`npi`), so web guests and native guests mix.
