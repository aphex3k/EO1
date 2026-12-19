# The frame's LAN web server

This server *is* the frame's control plane — not a debug attachment and not an optional service.
`MainActivity.onCreate` news a `WebServer` and calls `start()` before the configuration is even
loaded, and nothing in a setting, a config field or a route turns it off; the only thing that stops
it is `onDestroy`. It binds **port 80** and falls back to **8080** at bind time (`PORTS = {80, 8080}`,
first successful bind wins), and it reports which one it won — in the page header, which reads
`<ip> · port <n>` from `GET /boot`, and as `/state`'s `app.webPort`. It is plain HTTP with **no login, no
session, no TLS and no shared secret of any kind** on most of its surface: anyone who can route to
the frame can read its state, logs, crash and diagnostics reports and uploaded files, and can upload
files and delete them (a delete asks only for a same-origin `Origin`/`Referer` **or none at all**, so a
script reaches it as easily as a browser does — see **Same-origin**). **The trusted LAN is the entire perimeter** — this document's job is to say exactly
which doors that leaves open, and the two gates that exist (`Trusted Network` + the per-device
configuration token, and the debug-build gate on the admin actions) are named per route below.

## Routes

| Route | Method | Gates | What it does |
|---|---|---|---|
| `/` — and `/index.html`, which is the same route, not a redirect (`route()`) | GET | ungated | The page. It is **one static shell** (`assets/web/index.html`) running as a six-tab client — **Info** (Panel / Health / Device / Network &amp; power / MQTT facts, plus **Next**, **Screen**, **Brightness+** and **Refresh**), **Preview** (the asset on the wall at its own resolution — see the **Preview** note under the route table below), **Backends**, **Files** (upload queue, *Last uploaded* preview, file list), **Settings**, **Diagnostics**. Every fact on it comes from the JSON routes below: nothing about the frame is rendered into the HTML any more, which is what lets the HTML be a file rather than a Java string (see **The UI itself**). The header leads with this frame's device name when one is set, then the address and port that actually bound; the running build (version, variant, source commit, date, signing-key verdict) is that header's tooltip and its own fact on the Info tab, so a frame can be identified without touching it |
| `/app.css`, `/app.js` | GET | ungated | The page's own two files, from the same per-process cache as the shell and with the same validator: `ETag` + `Cache-Control: no-cache`, and a bodyless `304` when `If-None-Match` already holds this build (see **The UI itself**) |
| `/boot` | GET | ungated | The page's one startup read, answered by `bootJson()`: `platform`, `deviceName`, `ip`, `webPort`, `debug`, `trustedNetwork`, `tokenExpected`, `buildSummary`, `uiEtag`, an `upload` block carrying exactly `maxBytesPerFile`/`maxBytesTotal` **as this build enforces them** (`MAX_UPLOAD_BYTES`, `MAX_UPLOAD_TOTAL_BYTES`) and nothing else. No `maxParts`: the page sends one part per request, so the part cap is unreachable from it and a published field nobody reads is the dead shape this repo deletes — the route still enforces `MAX_UPLOAD_PARTS`, because a route is not a client — and `rebootNote` — present only when the newest diagnostics report is a `reboot` one, because a self-heal is not a crash and one badge covering both hides whichever came second. Ungated and secret-free: `trustedNetwork` is already in `/state`, and the token is in neither document |
| `/state` | GET | ungated | JSON: device/app info (incl. `app.trustedNetwork`; `app.debug` (whether this is a debug build, which is what decides the admin actions below), `app.tsPlayer` (this frame's resolved default engine — byte-identical to `video.preferTsPlayer`, and the build flag is only one of its three inputs; read `video.tsGate` for why, where `video.tsGate.buildFlag` is the build-time preference this key used to claim to be) and `app.webPort` (the port this server actually bound, `-1` until the bind thread gets there); `app.version`/`versionName`/`buildNumber`/`variant`/`buildDate`/`gitSha`/`gitDirty` and an `app.signer` block (`signed`, `fingerprint` — SHA-256 of the installed certificate's DER, `subject`, `serial`, `validFrom`/`validTo`, `validity`, `algorithm`, `keyVerdict`) report which build is running and who signed it, the same facts the options dialog's **About** tab shows, and `app.createCount`/`app.processStartMs` — how many times the Activity has been built in this process and when the process started, which is how a report of "it reset itself" tells an Activity re-creation apart from a restart; device adds detected `platform`, and `buildHardware` / `buildBoard` / `boardPlatform` / `cpu` (one line of `/proc/cpuinfo`) — the names that say which silicon family a frame is on, because a model string cannot and this repo holds real hardware that proves it, plus `name` — the per-device label, present only when the frame has been named, so an unnamed frame's `device` block reads exactly as it did before the field existed; a top-level `capabilities` block reports `lightSensor`, `screenBrightness`, `brightnessButton`, `powerButton`, `screenToggleKeyCode`), config (`config.backends[]` with `id`/`type`/`host`/`apiVersion`/`enabled`/`valid`, plus `source` on a `flickr` entry and never its `apiKey` — no secrets; that key is simply not named by this serializer, the same omission that keeps every type's credentials out by default — plus a deprecated `host` alias, `intervalMinutes`, `autoReboot` (the watchdog's reboot permission — a configuration field, so the config editor below can change it), `quietHours` (array of cron expressions, empty when unset), `timezone`), network/Wi-Fi, a `media` block (`rotationAssets` — **the assets the rotation has not reached yet in this pass, not the size of the library**: a healthy pool reads `0` at the end of every cycle and refills at the next rebuild, so this key cannot distinguish an empty library from a frame mid-cycle, and nothing in `/state` reports the library's total; the durable dump names the same value `remainingThisPass`, which is the honest word for it), `awaitingNewAsset` — whether the download bar is licensed to draw at all: raised when a rotation asks for something to display and cleared when one is proven or lands on what is already up, so `false` beside a running `downloadInFlightMs` is a bar withheld on purpose rather than a frame with nothing outstanding, and it stays true while this frame can land no display at all (read it with `nothingToDisplay`), `screenOn`, `lastDisplayProvenAtMs` — the wedge clock, what the kiosk ladder escalates on — and `lastRotationTickAtMs` — the latest rotation activity or display request, which is not evidence of a display; the pair is the diagnosis, because proven-old-while-ticked-fresh means a loop that is alive and putting nothing on the wall, and until 2026-11-08 this block carried a single `lastDisplayAtMs` holding the tick clock under a display's name, which is why a 19.8-hour white frame looked healthy here — and while that is false `screen` reports a blank panel whatever the views are marked as, because a switched-off wall is showing nothing and a load that finishes in the dark is adopted at the wake, not during it, and three answers to "what is showing" rather than one, because they are three different moments — `current` is what rotation **selected**, stamped on the rotation thread, with `key`, `type` (`image`/`video`/`web`, plus `url` for a page — read from the **configured entry** whose id selected it, never from the page the browser view is currently holding, which is honest where it is already reported: `screen.pathOrUrl` and `attempt.pathOrUrl`; absent when no configured entry's page still hashes to the selected asset's id — the check is exact, because a web asset id is a deterministic UUID of its URL, and an entry whose page was edited to another URL no longer produces the id this record carries), `backendId`, `width`, `height` (0 when unknown), `durationMs`, `local` (bool), plus `originalFileName`/`sizeBytes` when the backend reports them; `screen` is what the panel **provably holds** (`type`, `key`, `pathOrUrl`, `engine`, `stage`, `generation`, `sinceMs`, `attemptGeneration`), which changes at a display path's proof point and not at the decision to display — `generation` counts handoffs and `sinceMs` is when one happened (and a video→video rotation counts **two**, because the outgoing player is deleted before the incoming one is created, so the wall really does go blank between them), deliberately *not* the record's own numbers, because an image that loads asynchronously or a clip that prepares first reaches the wall later than it was asked for, and reporting the decision time as the handoff time would date a panel that changed twice ago; and `attempt`, present only while the two differ, is what a display path is **putting up right now**, in the same fields for the file being tried, plus `parked` — true while the panel is not ours to paint (quiet hours, or the Activity paused behind a dialog), which is why that attempt has not landed and is not a stall; and `lastRotationTickAtMs`, the epoch ms of the latest **rotation activity or display request** — a tick that selected something to show, or a rung that tried to display it — which is a loop-liveness diagnostic for a reader of this document and **not** a clock the watchdog reads at all — its liveness readings are `watchdog.mainLoopAlive`/`probeMisses`, counted off main-thread probe acks — and **no longer the clock it escalates on** (the ladder takes the later of `lastDisplayProvenAtMs` and the moment the panel woke, so it reads 0 through quiet hours rather than accusing a frame that is off schedule). The key is named for what it is: it was `lastDisplayAtMs` until this change set, and it never proved a display. It is explicitly **not** proof that content reached the panel: it advances before Glide loads a file and before any frame paints, and an EO2 sat white for 19.8 h with `autoReboot` granted while a timer tick kept refreshing the age measured against it. The clock it escalates on is emitted beside it as `media.lastDisplayProvenAtMs`, stamped only at a display path's proof point, or where a rotation lands on content the view tree confirms is still on the wall. **Read it as the ladder's clock, not as a timestamp of an event**: until the first proof it carries this Activity's own start instant rather than zero, so a frame that has never drawn anything shows a plausible recent number while the watchdog ages it correctly — the pair that distinguishes it from a healthy frame is `media.screen.generation`, which does not move. Inside `/state`, the timestamp that means "the wall changed" is `media.screen.sinceMs`, which moves only when a record is proven onto the panel. The pairs answer different questions: `current` advancing while `screen.generation` does not is a frame that has stopped displaying anything, and an `attempt` that keeps differing from `screen` across an interval is a display that is failing to land — a decision is not a handoff, because Glide keeps the previous bitmap until the new one loads and the platform player keeps the photograph visible until a frame is proven to exist), a `brightness` block (`supported` — whether this panel accepts a brightness value at all, true on both frames; it is **not** a claim that a control exists to change it, which is what `capabilities.brightnessButton` says, and on an EO2 (no button, no sensor) the floor this block reports *is* the brightness, so a level set from the web page is the only input it has; `step` and `floor` — the backlight level the taps or the web `brightness` action put, as an index and as the brightness it means, `persistedStep` — the same number read back out of SharedPreferences, so a `step` that disagrees with `persistedStep` means the level was raised by something that never wrote it down, and **`null` when the store holds nothing or would not answer** — which is the difference between a frame nobody ever adjusted and a frame that lost its level, and both used to read as `0`; `storeState` — `value` / `absent` / `unreadable`, the store answering in its own words right now; `lastKnownGoodStep` (`null` until some read in this process has succeeded) — the fallback an unreadable store is answered with, never the floor; `stepSource` — where `step` came from (`prefs`, `button`, `web`, `lastKnownGood`, `default`), and `authoritative` — whether that was a read or a guess, which decides whether the next step re-reads the store rather than growing the guess; `lastChange` (`from`, `to`, `via`, `atMs`, `durable`) — the last step change this process made and who asked for it, `durable:false` meaning the panel moved and disk did not, so this level is gone at the next boot; `lastLightValue` — the last reading the light-sensor curve used, `applied` — the last value this process **wrote** to the window (-1 before the first apply), and `screenOn` — whether the app believes the screen should be on. Both are intent, and neither is the wall; `hold` is the read-back: `hold.keepScreenOn` (is this window actually flagged `KEEP_SCREEN_ON` right now — i.e. is anyone holding the panel up at all), `hold.wakeLockHeld`, `hold.assertedAtMs` (0 before the first assert) and `hold.repairs` (how many times the flag had to be **added** to a window this process already believed was held — the count that says *the panel went dark by itself*, as opposed to a frame that never came up). An `applied` sitting on the frame's floor next to `keepScreenOn:false` is the signature of a process that started inside a non-quiet minute and never received a screen-on transition to assert the hold on: the display falls to the ROM's standby dim, where a per-window `screenBrightness` does not drive the backlight at all, so the frame looks correctly dimmed from `/state` and dark from the sofa. `KioskWatchdog` re-asserts the hold on such a frame and logs it, paced rather than per-tick, without earning a rung — an unheld panel keeps rotating, keeps acking and keeps its network, so every age-driven signal it emits is honest), an `input` block (`windowFocused` — whether this window holds input focus, the precondition for every keyboard binding; `activityPaused`; `focusedView` — simple class name of the view holding focus, or `none`, and it reads as a text editor if an editor ever keeps focus after the options dialog closes, which is what silences keys while everything else looks healthy; `lastKeyCode`/`lastKeyAtMs` — the last key the window was actually offered, so a keyboard delivering nothing shows as a timestamp that never moves), an `update` block (`state`, `installedVersionCode`, `expectedVersionCode`, `expectedVersionName`, `manifestUrl`, `lastCheckedMs`, `lastError` — suffixed `[TLS gate: NAME]` when the failure was a TLS one, silent when it was not (see [docs/TRUST.md](TRUST.md)) — `attempts`, `stagedSha256` (SHA-256 of the staged APK — **the APK on disk**, not whatever a running check is fetching, which is the point of the pair below it), `fetchingVersionCode`/`fetchingSha256` (the build the current cycle is downloading, `0`/`""` when nothing is in flight; they are kept apart from `expected*` precisely so a process killed mid-check still knows which of the two builds its bytes are), `stagedSource` (`manifest` — the update host fetched this stage and may replace it when it publishes something else; `upload` — an operator put it there through `POST /update` and nothing automatic will ever touch it or delete it; `""` — staged by a build that predates the field, so the frame cannot tell and leaves it alone), `stagedApk{present,bytes,owned}` (`bytes` is the length of **whichever of the two names makes `present` true** — the public copy the installer reads when it exists, otherwise the master, which is what survives a `public-copy-failed` stage or the external-storage directory being cleared under it; and absent when nothing is staged, because `File.length()` answers 0 for a missing file, which is a claim about size rather than about absence. `owned` is false in three cases, and they mean different things: no staged file at all (`present` is false); `IDLE` with bytes on disk, which is an interrupted swap that no state claims and the only one that resolves by itself, because the next launch recovers it into `STAGED` from `expected*` or `fetching*`; and `FAILED`, where a cycle gave up on these bytes and no install will be attempted until a newer manifest replaces them or someone resets. Reading `owned: false` as "awaiting startup recovery" is therefore only right for the middle case. Deliberately not a re-hash, because `/state` is polled and hashing a 30 MB APK on the web thread is the wrong trade), `command`/`commandAgeMs`/`queueDepth`/`workerRunning` — the update queue's own health: what the one update thread is running (`check`, `install`, `reset`, `upload`, `install result`, …) and for how long, how many requests are waiting behind it, and whether that thread is alive. They are here because putting all update work on one thread trades a class of race for one new failure mode — everything update-related waits behind a single item that will not end — and "why did my button do nothing for three minutes" is otherwise unanswerable. `workerRunning: false` with a non-empty `queueDepth` is the state to act on (restart the app); a thread that was never created at all is retried by the next request and resolves within one rotation interval. `installPermissionHeld` (bool — whether the frame holds `INSTALL_PACKAGES`), `installMode` (path the next install dispatch will take: `headless` when that permission is held, else `adbd` when that probe connects — the port answered, which is not a promise it will run `pm install`, else `defer-to-human` — nothing on this frame can install by itself, so an automatic cycle shows nothing and waits), `lastInstallAttempt` (`none`/`headless`/`adbd`/`intent` — which path the most recent install dispatch used), `adbdReachable` (bool, on-demand probe of 127.0.0.1:5555 — a TCP connect inside one second that writes nothing and reads nothing, so it cannot tell adbd from any other listener on that port and cannot see the `A_AUTH` refusal the install path itself would hit: it reports that something holds the port, never that the adb exchange would complete), `loopbackAdbAllowed` (bool — both *Trusted Network* and *Allow the frame to start its own adbd* are on, i.e. whether the app is permitted to open that port at all), `tcpAdbArmedByApp` (bool — adbd is listening because this frame started it; the teardown that closes it runs when the action ends, and a `true` that outlives an install means the next launch will close it), `needsHumanConfirmation` (bool — the staged update is retryable but every silent transport failed, so the page carries a standing notice asking for a click at the frame), `installFiredAtMs` (when an install was last dispatched, 0 when nothing is pending — persisted precisely so a pending install can settle in a process that never fired it)), an `mqtt` block — `configured` and `heldForPanel` always, plus `note` when there is no client; and while a client exists, at that same level and never nested under `client`: `connected`, `suspended`, `uri`, `clientId`, `connectAttempts`, `reconnects`, `connectedAtMs`, `lastMessageAtMs`, `lastError`. Those nine are **absent** — not `false`, `-1` or `""` — for the whole of a quiet window and for a frame with no broker named, because that is exactly when there is no client to describe; `heldForPanel` and `note` are what make "deliberately not dialling" readable against "never configured", a debug-only `debug` block carrying the on-board rows — panel-filtered by the same `DebugBoard.visible` call the overlay renders from, and built from the same panel snapshot as `video`/`media` so one response cannot describe two panels — and a `watchdog` block (`staleMs`/`staleLimitMs` — how long nothing has been **proven** on the panel (not how long since the loop last tried), and when that counts as wedged: it is `0` whenever the app believes the screen should be off, so quiet hours always look healthy, and it is the greater of that age and `downloadInFlightMs`, so a stalled **asset** download can raise it with no display silence at all (an update APK in flight does not: the update path registers no progress listener, and its own `update.*` block is where that shows). The loop's own heartbeat is `media.lastRotationTickAtMs`, and the pair is the diagnosis — proven old while ticked fresh is a frame still choosing assets and painting nothing; for that shape the pixel-level reads are `video.paintSignal`/`painted` and `frameGapMaxMs`; `level`/`lastAction`/`lastActionAtMs` — how far down the recovery ladder this wedge has already gone; `repairAttempts`, `probeMisses`, `stallSnapshots` (how many stall reports this process took — read beside `probeMisses`, because a confirmed wedge and `0` is the one pairing that says the evidence did not get written, as distinct from there having been no wedge), `ticks`; `paused`, `mainLoopAlive`/`mainLoopStallMs` (`mainLoopAlive` is absent until a watchdog exists to ask it — answering `false` before the first probe would claim a main loop that is not advancing; `mainLoopStallMs` is seeded at Activity construction rather than at zero, so the interval between this server binding and the first baseline ack is a short age and not the Unix epoch, which matters because that window reopens on every Activity recreation), `downloadInFlightMs`, `offlineMs`, `autoReboot`, and `nothingToDisplay` — the rotation pool is empty, a catalog pass has **finished** (an empty pool mid-fetch is the question still being asked, and the ladder climbs past the cheap retries on it), and no network is being waited for, which is why `level` can sit on a low rung while `staleMs` keeps climbing: the ladder is holding on purpose, not stopped (see **Self-recovery** below)), a `crash` block (`store`: `count`, `lastAtMs`, `lastVersionCode` — the build whose `mapping-<versionCode>.txt.gz` retraces the newest report — and `totalBytes`; `sources`: per-source startup-harvest outcomes, each `copied` / `empty` / `unchanged` / `budget-exhausted` / `unavailable`, plus `readLogs` `granted`/`denied`), a `diagnostics` block (`store`: `count`, `lastAtMs`, `lastTrigger`, `totalBytes`, `latestIsReboot`, and `lastDispatch` — `""` when the newest report is not a reboot request, the recorded refusal if adbd turned that request down, and `unknown` when nothing was recorded, which is not the same as it having worked; the report store below, and the only route that reads it without opening a body), battery/memory/storage/uptime telemetry — `telemetry.memory` is RAM (`availBytes`/`totalBytes`/`lowMemory`) plus this process's Dalvik heap (`heapUsedBytes`/`heapMaxBytes`), and the sibling `telemetry.storage` is the `/data` partition the media lives on (`totalBytes`/`availBytes`, with `availBytes` the same quantity `MediaCacheManager` measures its 128 MB margin against, and `marginBytes` quoting that floor beside it). The two blocks are spelled out separately because this repo spent months quoting one "~800 MB" figure for both: that number is RAM (`MemTotal` 833868 kB on the EO2), while `/data` measures 4.8 GB. Keys are absent when the read did not answer, never `0` — a partition full of media already reads as `0`; `telemetry.display` is what the platform says about the panel this app draws on (`widthPx`/`heightPx`/`densityDpi`/`density`) — `densityDpi` is the number that explains why one shared layout renders text at two sizes on two boards, an `sp` costing `density × fontScale` px and both of those belonging to the ROM, and it is reported from the frame because only one of the two boards has ever had it read out of a shell (`mode`/`detail`/`enabled`/`bundleSize`/`platformAnchors`/`trustedAnchors`/`nowMs` — `trustedAnchors` appears **only while `mode` is `merged`**, because in `platform-only` the merged figure is either never counted or a set the narrowing guard enumerated and then refused to install, and `platformAnchors` is the count genuinely in force there, a `gates` inventory of the cipher suites this platform offers, and a census of each anchor store — `missingBundleCount` plus at most 12 `missingBundleAnchors` names, because the bundle is a whole distribution's trust list and against a 2013 ROM store nearly all of it is "missing", so the untruncated version was ~110 strings spending a tenth of a diagnostics section's 128 KB to say what one integer says — see [docs/TRUST.md](TRUST.md)); a top-level `font` block (`percent` — the operator's text multiplier, 100 = as designed; `pxPerSp` — what the rule says one `sp` must cost on this frame; `appliedPxPerSp` — what its resources actually report, printed beside the requested value because a scale that was set and never installed otherwise reads identically to one that was never asked for; `romPxPerSp` — what this frame's ROM would have used before anything normalised it, absent until the process has looked; `referenceDensityDpi`, and `store`: `value`/`absent`/`invalid`/`unreadable` — the same three-way honesty as the backlight level's `stepSource`); and a `video` block on **every** build (it used to be debug-only, which meant a release frame showing a black panel could not say whether any pixel had ever reached it): `onScreen` — whether a clip is on the panel at all, which is the question this block used to be unable to ask — and `showing` (`image`/`video`/`web`, or `none` before the first display of the session), then `engine`: the compositor being reported — the clip's own engine while a clip is on the panel, the frame's live controller otherwise, and the same string that decides `paintSignal`, so the two can never name different engines after a handover. It is what the field formerly named `active` reported, under a name that made "a clip is playing on MediaPlayer" and "a photograph has been up for an hour" one sentence; `onScreen` is what separates them now. Renamed rather than added alongside, because the old name was the bug. Then `preferTsPlayer`, `tsAvailable` and `tsSupported` — whether the engine is permitted here at all, false on every EO1 — and a `tsGate` object carrying every input to that decision so the answer can be reconstructed rather than inferred: `silicon` (`amlogic` when `Build.HARDWARE`/`Build.BOARD`/`ro.board.platform` say so, otherwise `unknown` — never a claim of "not Amlogic", see [TSPLAYER.md](TSPLAYER.md)), `modelProfile` (`EO1`/`EO2`/`generic`), `modelAllows`, `decidedBy` (which axis answered), `buildFlag` (`USE_TSPLAYER`) and `libraryLoaded`. Amlogic silicon can permit; it cannot forbid, so an unrecognised board defers to its model profile and keeps its engine — whether this board's silicon has an Amlogic player at all, false on every EO1, and the reason `tsLoadError` is **absent** rather than empty on those frames: on hardware the player was not written for, the app never attempts the load, so there is no linker error to quote, and `tsSupported: false` with `device.platform: "EO1"` is the complete answer. If a frame ever reports `tsLoadError` while `tsSupported` is false, detection went wrong — check `Build` strings, not the ROM's library path. `tsLoadError` itself appears when the native library failed to load — the reason the frame lost its preferred engine, which logcat only ever held for ~13 minutes — and `paintSignal`, a property of the controller class rather than of playback, so it is reported whatever the panel holds.
`playerImpl` is a frame fact for the same reason and sits beside it: it is which media stack the ROM chose
(read once at startup from `media.stagefright.use-nuplayer`, `unknown` when the platform would not say), and
together with the clip's `audioTrack` (`yes`/`none`/`unread`) it is what makes a `pos=0` display failure
attributable — and it takes both to say anything, because on the default 4.4 player the reported position is
the last *video* sample **only while the video stream is still running**: `AwesomePlayer::getPosition` answers
a pending seek with its target, answers the video timestamp while video runs, and switches to the audio
player's clock once video has reached end of stream (which is also the state a video track whose *first* read
failed lands in). So a zero with `audio=none` is a sharp statement about the video stream; a zero with
`audio=yes` is two faults sharing one number; and neither is ever "the codec produced no sample", since a
file's first sample normally carries `t=0`. On the other media stack the value is an extrapolation from an
anchor that the audio sink owns whenever the file has audio, and a never-established anchor prints the same 0
as an anchor at media time 0. `NoFrameEvidence` owns the table — nine shapes, because a zero splits three ways
on each player and a fourth on a ROM that will not say — and the `displayFailure` line ends with its clause.
One more caveat for the on-demand `durationMs`/`positionMs` pair this file points at as the coarse media-clock
answer: read it outside a seek, because the framework's own seek cache answers the requested target from
either stack, and this app issues a `seekTo(0)` of its own in the freeze rung. **Everything after that point in this block is a measurement of one clip and is emitted only while `onScreen` is true**; a frame displaying a photograph reports no `path`, no `codec`, no `width`, no `fpsMilli`, no `bitRateBps`, no `durationMs`, no `audioTrack`, and no `loopPerf` — those fields used to be emitted always, out of fields that only a video display wrote and nothing cleared, which is how a frame showing a still image for a week kept describing the last clip it had played. The fields left out are left out rather than zeroed or set to `null`, because a placeholder is a value a later reader can mistake for a measurement and an absent key cannot be. `panelShape`, `frameOrientation`, `tsGate` and the debug-only `tsFallbacks` stay on every response for the same reason the gate is not applied to them: they describe the frame (`playbackRate*` does not — see below), and `panelShape: "unmeasured"` in particular is the only thing that distinguishes a working aspect rule from a dark one — which would be precisely the case hidden by gating it on a clip being up. So: `path` and `stage` (`ORIGINAL`/`ORIGINAL_REPLAY`/`FALLBACK`) for the attempt in progress, the only pair on the frame that tells an original apart from the server's encode of the same clip and therefore whether the ladder descended; and on an engine that has a paint signal (the MediaPlayer path) `painted` plus `lastFrameAgeMs` (milliseconds since the last buffer reached the draw pass, measured on the uptime clock and −1 when no frame has composited since this data source was set — never a wall-clock age, because on a frame that runs no time sync a corrected clock would print an enormous age for a picture that was moving) — which is what "accepted the bytes, rendered nothing" looks like from across a room, and why `painted` is omitted rather than asserted for TsPlayer, whose `.so` offers no per-frame proof; `frameGapMs` and `frameGapMaxMs` sit beside them on the same gating: `frameGapMs` is the interval between the two most recent buffers that reached a draw pass, `frameGapMaxMs` the worst such interval since this data source was set — and the pair always satisfies `frameGapMaxMs >= frameGapMs` (or `-1`), including while the compositor is updating under a reader: both numbers are published together in one atomic value, so a response can never quote a latest above its own worst. `-1` means no record and never smooth — two frames is the minimum that produces a number at all — and they are deliberately NOT behind the debug gate, because the interval they exist to catch happens on shipped builds. Read them for what they can say: a wide value is evidence nothing arrived, a narrow one is not evidence the picture changed, since a decoder re-queuing one frame looks exactly like steady playback. Both describe the clip this block is reporting and nothing else — they are omitted while `onScreen` is false and whenever the report's snapshot no longer owns the live player (the same staleness re-check that drops `durationMs` and `positionMs`), and the tracker is cleared when the player is pointed at a new file, so a frame showing a photograph reports neither field rather than its predecessor's numbers. TsPlayer reports neither as well, for the same reason it reports no `painted`: on that engine there is no per-frame signal to take intervals from, so the response omits them where its controller would answer `-1`. Within one clip, the maximum does outlive its own painting — once buffers stop arriving both numbers sit where they were, which is why an unchanged `frameGapMaxMs` beside a climbing `lastFrameAgeMs` is a stalled clip while the same unchanged maximum beside a young one is a frame that is merely between draws. `renderSilent` for the clip on the panel — emitted whether or not it is in that category, so a reader can tell "checked and clear" from "not answered" — plus `codec` (the `stsd` fourcc the header probe read), `rotation`, `width` and `height` (`frameOrientation` and **`panelShape`** belong to this list only as the pair the aspect decision was made against; both are frame facts and are emitted on every response, as said above). `panelShape` is the panel's measured viewport in layout pixels (`1080x1920` on a portrait-hung EO2, `unmeasured` before the first layout), and it is the value the aspect rule actually compared against, which is why it is reported next to the orientation word derived from it rather than replaced by it: an operator asking "is the native-aspect rule live on this frame, or is the panel unmeasurable so every clip silently kept TsPlayer?" cannot be answered from `frameOrientation` at all, because a dark rule and a working one look identical in every other field. `fpsMilli`, `avgFrameBytes`/`peakFrameBytes`/`bitRateBps`, `macroblocksPerSecond`, `fileDurationMs`, `durationMs`/`positionMs` — all of them only while a clip is what the panel holds. Each of them is **absent as well when it was never measured**: the panel record carries two in-band "unknown" values depending on which route fed it — `-1` from `PanelDisplay.ClipFacts.UNKNOWN` for a header that was never read, `0` from `VideoHeaderProbe` for a size it could not parse — and both now suppress the key instead of printing a sentinel that a ceiling comparison reads as a passing clip. `macroblocksPerSecond` is derived, so it appears only when all three of its inputs did, and `rotation` is the one number where `0` is itself the reading (an upright display matrix). `media.current`'s `width`/`height` keep their documented `0 when unknown`: they are catalog fields carried on the asset record, not header measurements, and the two keys do not report the same thing. Debug builds add `tsFallbacks`, a cumulative count of engine handovers this process has made and so genuinely a frame fact, and loop telemetry, which describes **the engine compositing that clip** and appears only for a clip, named by `loopPerf.engine`. The rate-window samples (`playbackRate*`) that used to sit in that list are gone with their sampler: the value was computed from a `getCurrentPosition()` taken every 2 s on the main looper, and on a board with one compositing plane that call is a stall source rather than a probe (AGENTS.md, "nothing polls the player while a clip plays"). The keys are absent rather than kept — a frozen `playbackRateX100: 100` reads as realtime, which is the `video.generation` mistake this file has already recorded once — and the coarse media-clock answer, when one is needed, is the on-demand `durationMs`/`positionMs` pair taken on a web worker. TsPlayer contributes generation, error count, surface/loop state and its native `.so` timings — **read that sentence narrowly, because most of it stopped being true on 2026-09-27.** `ee409ef` moved TsPlayer looping into the `.so` and deleted the per-duration Java restart that measured `generation`, `restartLatencyMs`, `restartToPlayingMs`, `endToPlayingMs`, `loopCycleMs` and `posAtTriggerMs`; the writer went away and the fields, getters and `/state` keys stayed, so each was a constant `0` or `-1` for six weeks — `0` being indistinguishable from "never passed the loop point" and `-1` from "not measured yet", which is how a dead field survives review. They are now **removed from the document**, not annotated: a key that cannot change is not telemetry. Still emitted, still written: `createPlayerMs`, `setSurfaceMs`, `startMs`, `restartMethod`, `errors`, `playerCreated`, `surfaceReady`, `recreatingForLoop` — with two caveats worth knowing. `errors` is a lifetime total on one reused view, never reset across an asset handoff, so it is a frame fact printed among clip facts; and `recreatingForLoop` now answers from `awaitingSurfaceForStart`, since the recreate flag it was named for no longer has a writer, so read it as "waiting on the surface to start", not "in a Java recreate". The platform player contributes **`manualLoopRestarts`** and **`manualLoopCycleMs`**, which count only the restarts *this app* issues (`onVideoEnd`, or the position watchdog's seam) — with `setLooping(true)` the platform player loops without any callback, so **a clip looping perfectly reads 0 / -1 here forever, and that is not a stall**. Liveness on that engine is `painted` and `frameGapMs`. They are named `manual*` rather than reusing TsPlayer's `loopCycleMs` key precisely because the two are different measurements; a rising `manualLoopRestarts` alongside a `manualLoopCycleMs` far below the clip's duration is the seam firing twice. They used to be read off the TsPlayer view unconditionally, so a MediaPlayer clip reported a hidden view's numbers, and `path` was read from the same place — which meant a frame on the fallback engine named the last file the *other* engine had played. That was the **engine** axis, and the block was fixed along it once already; the **asset-type** axis was the same bug one step further out and went unnoticed far longer, because nothing in the document could even ask whether a clip was on screen. The answer is not a gate at each of twenty fields but one value — `PanelDisplay`, written by `MainActivity.setPanelAttempt` for the attempt in progress and by `panelNowProven`/`reprovePanel` for what is proven on the wall — that holds clip measurements in a field only a video record can have, built by `VideoStateJson` so the rule is testable instead of merely stated; see the **Reporting** bullet in AGENTS.md. The diagnostics report's section 1 carries the same distinction in text: `video engine:` names the frame's default on every launch, `on screen:` names what the panel holds, and the `active video:` line is written only while it holds a clip |
| `/state?skip=<names>` | GET | ungated | The same document with named **top-level blocks left out** — a comma-separated **denylist** (`StateFilter`), so `?skip=trust,crash,diagnostics,debug` is the page's polled form. Unknown names are ignored rather than answered `400`, and an absent, blank or wholly-unrecognised value means **skip nothing**: a client bug degrades to the heavier whole document, never to a page with holes in it. Case and whitespace are tolerated. The **guarded set is exactly the blocks `MainActivity.buildStateJson` puts behind `filter.want(...)`** — `update`, `mqtt`, `watchdog`, `crash`, `trust`, `font`, `diagnostics`, `telemetry`, `video`, `debug` — because those are the ones whose construction reaches past this Activity's own fields: an anchor census and a cipher-suite enumeration (`trust`), a directory listing (`crash`, `diagnostics`), the live player read (`video`), a map copy under the board's monitor (`debug`), a `DeviceTelemetry` snapshot of RAM, disk and uptime (`telemetry`), the update manager's state under its own lock (`update`), Paho's counters (`mqtt`), the watchdog's (`watchdog`), and a SharedPreferences read (`font`). Every one of them is skipped **outside** its own construction. `debug` is guarded twice over: it is also debug-build-only, so on a release frame it is absent whatever `skip` says. Everything else in the document is built from plain field reads and is **always present**, denylist or not — `device`, `capabilities`, `app`, `brightness`, `config`, `network`, `media` (with its `screen` and `attempt` sub-blocks) and `input` — which is why the parameter could not honestly be called `only=`. That asymmetry is exactly why the parameter is a denylist and not an allowlist: see **The UI itself**. A new block that touches anything outside this Activity's own memory has to carry the same guard, and forgetting it costs a few wasted bytes in a poll rather than hiding an answer |
| `/logs` | GET | ungated | The shell, opening on the **Diagnostics** tab (`app.js` picks the view from `location.pathname`, so a bookmark lands where it always did). Its **Follow** box tails `/log.json` every 5 s; **More lines** raises the count, and the on-disk half is `/log/file` below |
| `/log.json?lines=N` | GET | ungated | JSON array of in-memory log events (ring buffer, up to 500 retained) |
| `/log/file?lines=N` | GET | ungated | Tail of the on-disk rolling log (`filesDir/eo1-app.log`, rotated at 256 KB) — **the live half only, by design**: `AppLogger.tailFile` holds the monitor every log write holds and reads the file whole, so it is not the route for reaching the rotated half. A diagnostics report reads both; see *The log section states its own window* below |
| `/crashes` | GET | ungated | The shell, on the **Diagnostics** tab: its Crash reports card lists `/crash.json` and gives **Read** / **Save** / **Delete** per row, naming the `mapping-<versionCode>.txt.gz` a release trace needs |
| `/crash.json` | GET | ungated | JSON array of the same listing (`name`, `kind`, `epochMillis`, `versionCode`, `exception`, `size`, `lastModified`) |
| `/crash/<name>` | GET | ungated | Streams one crash report as plain text |
| `/crash/<name>/delete` | DELETE / POST | **same origin** | Deletes one crash report (retention pruning is separate and automatic) |
| `/reports` | GET | ungated | The shell, on the **Diagnostics** tab: its Diagnostics reports card lists `/reports.json` — what the frame wrote about its own state — with **Read** / **Save** / **Delete** per row and **Capture now** above them |
| `/reports.json` | GET | ungated | JSON array of the same listing (`name`, `trigger`, `epochMillis`, `seq`, `versionCode`, `reason`, `size`, `lastModified`, `url`) — name fields plus each file's one-line `Reason` from its header, like `/crash.json`; nothing else of the body is read, and `/state`'s summary reads no file at all |
| `/reports/capture` | POST | **same origin** | Run one capture now (trigger `manual`) and answer with the file it wrote. Deliberately not token-gated — the flag that would carry the token can only be switched on at the dead frame's own screen, which is the situation the button exists for. Single-flighted and spaced by `CAPTURE_SPACING_MS` (30 s), so a page reload loop cannot mint reports |
| `/report/<name>` | GET | ungated | Streams one diagnostics report (plain text; the store is name-guarded the same way `/crash/` is) |
| `/report/<name>/delete` | DELETE / POST | **same origin** | Deletes one diagnostics report (retention is separate and automatic) |
| `/files` | GET | ungated | JSON list of uploaded files (`name`, `size`, `lastModified`) — this lists what is **on disk**, not what is in the rotation; a frame with no `local` backend entry lists its uploads here normally while never showing one of them (see **Uploads and rotation**) |
| `/files/<name>` | GET | ungated | Streams an uploaded file. The inline/attach decision is `serveMedia()`, the one method this route and `GET /cache/<name>` both call, so it cannot be made one way for uploads and another for cache artifacts (see **Inline, sniffing and `nosniff`** below). **Inline only for the types a browser cannot turn into a document** — whatever `contentTypeFor()` maps to `image/*`, `video/*` or `text/*` (that is: `.jpg`/`.jpeg`/`.png`/`.gif`/`.webp`, `.mp4`/`.m4v`/`.mov`/`.mkv`/`.ts`/`.webm`, `.txt`) is served with no `Content-Disposition`, so the Files tab's **Preview** and **Read** and the *Last uploaded* card work; **everything else keeps `Content-Disposition: attachment`**, as does any file when the request carries `?dl=1` (what the page's **Save** buttons send). Nothing about the bytes changes between the two forms. The restriction, and why inline is a capability rather than a convenience: `POST /upload` is ungated by design, the stored name is whatever the uploader typed, and an extension this map does not know — including no extension at all — arrives as `application/octet-stream`, which is the one type a browser will **sniff** into something executable. Served inline, an uploaded file would then be script running at the frame's own origin: the origin the configuration token sits in (`localStorage`), the origin whose `Origin` header passes `configWriteAllowed()` on every write, and the origin that can reach every ungated route. Attaching those bytes keeps them unrenderable there, and `X-Content-Type-Options: nosniff` — on **every** response from this server, not just this route — is the second gate under it. See **Inline, sniffing and `nosniff`** below |
| `/files/<name>/delete` | DELETE / POST | **same origin** | Deletes an uploaded file. This route used to be the one destructive route with neither a token nor a provenance check; it now asks `configWriteAllowed()` exactly as the two evidence deletes do, and a headerless client (curl, a script) still passes, as it does there — see **Same-origin** below |
| `/cache/<name>` | GET | **Trusted Network + token** | Streams one artifact **already in this generation's media cache** — the only way to see the bytes of anything the frame fetched rather than what an operator uploaded, because `/files/` is the upload store and no route lists or serves `getCacheDir()`. What bounds it is `MediaManager.cachedMediaFile()`, and it is bounded twice, neither bound invented for this route: the name must satisfy `MediaCacheManager.isOwnedMediaCacheName` — the same existence-free ownership test eviction and privacy deletion already use — a run of hex and dashes of at least eight characters, an optional `_fb` fallback marker, then either a short extension or the `_eo1.mp4`/`_eo1.jpg` suffix (`MediaCacheManager.MEDIA_CACHE_NAME` is the pattern; it is hex-only, so a name **cannot carry a slash or a `..`** and there is no name to escape *into* a path) — and the file must already be a file inside the published `mediaCacheDir`, the directory test `removeFromCache` applies before it unlinks anything. Before the first rotation no directory is published, so everything answers 404. **Nothing is fetched from a backend to answer a miss** (it says `not in the media cache`): a page that is only looking must not be able to spend the frame's data, its time, or one of its three worker threads waiting on a network, and no asset key is resolved here — the name is the whole request. **Read-only per name**: there is deliberately no `/cache/<name>/delete`, because a deletion path named for one file would be a second answer — per asset, with no owner — to "what may be unlinked here". The store does have one whole-store clear (`POST /cache/clear`, the next row), and it is not that second answer: it unlinks through the same `removeFromCache` whose ownership test this row is describing, so the test stays one. Serving goes through the same `serveMedia()` as `/files/<name>`, so the inline rule is identical for both: inline for `image/*`, `video/*`, `text/*`, `attachment` for anything else and for any `?dl=1` — which has a real consequence here, because a cached artifact keeps the asset's own extension and an original named `.heic`/`.avif`/`.cr2` maps to `application/octet-stream` and therefore **attaches**, where an `<img>` can render nothing (see **Preview** below). A download's in-flight part file (`<name>.part-<n>`) is not an owned cache name and answers 404: half a file shown as a preview reads as corrupt media rather than as a transfer |
| `/cache/clear?token=<t>` | POST | **Trusted Network + token + same origin** | Frees the whole media cache: every artifact **this frame fetched** — Immich/Flickr originals and the `_fb` server transcodes it descended to — with their `.sha1` sidecars. What it never deletes is what the operator uploaded (`filesDir/uploaded`, see **Uploads and rotation**), the crash and diagnostics stores, `filesDir/updates`, `configuration.json` or SharedPreferences. The walk is bounded to the activity's cache directory (`getCacheDir()`, which exists before the first rotation publishes `mediaCacheDir`) and is a walk over `MediaCacheManager.isOwnedMediaCacheName`, with every file removed by `MediaManager.removeFromCache` — the same ownership test eviction and the privacy deletion already apply — so it adds no second answer to "what may be unlinked here"; a foreign name sitting in the cache directory is refused and not counted. A download's in-flight `<name>.part-<n>` is deliberately outside that pattern, so eviction never picks a half-written transfer as a victim, but a whole-store clear takes it anyway: a part is owned when the media name it streams toward is owned, and a registered part whose file has not been created yet is unregistered through the same path. The clear also bumps a generation that each acquisition reads at the start, and the swap refuses its final rename when the generation has moved — so a transfer that was streaming when you pressed the button fails with a caused download failure instead of renaming its bytes into the cache after the purge. Answers `{"ok":true,"removed":<n>}`, where `removed` counts every file actually gone, owned `.sha1` sidecars included — an orphan sidecar (no media file beside it) is a target too, and a sidecar that survives its unlink, like any other file, makes the route answer 500 rather than a successful purge with something left on disk. A second clear while one is running is refused rather than queued on `downloadMutex`: a clear occupies one of the server's three worker threads synchronously, and three parked clears would take `/state` and `update-reset` down with them. Otherwise synchronous, because the work is a bounded walk of unlinks — exactly like `POST /forget` — and the count is the whole product of the call. The frame re-downloads whatever the next rotation needs; reach for this on a full disk, not to fix a playback fault. The page shows it as **Clear cache** on the **Diagnostics** tab |
| `/upload` | POST | ungated | `multipart/form-data` upload; stored in `filesDir/uploaded/`. Caps: 512 MB per file part (`MAX_UPLOAD_BYTES`), 2 GB per request (`MAX_UPLOAD_TOTAL_BYTES`), 32 parts (`MAX_UPLOAD_PARTS`) — and a request that breaches any of them lands **zero** files, not a partial batch (see **Uploads and rotation**). Those are properties of *this route*: the page no longer sends a multi-file batch that could breach them, but a route is not a client, so the caps stay enforced and are reported by `/boot` rather than copied into the script. `multipart/form-data` is a CORS-simple content type and this route checks no header at all, so a form auto-submitted from any page the frame's own kiosk WebView ever renders can write files here |
| `/update?token=<t>` | POST | **Trusted Network + token + same origin** | `multipart/form-data` upload of a single APK file (100 MB cap — `UpdateManifest.MAX_APK_BYTES`), staged as a self-update instead of added to the rotation pool. The APK is verified with the same gates as the self-update download path: SHA-256, JAR signature against the installed app's signing certificate (pure-Java `ApkSignatureVerifier`), and a strictly newer `versionCode` read from the APK's binary manifest. On success it lands in `filesDir/updates/` as the staged update (state `STAGED`) — **never auto-installed**. The JSON response carries the computed `sha256` so the user can check it against the published release before firing `install-staged`; the page shows it and offers **Install on the frame** / **Discard staged** / **Check for updates** on the Settings tab's staged card (a page reload re-shows it from `/state`). What it does *not* do is hand the stage to the update host: an APK staged this way is recorded as `stagedSource: upload`, and a later manifest that disagrees never replaces it — only installing it or `update-reset` ends it. **The request blocks until the update worker reaches it**, which on a frame that happens to be checking is however long that takes — the APK is moved to a name the update path owns first, so the wait cannot lose your file, and a response of `reason: "staging-queued"` means the staging is still queued or running rather than refused — the wait expired, the upload did not. `/state` reports the **current stage**, not the verdict on your upload: when the file you sent is rejected and a different APK is already staged, the state goes back to that stage with its previous `lastError` and your rejection is recorded only in `/logs` — so an unchanged `stagedApk` after a `staging-queued` answer is not evidence that the upload succeeded, and `/logs` is where its outcome is. The `reason` field is the contract: `staging-queued` means verification and staging are still ahead of you and the verdict — success, or one of the rejection causes such as a bad signature or an old `versionCode` — appears in `/logs` and in `/state`; any other reason is the final answer for that request stop. See [UPDATING.md](UPDATING.md), "One thread runs all of it" |
| `/control?action=<a>[&code=<n>][&level=<n>][&asset=<key>]` | GET / POST | ungated (per-action method and build gates, below) | Fires a hardware-key action (below); `keyevent` (debug builds only) and `watchdog` (debug builds only) additionally require POST and read the `code`/`level` param, `brightness` requires POST on every build, and `show` (debug builds only) reads `asset` |
| `/config?token=<t>` | GET | **Trusted Network + token** | Full device configuration JSON, credentials included |
| `/config?token=<t>` | POST | **Trusted Network + token + same origin** | Applies the request body (≤ 512 KB JSON) as the new device configuration: parsed, normalized, written to `filesDir/configuration.json`, live config replaced, time zone re-applied, rotation restarted. `{"ok":false,"msg":...}` on validation failure (config unchanged) |
| `/config/download?token=<t>` | GET | **Trusted Network + token** | Streams the configuration as a `configuration.json` attachment (same document as `POST /config` writes, legacy mirror fields included) |
| `/config/import?token=<t>` | POST | **Trusted Network + token + same origin** | Same as `POST /config`; the web UI's file-picker import path |
| `/devicename?token=<t>` | POST | **Trusted Network + token + same origin** | Replaces this frame's **device name** — the operator's free-form label ("Kitchen") — from the raw request body, so the name never appears in a query string or a logged request line. Capped at 512 bytes, then sanitised (control characters dropped, trimmed, ≤ 64 chars / ≤ 128 UTF-8 bytes); an empty body clears it. The JSON response echoes the name actually stored, so a shortening is visible instead of silent. Stored in the app's default SharedPreferences under `device_name`, **not** in `configuration.json`: exporting, importing or hand-editing a configuration cannot relabel another frame, and this write leaves the running rotation and schedule alone. Surfaced in the page header and `<title>`, in the frame's debug overlay, and as `/state`'s `device.name` |
| `/fontscale?token=<t>` | POST | **Trusted Network + token + same origin** | Sets this frame's **text multiplier** from the request body (≤ 64 bytes): a multiplier (`1.25`, `0.5`, optional trailing `x`/`*`) or the same range as a percentage with a trailing `%` (`125%`), from 0.25 to 4.0. It scales **every** text size this frame draws — debug board, now-playing banner, options dialog, framework widgets inside them — and the frame's own display updates immediately, no restart; a settings dialog left *open* across the change keeps the pixels its already-inflated views hold until its pages next inflate. The section prints the **measured** cost of one `sp` (that frame's own `scaledDensity`), naming the asked-for number only where the two disagree, so a scale the platform refused cannot be reported as a change that landed. The response JSON deliberately carries no measured number: the apply is posted to the UI thread, so a read taken beside it on a web worker describes the instant, not the change. A bare `150` is **refused**, not read as 150%: that is the one spelling in which the two units are indistinguishable at a keyboard and a factor-of-100 error fills the panel. Out-of-range or unparseable answers 400 naming both accepted forms; nothing is clamped, because a frame rendering at 4x is a frame doing what nobody asked. Stored in the app's default SharedPreferences under `font_scale_percent` (written with `commit()`), **not** in `configuration.json` — what it corrects is what *this* ROM reports about its own panel, so importing a configuration must not resize another frame's text. The response echoes `percent` **in effect** beside `requestedPercent`, so a refusal is visible instead of a wall that did not move. Surfaced on the page's **Settings** tab (**Text size**), as a `font scale` line on the debug board, and as `/state`'s `font` block |
| `/forget?token=<t>&backend=<id>[&asset=<key>]` | POST | **Trusted Network + token + same origin** | Honours a Flickr owner's removal request: the named backend stops showing that asset (or everything it has ever listed, when `asset` is omitted) and stops fetching it, durably — the mark is persisted under `filesDir/backends/flickr/` and is exempt from the retention ledger's own cap, because a forgotten entry that aged out of the file would let the photo back in on the next catalog build. Answers `{"forgotten":N}` so an operator can tell "done" from "this backend has no such obligation". A bare cache delete would be the worse-than-nothing answer: the listing still describes the photo, so the next rotation re-downloads it — see **Removal requests** below |
| `/health` | any | ungated | `ok`. Its handler is the one case in `dispatch()` with **no method check at all** (it falls straight through to the `case "health":` body), so unlike every other route — which answers 405 to a verb it does not implement — `/health` answers `ok` to GET, POST, PUT, DELETE or HEAD alike. HEAD gets a body it cannot use; that is what the code does |

`/control` actions mirror the hardware buttons (`EventManager`):

| action | hardware equivalent | effect |
|---|---|---|
| `next` | space / PS4 circle | show next asset in the rotation |
| `show?asset=<backendId>:<assetId>` | — (**debug builds only**) | Display **one chosen rotation asset now** instead of hoping the shuffle lands on it: the named record is swapped to the head of the pool and the next tick displays it, so it goes down the ordinary rotation path with the whole ladder applied — original bytes, the other player engine, backend fallback, incompatible tagging — exactly as an unprompted rotation of that asset would. `<backendId>` is one of `config.backends[].id` (`immich-1`, `local`, `web-1`); `<assetId>` is the id that backend reports for the asset (Immich's own asset UUID; for `local` and `web`, a deterministic UUID derived from the file name or page URL), so the dependable way to get a key is to read `/state`'s `media.current.key` off a frame that is already showing the asset in question. An empty key, or one this generation's pool does not hold, answers `fired:false`; before the first rotation there is no pool to check against, so such a request is accepted and the miss is reported in `/logs` instead. Like `next`, nothing is displayed while quiet hours have the panel off — turn it on with `?action=screen` first, and a request made while the panel is dark is dropped rather than left pending until it wakes |
| `screen` | top button | toggle screen on/off |
| `brightness` | back button | raise the backlight level one step, **on either platform**. **POST only** — it is the one action whose effect outlives the request, so a drive-by `GET` would park the frame on its floor. Eight steps from 0.3 to 1.0; past the top it wraps to 0.3, which is a destination an operator reaches by pressing again, not a reset: every step change records its actor in `/state` and in `eo1-app.log`. The level is the *floor* the ambient-light curve lifts from, and on an EO2 — which has no sensor — it is simply the brightness. This is the only way to change it there: the EO2 has no brightness button, and on the EO1 the same step is the BACK tap. Written with `commit()`, so it survives a restart, an update install, a reboot and a crash in the second after the tap. A press is also a **wake-up**: it asserts the display hold (`/state`'s `hold`) and reveals what quiet hours hid, so on a frame whose panel had drifted into the ROM's standby dim it is the one control that changes what you see — which is why this action, unlike `next`, is worth pressing even when the number already looks right |
| `config` | C | open the app configuration dialog |
| `settings` | S | open system settings |
| `update-site` | U | open the GitHub releases page |
| `check-updates` | top + back | fetch the manifest and act on it. This runs **even while an update is already staged**, which it did not used to: a stage the host produced is re-compared against what the host now publishes, and a newer `versionCode` — or the same code built from different bytes — is fetched, put through all four gates, and only then replaces the stage. A stage sourced from `POST /update` (or from before `stagedSource` existed) is left exactly where the operator put it, and the run says so in `/logs` instead of quietly doing nothing |
| `install-staged` | — | install a staged self-update. This is the only thing that puts the confirmation dialog on the frame's screen: it is an explicit request, so it turns the panel on first and no relaunch alarm is armed over it. With a working silent transport it just installs, dialog-free |
| `update-reset` | — | drop the staged update files and reset the update state. Queued, not applied underneath whatever is running: the button is answered at once, and it takes effect after the current item has committed what it was going to commit — though a download still in progress is asked to stand aside at its next chunk rather than finish transferring bytes you have just discarded. A reset never deletes an upload that is still queued, because those bytes are on their way rather than on the frame. `command`, `commandAgeMs` and `queueDepth` in `/state` show what the update thread is busy with while the button looks ignored |
| `keyevent?code=<n>` | — (admin/debug; **debug builds only**, POST only) | inject an arbitrary key press via `Instrumentation.sendKeyDownUpSync`; `code` must parse to an int in 0…65535. Lets you try keycodes (e.g. `26` POWER, `223` SLEEP, `132` F2) on a device without ADB. The page's Settings tab shows a **Send key** form with quick-fill buttons, inside an Admin card the page hides entirely on a release build. |
| `watchdog?level=<1..5>` | — (**debug builds only**, POST only) | run one rung of the kiosk watchdog ladder immediately, as if its threshold had been reached: 1 force a rotation, 2 redraw the current asset, 3 Wi-Fi repair through adbd, 4 restart the app process, 5 reboot the device (rung 5 still respects the *Reboot the frame* option and only reboots when it is on). The way to prove a rung works without waiting for a wedge. **A missing or unparseable `level` is not an error: it silently runs rung 1 and reports success** — see below. |

All actions are posted to the UI thread — except `keyevent`, which is injected directly on the
web worker thread (`sendKeyDownUpSync` posts to the UI looper and would deadlock if posted
to it), and `watchdog`, which runs on the web worker thread precisely so it can still act when
the UI thread is the thing that is stuck (each rung dispatches to whatever thread owns the work).
`show` is posted like the rest: it only parks an asset key on the media layer and then drives the
same rotation tick `next` does, which is why it adds no display path of its own.
`keyevent` and `watchdog` are debug-build-only admin actions that additionally require POST: a
release build refuses them entirely, and the method gate blocks the cross-origin `GET`
drive-by. `brightness` requires POST on **every** build without being admin-only, because it is the
one action whose effect outlives the request: it walks the eight-step backlight cycle and stores the
result, so a stray `GET` from any page anyone opens would leave a frame parked on its 0.3 floor
permanently. POST-only is **not** CSRF protection by itself — `/control` reads its parameters
from the URL query string, so a page the user visits could still auto-submit a plain `POST`
form and reach the action; real CSRF resistance would need additional
checks (an `Origin`/`Referer` validation, a non-simple content type, or a per-session
token). `/control` deliberately has none of those — it remains credential-free plain HTTP
by design (trusted LAN only) — so the security boundary is the trusted-LAN assumption plus
the debug-build gate on the admin actions, not hardening against hostile pages; the method gate on
`brightness` only removes the drive-by, it does not restrict who may act. `show` is
debug-build-only as well, but
stays `GET`-able, because naming which of its own rotation assets a frame displays adds no power a
drive-by `?action=next` does not already have. `keyevent`/`watchdog` on a release
build or via GET, `brightness` via GET, `show` on a release build or with a key the current pool
does not hold, an
unknown action, or a `keyevent` whose `code` does not parse or falls outside 0…65535 returns
`{"ok":false,"fired":false}`.

**`watchdog` is the exception, and it fails silently rather than honestly.** `MainActivity.control`
catches the `NumberFormatException` from parsing `level` and falls back to
`KioskWatchdog.LEVEL_FORCE_ROTATION`, so `POST /control?action=watchdog` with **no** `level`
parameter, an empty one, or a non-numeric one runs rung 1 — force a rotation — and answers
`{"ok":true,"fired":true}`. Only a level that *parses* and
lands outside 1…5 is refused. There is no response field that distinguishes the rung you asked for
from the rung you got, so always send `level` explicitly.

### Preview: the wall, at its own pixels

The **Preview** tab answers one question the other five could not: *what is on that wall right now, and
what does the frame think about it* — a photograph on the panel and its `video` block were two different
reads, and reading them side by side from `/state` by hand is what this replaces.

- **It shows what the panel provably holds**, then — only while the two differ — what a display path is
  putting up, and only as a last resort what rotation selected. That order is the `media.screen` /
  `media.attempt` / `media.current` order of `/state`, and the tab says in words which of the three the
  picture came from, because "selected" is a decision rather than a picture. A parked attempt (quiet
  hours, or the options dialog in front) is named as parked rather than as a stall.
- **It asks the frame for nothing it does not already have.** The media URL is built from the record's
  own path: a path in the upload store goes to `/files/<name>`, anything else to `/cache/<name>`. No
  route here resolves an asset key or fetches from Immich or Flickr, so a page that is only looking
  cannot spend the frame's data, its time, or a worker thread waiting on a network.
- **It prints no fact the app did not already publish.** Every row is a key `/state` emits — asset
  identity, the byte path and its `stage`, the header probe's measurements (`codec`, coded size, `fpsMilli`,
  `bitRateBps`, `macroblocksPerSecond`, both durations, `audioTrack`), the paint and frame-gap evidence,
  and every input to the TsPlayer gate. Nothing was added to the asset record or to `/state` to fill a
  card: a field the app does not decide with has no business being displayed, and printing one would
  start a second source of truth about one display. Where two keys disagree the tab shows the pair rather
  than resolving it — the **Name and stage disagree** line appears when the path carries `_fb` while the
  record's `stage` says `ORIGINAL`, which is a thing worth seeing and not a verdict this page is
  qualified to hand down.
- **An image loads itself; a clip waits for *Load video preview*.** Not caution — capacity.
  `WebServer.WORKERS` is 3 and every response closes its connection, so a `<video>` that streams a four
  minute clip holds one of those three threads for four minutes, on the server an operator is also using
  to read `/state` and to press *Capture now* about the frame that is misbehaving. Reloading the page, or
  letting the 10 s poll redraw the tab, must not re-request it either: the element is re-pointed only when
  the asset key or path changes, never on a poll. Nothing on a media route sets a validator — `serveMedia`
  reaches `writeHead` through the overload that carries no `ETag`, so unlike the shell there is no `304`
  to fall back on and every request transfers the body again.
- **The stage is the panel: its aspect ratio, and its crop.** `app.js` sets the box's `aspect-ratio` from
  `video.panelShape` (falling back to `telemetry.display.widthPx`/`heightPx`), and media inside it is
  aspect-filled. That is not a stylistic choice — the app puts images in a `centerCrop` ImageView (with
  Glide's `centerCrop`) and draws video through `TextureVideoView.aspectScale = max(vw/iw, vh/ih)` about
  the view's centre, which is the same operation as CSS `object-fit: cover` at its default `50% 50%`. A
  letterboxed preview would flatter the asset and misreport the wall: the crop *is* what the operator is
  looking at. The line beneath it quotes the browser's own `naturalWidth`/`videoWidth` against the box and
  states what the fill throws away, because a clip whose pixels do not match the panel is exactly the case
  the crop and aspect gates reason about.
- **Clips and animated images roll, because the frame loops them** — natively on TsPlayer,
  `setLooping(true)` on the platform player. A preview that stopped after one pass would show something
  the wall never does. A clip starts muted and autoplaying only because every current browser blocks
  audible autoplay; the controls carry the unmute. It cannot be seeked, for the transport reason above,
  and the caption says so rather than letting the operator discover it.
- **A clip an attachment cannot draw is the server being honest.** `serveMedia()` inlines only
  `image/*`, `video/*` and `text/*`, so a cache artifact whose extension the content-type map does not
  know — an original named `.heic`, `.avif`, `.cr2` — arrives as `application/octet-stream` with
  `Content-Disposition: attachment`, and an `<img>` pointed at it shows nothing. That empty stage is the
  accurate answer: those bytes are not renderable by a browser, exactly as they were not renderable by
  the frame before it fell down the ladder. Save it from `/cache/<name>?dl=1` and look at it elsewhere.

**One limit decides what a streamed clip can do: this server answers no partial request.** `writeHead()`
is the only header-block producer on a body path and it never emits `Accept-Ranges`; no route reads a
`Range:` header; `streamFile()` opens the file and writes it whole from byte 0 with a `200` and a real
`Content-Length`. A client that wants bytes from the middle of a file therefore has one move available:
take the whole file again — and a browser's seek bar is precisely such a request. What a browser
concludes from the body it has already buffered is the browser's business and nothing here assists it;
what this server guarantees is that there is nothing partial to ask for. Two consequences worth knowing
before opening a clip: seeking is not supported, and whatever a `<video>` needs before it can draw —
including an index that lives at the end of the file — has to arrive over one sequential connection that
occupies one of the three workers while it does.

### Removal requests, and why a delete is not one

A Flickr photo the owner asks to have removed must be gone **within 24 hours**, and this frame has no
inbound channel to receive such a request. `POST /forget?token=…&backend=flickr-1[&asset=<key>]` is the
channel: it tells that backend to stop showing the asset and stop holding its bytes, and the mark is
durable — persisted under `filesDir/backends/flickr/<hex-of-backend-id>.json` (the id is hex-encoded
because it is configuration text, and a name like `../../configuration` would otherwise be a write into the
frame's own settings), never expired, and honoured by the catalog build,
so the photo does not come back on the next rotation. Deleting the cached file alone would be worse than
nothing: the listing still describes the photo, so the next tick downloads it again and the clause is
violated a day after it appeared to be satisfied. Omit `asset` to forget everything that backend has ever
listed. It is POST-only, token-gated and same-origin checked like the other writes, and it answers with
how many assets the backend stopped holding, because "0" from a backend with no such obligation and "0"
because nothing matched are different answers to a person acting on a request.

The rest of Flickr's terms obligations are automatic and need no route: cached photos that are no longer
listed (deleted, or made private) are freed at the next pool rebuild, and a photo idle for 30 days loses
its cached copy — the window restarts on each display, so a photo in active rotation is never churned.
See the **Flickr** bullet in [AGENTS.md](../AGENTS.md).

## The UI itself

The page is three real files — `app/src/main/assets/web/index.html`, `app.css`, `app.js` — served by
`WebAssets`, not HTML concatenated inside `WebServer`. That is the whole redesign, and the reason is
checkability rather than taste: a `<script>` element is parsed **whole** before any of it runs, so when
the JavaScript lived in Java string literals one stray token left every handler undefined on a page that
still rendered, whose buttons still looked pressable, and whose JVM test passed because it was asserting
on fragments of the concatenation. As files they can be opened in a browser, read by a person, and
syntax-checked as a release gate.

- **Served from a per-process cache, not from disk per request.** Each asset is read from the
  `AssetManager` once into a `byte[]` and kept in a map, and **every read of that map — a cache hit
  included — takes the monitor** (`WebAssets.load` is `synchronized`, and `get` delegates to it even on
  a hit). That is not laziness about a lock: a hit that reads the map without the monitor has no
  happens-before edge to the writes that filled the array, so a second reader can be handed a reference
  to a 65 KB script whose tail is still zero — and `Content-Length` states the real length, so the
  browser parses a truncated file and shows a page that renders with every handler undefined. A
  `volatile` field per asset checked before the lock, which is the reflex fix, is exactly what re-opens
  it; three files and one monitor acquisition per request is not the cost worth trading that for. A read
  that fails is
  **not** cached, so one transient error cannot make the control plane blank for the rest of the
  process. An asset that is missing or empty raises an `IOException`, and the route answers with a
  plain-text reason naming the asset and the JSON routes that still work — a control plane that goes
  blank without saying why is worse than one that says so, and `/state`, `/files`, `/log/file`,
  `/crash.json` and `/reports.json` never depended on the page.
- **The validator is the build *and* the bytes.** `ETag` is
  `<versionCode>-<gitSha>[-dirty]-<first10HexOfSHA1(bytes)>` (`WebAssets.etagFor`), with
  `Cache-Control: no-cache`, so every load revalidates and a repeat visit transfers no body. The content
  digest is not decoration — it was found on hardware, not in review. With `no-cache` a browser
  revalidates using the tag it already holds, and a tag built only from `versionCode-gitSha` is
  **identical between two builds of one commit**, which is every development build: a working tree is
  dirty. The frame answered `304 Not Modified` to a script it had just changed, the browser kept the old
  one, and the page on screen silently ran code that was no longer in the APK. A released build cannot
  hit that (a release is clean and its commit moves), so the failure was reserved for exactly the person
  iterating on the page. `gitDirty` stays in the tag for the reason it always had: a hand-built tree must
  not be cacheable as though it were the commit it names. There is deliberately **no versioned URL**:
  revalidation already costs an empty `304`, and a version would have to be written into the static HTML
  by someone — which is the drift that avoids. `notModified` treats `*` as a match and anything it cannot
  understand (a list, a `W/` prefix) as no match, which is the always-safe direction: the worst case is
  transferring an asset the browser already had.
- **The path map is an allowlist, and that is a security choice.** `WebAssets.assetPathFor` compares
  the request path against a fixed set of strings and answers `null` for everything else, so there is no
  string to escape *into* a path and traversal is not something this code survives — it is something it
  never accepts. `WebServer.route()` and `assetPathFor()` are two lists that must agree — `WebAssetsTest`
  pins the allowlist's answers and `WebServerRoutingTest` the router's, and both check that a path
  shaped like `/app.css/../configuration.json` is unknown rather than a prefix match. `/logs`, `/crashes` and `/reports` map onto the same shell so the
  bookmarks and the links in this document still land on the view they used to be; `app.js` picks the
  initial view from `location.pathname`.
- **`/state?skip=` is a denylist, and the direction is the rule.** `StateFilter` names the blocks to
  leave *out*, because the two failure modes are not equal: a forgotten `skip` entry means one extra
  block arrives in a poll that did not need it — a few bytes, self-evident in the response — while a
  forgotten `only` entry means a block is silently **missing** from a page that should be showing it,
  which is this repo's recurring dead-field shape (a key that reads as an answer because its absence
  looks like a value). Unknown names are ignored rather than answered `400`, so a page built for a newer
  build still gets a document from an older frame; nothing recognisable named means the whole document,
  which is what every script and the diagnostics report's `state` section already get. The corollary the
  guard follows: in `MainActivity.buildStateJson`, a block is skipped **outside** its own construction —
  `if (filter.want("trust")) o.add("trust", trustBlockJson());` — because the cost is the building, not
  the adding, and a guard placed after the call would withhold the key while paying for the anchor
  census anyway.
- **No `innerHTML` anywhere in `app.js`, and that is a checked rule.** Every node is built with
  `createElement` and filled through `textContent`, including the rows that carry file names, exception
  text, log lines and `/state` fragments — the frame's own uploaded file names are attacker-supplied
  text, and so is anything a wedged frame prints. The old editor built its tables by
  string-concatenating into `innerHTML`, so the escaping rule was one forgotten `escapeHtml` away from
  being false, and a forgotten one looked exactly like a working table. `check-web-ui.sh` fails the
  release if `app.js` assigns `innerHTML` in executable code — comments are stripped first, with quote
  state tracked so a `//` inside a string is not mistaken for one, which is what lets the rule be
  documented inside the file it governs — because nothing server-side escapes anything any more.
- **`check-web-ui.sh` is the gate**, run by `publish-update.sh` before a release ships and by the deploy
  scripts before an install, and it checks what a JVM test structurally cannot: that `app.js`
  **parses** (`node --check`) — a script element is parsed whole before any of it runs, so a syntax error
  leaves every handler undefined on a page that still renders and whose buttons still look pressable;
  that the **shell contract** holds, meaning `index.html` carries the viewport meta and names
  `/app.css` and `/app.js`, so renaming an asset cannot ship a blank shell; that `app.js` contains no
  `innerHTML`; that the assets are not gitignored; and — given an APK — that all three files are
  **present and non-empty inside it**, with no stray UI page outside `assets/web/`. That last check is
  not paranoia about `assets/`: AGENTS.md emits the CA roots as generated constants precisely because
  release builds set `shrinkResources = true`, and while that shrinker works on `res/` and
  `resources.arsc` rather than on `assets/`, this repo will not trust a build-system detail with the
  frame's entire control plane. If it ever fails, the answer is to ship the bytes as constants the way
  the roots are shipped, not to skip the gate — which is why stepping past it is an explicit, named
  opt-out (`EO1_UPDATE_WEBUI_OPTIONAL=1`, `EO1_SKIP_WEBUI_CHECK=1`) and not a silent pass.

## Trusted network

The configuration endpoints (`/config*`), the APK update upload (`POST /update`) and the per-frame
writes (`POST /devicename`, `POST /fontscale`, `POST /forget`, `POST /cache/clear`) sit behind two gates, on top of the
trusted-LAN assumption:

1. **Trusted-network flag** — **deliberately not part of `configuration.json`**: it lives in the
   app's default SharedPreferences under the key `trusted_network`, defaults to **off** on a
   fresh install, and is toggled by the *Trusted Network* checkbox in the on-device options
   dialog (Media tab) — the toggle persists immediately, it is not saved through the dialog's
   Save button.
2. **Per-device configuration token** — a 32-hex-character secret generated with
   `java.security.SecureRandom` on first use and persisted in the same SharedPreferences under
   the key `trusted_network_token`. Every `/config*` request must send it as the `token` query
   parameter, as does `POST /update`; the server compares it in constant time
   (`MessageDigest.isEqual`) and fails closed (403) when the token is missing, wrong, or
   unavailable. It is displayed in exactly one
   place: the on-device options dialog, below the checkbox, while the flag is on. It is not
   part of the configuration document or its export, of `/state`, or of the app logs (the
   logs are themselves readable via `/log.json`).

**Same-origin (CSRF) check.** `configWriteAllowed()` is enforced on every route that changes something —
no count is quoted here because every previous count in this file went stale the day a write was added.
It is on all of the token-carrying writes (`POST /config`, `POST /config/import`, `POST /update`,
`POST /devicename`, `POST /fontscale`, `POST /forget`, `POST /cache/clear`) plus
`DELETE|POST /crash/<name>/delete`,
`DELETE|POST /report/<name>/delete`, `DELETE|POST /files/<name>/delete` and `POST /reports/capture`.
Each rejects a request whose
`Origin` header (falling back to `Referer`) does not match the request's `Host` header, so a
cross-origin page can no longer drive-by-write the configuration, stage an update, rename the frame —
or erase the evidence of a fault — or a person's photograph — which is why every delete route and the
manual capture are in that list
at all: a delete needs no secret, and this frame renders arbitrary LAN pages into its own kiosk
WebView, where one auto-submitted form is enough to reach it. The
expected port is taken from the `Host` header when it carries one, otherwise from the bound
port; a URL port defaults to 80 when omitted; the host comparison is case-insensitive; and the
check fails closed on any unparseable piece. Clients that send no provenance header at all
(curl, scripts) pass this check — on the config routes they remain fully token-gated, and on a delete
route a headerless client is simply not stopped, because nothing else is checking — which is
the point of the check: it exists to stop **someone else's page**, not to authenticate the operator.

**`/files/<name>/delete` was the gap, and it is closed.** For years it was the one destructive route
with neither a token nor a provenance check: `dispatch()` asked only that the method be `DELETE` or
`POST` and then deleted the file, so a plain cross-origin `<form method="post">` from any page the frame
ever rendered removed a user's photograph while the same request against `/crash/<name>/delete` was
refused. That was an asymmetry in the code, not a ranking of what matters — the reason written at
`crashDelete` for guarding evidence applies at least as strongly to the picture the owner put there —
and the page redesign is what made it unignorable, because a **Delete** button on every row of a phone
page is a button a drive-by page no longer has to invent. It now calls the same
`configWriteAllowed()` the two evidence deletes call, and answers `403` on a mismatched `Origin` or
`Referer`; a headerless client still passes, exactly as it does there.
`POST /upload` stays on the exposed side on purpose: `multipart/form-data` is a CORS-*simple* content
type, so a form POST to it needs no preflight and raises no header this server inspects — an outside
page cannot read the answer, but it can write files onto the frame, and they then list in the Files
tab exactly like the operator's own. Writing is reversible by the operator; deleting is not, which is
the whole difference between the two routes.

### Inline, sniffing and `nosniff`

`POST /upload` is ungated, so bytes this app did not produce — and a file name an attacker chose —
live on the same origin as the page that holds the configuration token. That is survivable while those
bytes stay **data**. It stops being survivable the moment the server offers them as a **document**, and
two headers decide which one a browser gets — one on the file route, one on every response this server
writes:

- **`Content-Disposition`.** `WebServer.serveMedia()` is the only place that decides it, and both media
  routes call it — `GET /files/<name>` (the upload store) and `GET /cache/<name>` (what the frame
  fetched) — so the rule cannot be applied one way to uploads and another way to cache artifacts. It
  omits the header — renders inline — only for what `WebServer.contentTypeFor()` maps to `image/*`,
  `video/*` or `text/*`, the families a browser draws and does not execute. Everything else, **including
  every extension the map does not know and every name with no extension**, keeps `attachment`. `?dl=1`
  forces `attachment` for the rest; the page's **Save** buttons use it and its **Preview**/**Read**
  buttons rely on the gate, which is why the Files row offers **Preview** only for an image or a video
  name and **Read** only for a `.txt`.
  The map is short on purpose and has no entry for the two names worth asking about: an uploaded
  **`.html`** and an uploaded **`.svg`** — the first a document, the second a document that can carry a
  script of its own — both fall through to `application/octet-stream` and so both **attach**, whatever
  their bytes claim. Adding a type to `contentTypeFor()` therefore grants it a place on the frame's
  origin, and that is the review question for such a change, not whether it previews nicely.
- **`X-Content-Type-Options: nosniff`, on every response.** `writeHead()` is the one place a header
  block is built, so this is not a per-route decision and cannot be forgotten by the next route added:
  it is on the JSON routes, the bundled UI, an uploaded file, a crash body, a diagnostics report and a
  configuration download alike. The one exception is the bodyless `304` written by `writeNotModified()`
  — the file's other header-block producer — which has nothing to sniff and only refers a browser back
  to a cached `200` that carried the header.

What that closes is a chain, not a single mistake: an unmapped extension → `application/octet-stream`
→ a browser guessing at the bytes → script executing at the frame's origin, which holds the token in
`localStorage`, sends the `Origin` header that passes `configWriteAllowed()`, and reaches every ungated
route. Attaching the bytes breaks the chain at "render"; `nosniff` breaks it at "guess". The file keeps
the *reason* it is served inline in its own comment, and both headers are on the crash and report
routes for the same reason even though those bodies are app-generated: a guarantee that holds for every
response is one a future route cannot fail to remember.

While the flag is off, the four config endpoints answer `403`, and `POST /update`,
`POST /devicename`, `POST /fontscale`, `POST /forget` and `POST /cache/clear` are refused the same way. The page says so
before you press anything: `/boot` carries `trustedNetwork`, the header's **`trusted net: off`** pill
opens a plain-language note on what the switch implies in each state (tapping it again closes the note —
it is a disclosure, not a permanent banner, because the implications are something an operator asks about
and should not out-rank the panel facts on every tab), and the **Backends** and **Settings** tabs — which
is where the configuration editor, the APK upload form, the device-name field and the **Text size**
editor now live — show a gate instead of their
contents, so `/devicename` can only be reached from the frame itself (the **About** tab of the on-device
options dialog). `font_scale_percent` has no on-device control at all: the frame shows what it is
rendering (`font scale` on the debug board, `/state`'s `font` block) and the LAN page is where it is
changed. While on, both gated tabs stay locked until **this browser** has named the token: the header's
**token** button opens a dialog for it and the value is remembered in `localStorage` (`eo1.cfg.token`,
the key the old editor used, so nobody re-types it), and the two tabs unlock **together** on a
successful `GET /config?token=...` — they are one document rendered as two views, so there is no state
where one shows the configuration and the other does not. What unlocks: backend rows with their
credentials and add/remove (**+ Immich** / **+ Flickr** / **+ Local uploads** / **+ Website** — a
website row's only field is its page URL, a Flickr row's are its key and its source), a per-backend
**Enabled** checkbox rendered for every row **except** a local one, interval, time zone, quiet-hour
cron rows, the *Reboot if nothing else recovers it* permission, self-update (manifest URL, check
interval, the staged card, the APK upload), MQTT, **Text size**, the device name, and a Configuration
document card holding **Export** (`GET /config/download?token=...`, a `configuration.json` attachment),
**Import** (file picker → `POST /config/import?token=...`) and a **Raw JSON** box that replaces the form
as the thing that gets saved. **Save configuration** sits at the bottom of the Settings tab. The page
never embeds the configuration in its HTML — it is a static file and cannot — and the editor stays
hidden until the load with the token succeeds. A local row's `enabled` is still written by nothing in
the editor's UI, but it now **survives** a save rather than being dropped by it: the editor holds one
parsed document and writes back the rows it was given, fields it never rendered included, whereas the
old table editor rebuilt each row by reading back only the cells it had drawn — which is how a
hand-written `"enabled": false` on a local entry used to come back `true` after an unrelated save.
A successful apply mirrors the on-device Save flow: configuration written + live config
replaced, time zone re-applied, and the rotation core loop restarted.

Because the LAN server is unsecured plain-HTTP by design, the token moves the threat model
from "anyone on the LAN" to "someone who can read the token off the device's screen": with
the flag on, keep the frame out of reach of people who could watch the options dialog, and
keep the flag off on untrusted networks entirely. The flag is reported in `/state` as
`app.trustedNetwork`; the token is not.

## Uploads and rotation

Uploaded files land in `getFilesDir()/uploaded` (`UploadedMedia`) — app-private, **never**
scanned by cache eviction (`MediaCacheManager` only touches its UUID-named cache-file pattern)
and not cleared by "clear cache". Incoming file names are sanitized to a single path
component; colliding names get a `_N` suffix. Uploads stream to disk in 8 KB chunks
(`MultipartParser`) into a per-request `incoming_<nanoTime>` temp dir, then are renamed into
the persistent dir — parallel uploads cannot collide.

**An over-cap request lands zero files, not a partial batch.** Every part is parsed into that temp
dir *before* any file is renamed into `uploaded/`, so breaching a limit aborts the whole request:
`MultipartParser.parse` throws `MultipartException` at 512 MB in one part (`MAX_UPLOAD_BYTES`), at
2 GB across the request (`MAX_UPLOAD_TOTAL_BYTES`), at a 33rd part (`MAX_UPLOAD_PARTS`) or at 1 MB in
a *text* part (`MultipartParser.MAX_TEXT_BYTES`, small because text parts are held in memory no
matter how large the file caps are); `handle()` answers `413`, the `finally` deletes the temp dir,
and nothing on disk changed. Two smaller facts from the same code: a body whose `Content-Length` is
≤ 16 MB (`MAX_IN_MEMORY_UPLOAD_BYTES`) is drained off the socket in one bulk read and parsed from
memory rather than streamed, and the only way a batch can come back partial is a `renameTo` that
fails on the destination — that one part is deleted, the rest land, `ok` is still `true`, and the
`files` array simply leaves the name out.

**The page cannot reach those caps any more, and that is the fix — not a reason to remove them.** It
uploads **one file per request**, sequentially: picking files only builds a queue, and nothing crosses
the socket until the operator presses **Start upload**, so the cap note is readable before bytes move
rather than after a `413`. Each request carries one part, so the part and total ceilings are
unreachable from the page and a run that loses its way loses one photo rather than the whole set —
which is the shape [issue #133](https://github.com/aphex3k/EO1/issues/133) was filed about: an operator
learning the part limit from a markdown file and losing a first big run to an all-or-nothing batch.
Per-file progress comes from `XMLHttpRequest`, chosen over `fetch` precisely because `fetch` reports
nothing while the frame is still accepting bytes, and a file that failed stays listed under **Retry
failed** rather than being silently skipped. Two consequences a later edit has to keep: the caps the
page warns about are the ones it reads from `/boot` (`MAX_UPLOAD_PARTS`, `MAX_UPLOAD_BYTES`,
`MAX_UPLOAD_TOTAL_BYTES`), never numbers copied into the script — a page that copies a constant drifts
from the code that enforces it, and a page that reads it cannot — and the route still enforces all of
them, because a route serves whatever client sends it, not just this page.

### The `local` entry is a precondition, and its absence is silent

`MediaManager` re-scans that directory **through the running generation's `local` backend**
(`LocalMediaBackend`), and the rescan (`MediaManager.refreshLocalUploads`) walks `generation` and
`continue`s past every backend whose type is not `local`. **With no `{"type":"local"}` entry in
`configuration.json`, nothing ever scans `filesDir/uploaded`.** An upload to such a frame lands
safely on disk, lists normally in the Files tab, downloads correctly, and **never reaches the
screen** — with no error, no log line, no toast and nothing in `/state`'s pool, because the web
server writes files and the media pipeline reads only the directories it was configured to read.
Nothing creates that entry on the upload's behalf: `LocalMediaBackend` is instantiated in exactly one
place, `MediaManager.buildGeneration`, once per config entry of type `local`; and
`Configuration.normalize` adds nothing of its own except the legacy flat `host`/`userid`/`password`
triple migrated into one **immich** entry — for the list it is handed it only fills in missing ids,
defaults `apiVersion` and de-duplicates (keeping at most one local). Exactly two things can add the
entry: the **+ Local uploads** button on the page's **Backends** tab, which is inside the gated editor and so is unreachable
until *Trusted Network* is on *and* the token load succeeded, and `addLocalBackend()` in the on-device
options dialog. The way to tell which frame you have is one read: `/state`'s `config.backends[]` must
contain a row with `type: "local"` whose `enabled` is not `false`. Nothing in the editor's UI writes a
local row's `enabled` — no checkbox is rendered for that row — but the field now **survives** a save
rather than being dropped by it, because the editor submits the document it loaded, fields it rendered
no control for included. (The old table editor rebuilt each row by reading back only the cells it had
drawn, which is how that row used to come back switched on after an unrelated edit; see the **Trusted
network** section above.)

On such a frame every rotation tick appends newly appeared files to the tail of the merged
rotation pool and reshuffles the unshown tail, so a web upload joins the rotation on the
next interval tick — no restart, no pool rebuild, and no reference from the web server to the
media pipeline. Local assets are **fully interleaved** with Immich assets from any number of
hosts: they are peers in the same merged pool and are **played/displayed directly from
`filesDir/uploaded`** — no cache copy and no client-side FFmpeg pipeline. The originals in
`filesDir/uploaded` live outside the cache directory and are never touched by eviction (which
only touches its UUID-named cache-file pattern). A file deleted through `/files/<name>/delete` or on
disk does **not** leave the pool on the next tick — `refreshLocalUploads` only ever adds records. Its
record stays and is simply never displayable again (`LocalMediaBackend.resolveOriginal` answers `null`
for a path that is gone, and the sweep moves to the next asset without counting a failure); it
disappears at the next real pool rebuild, which is what a backend-list change
(`invalidatePoolIfStale`), a restart, or a sweep that finds nothing left displayable triggers. When an Immich backend is unreachable or
its credentials are wrong, that backend is skipped with a toast and the remaining backends
(including local uploads) keep rotating. A backend running against a server newer than any
client this build knows is a different case: it stays in the rotation and raises a one-shot
compatibility warning (a toast, plus a `compatibility:` line in `/logs`) rather than being
disabled. A backend can also be turned off entirely with the
**Enabled** toggle in the configuration editor: the entry (and its credentials) stay in
`configuration.json`, but `MediaManager` skips it when building the rotation pool — the pool
is rebuilt on the next tick whenever an `enabled` flag changes.

### Compatibility sidecar reports

When a local upload fails a device compatibility check on its first scan (HEIF/AV1 still,
h265/hevc/av1 video — `MediaCompatibility`), `LocalMediaBackend` writes a plaintext report
next to the file: `<name>.incompat.txt` (`CompatibilitySidecar`). The report contains the
exact failure reason, a user-actionable fix (convert / re-encode and re-upload), and a JSON
diagnostic block (asset name/size/dimensions, failing check, reason, UTC timestamp, device
model/Android/app version).

- Sidecars are **never part of the rotation** (`.txt` is not a media extension) and are
  written only once — the first failure is authoritative, the app never rewrites or deletes
  them.
- While `<name>.incompat.txt` exists, `<name>` is excluded from the rotation pool. Deleting
  the sidecar (Files tab → **Delete**, or `POST /files/<name>.incompat.txt/delete`) re-checks
  the asset on the next rotation tick; placing a sidecar manually is a supported way to keep
  an asset out of the rotation.
- Like any uploaded file, a sidecar is listed in `GET /files` and in the page's file list, and is
  served inline by `GET /files/<name>.incompat.txt` as `text/plain` — which is why **Read** on its row
  opens the report in the browser and **Save** is what puts a copy on the device.
- The app never deletes files from `filesDir/uploaded` — neither media nor sidecars. Removal
  happens only through an explicit user action (the web UI's Delete button or on disk).

APK uploads via `POST /update` are the one exception: they land in `filesDir/updates/`
(the self-update staging area), are verified before anything touches them, and never
join the rotation pool.

**A display-time failure writes nothing at all.** A sidecar records a verdict the *scan* reached from
bytes `MediaCompatibility` could read before anything was displayed. A failure that happens *while*
displaying is a different event and leaves no trace on an upload: a `local` asset has no degraded
source behind it (`LocalMediaBackend` does not implement `resolveThumbnailFallback`, so the interface
default answers `null`), and the ladder's terminal rung asks the backend to flag the asset — which is
`MediaBackend.markIncompatible`'s empty default for `local`. Nothing is tagged, no report is written,
and the asset is remembered by nothing — not across a restart either — so every tick attempts the
same file again. The two cases are told apart by one row of the Files tab: the scan-time one has a
`<name>.incompat.txt` beside it and is out of the rotation; the display-time one has nothing beside
it, is retried forever, and shows whatever its decoder managed that cycle. And do not go looking in
`/logs` for the difference: nothing on this path posts to the curated log. The only line that reads
like a verdict — `tagAssetAsIncompatible: flagged <key> in backend 'local'` — is a `Log.i` on logcat's
side (so ~13 minutes of it), it is written because the *call* returned, and the backend it called
does nothing.

### From a phone

The page works from a phone browser, with these facts to know:

- **Three worker threads, and a page built to use few of them at a time.** `WebServer.WORKERS` is 3 in
  a fixed pool behind one daemon accept thread, with a 10 s header timeout and a 60 s body timeout per
  connection, and every response closes the connection — so this server's cost is counted in requests
  and handshakes rather than in bytes, and a page that fires several at once queues behind itself. The
  client is shaped around that: one `/boot` at startup, a handful of route reads per tab, and `/state`
  polled every 10 s **only while this tab is actually in front** (`document.hidden` and an open modal
  both stop the poll and re-arm it on the way back), and then only for the blocks the visible views
  read — `?skip=trust,crash,diagnostics,debug`, so the anchor census, the two store listings and the
  debug board are not rebuilt ten seconds at a time on the board whose main thread this page exists to
  watch. The static shell is ETag-revalidated, so a repeat visit costs three `304`s and transfers no
  body; that `304` deliberately carries no `Content-Type` and no `Content-Length`, because a zero
  length on a `200` is a fact about an empty document and on a `304` it would read as one. One stalled
  phone upload still occupies a worker for a minute.
- **A photo previews; an unknown file still downloads.** `WebServer.serveMedia()` omits
  `Content-Disposition` — renders inline — only for `image/*`, `video/*` and `text/*`, on both media
  routes (`/files/<name>` for uploads, `/cache/<name>` for what the frame fetched), so a phone previews a
  photo or reads a `.txt` sidecar instead of saving it, which is what makes the Files tab's **Preview**
  and **Read**, the *Last uploaded* card and the Preview tab's `<img>` possible (an `<img>` cannot render
  an attachment, and an operator mid-library needs to know where they stopped). Anything the content-type
  map does not recognise stays an **attachment** on purpose: it would otherwise reach the browser as
  `application/octet-stream`, a type browsers sniff, at the origin that holds the configuration token —
  see **Inline, sniffing and `nosniff`**. That includes a fetched original whose extension the map does
  not know: an `.heic` on the wall previews as nothing on a phone, correctly. The page's own row buttons
  already match that gate (**Preview** appears only on an image or video name, **Read** only on a `.txt`),
  and **Save** asks for the attachment back with `?dl=1`. Crash and diagnostics reports always attach:
  `/crash/<name>` and `/report/<name>` are text you take away and file, not something to skim on a wall,
  and nothing previews them. Every response from this server also carries
  `X-Content-Type-Options: nosniff`.
- **No partial content, so a clip cannot be seeked.** `writeHead()` emits no `Accept-Ranges`, no route
  reads a `Range:` header, and `streamFile()` always answers `200` with the file whole from byte 0. A
  client that wants a later byte offset has to take the whole file again, which is what a browser's seek
  bar asks for — so treat a streamed clip as one sequential read, not as a player with a scrubber, and
  remember that one read holds one of the three workers until it ends. That is why the Preview tab loads
  an image on its own and a clip only on an explicit button. See **Preview** above.
- **The page is authored for a phone.** It carries a `viewport` meta (`width=device-width`,
  `viewport-fit=cover`), which is what it never used to: the HTML was assembled from Java string
  literals with no `<head>` to put one in, and a phone duly rendered it at desktop width and pinched
  to read the tables. The tabs, the row actions and the bottom tab bar exist for a thumb.
- **The page's JavaScript is newer than the frame serving it, and always will be.** `app.js` is
  ES2017 — `fetch`, `async`/`await`, arrow functions, template literals — and Android 4.4 ships
  Chromium 33, which predates all of them. A frame can therefore serve its own control page and never
  run it; that is a floor, not a bug to fix, and the shell says so in a paragraph held hidden by a
  `<noscript>` style rule — the only thing that element contains — which also points at the routes
  still readable without any script (`/state`, `/files`, `/log/file`). Operating
  a frame means a second device.


## Self-recovery (kiosk watchdog)

`KioskWatchdog` guards one invariant: **while the screen should be on, the frame keeps putting new
content on it.** It ticks once a minute on its own `Timer` thread — deliberately not the activity's
`Handler`, because the failure it was written for blocked the main thread for 15 minutes in a binder
call into a deadlocked WindowManager, and a handler-based watchdog would have been blind exactly then.

Staleness is the age of the last thing **proven** on the panel — a Glide resource ready, a page
finished, a video surface revealed — and while this Activity has never proven anything, the age of its
start, so a frame that has never gotten anything on screen ages out too. A download that has stopped
making progress counts as well. **A rotation tick does not refresh this clock, and that is the whole
point:** until 2026-11-08 staleness was measured from a timestamp the rotation timer advanced one
statement *before* it asked for the next asset, so a frame that kept ticking while drawing nothing
reported an age of one interval forever, no rung above force-rotation was ever reachable, and an EO2
sat white for 19.8 hours with `autoReboot` granted. (What it judges is whether content reached the
screen, not whether an asset is decodable: a single long video looping natively is healthy, not stale —
the rotation landing on the asset already on the panel refreshes the clock, and only after asking the
views whether that asset really is the one still visible. Two blind spots survive, both honest: a Glide
callback fires whether or not the compositor is alive, so an app that is healthy and handing content to
a dead display keeps this clock moving; and on an engine with no paint signal (TsPlayer) the proof is
the player's *prepared* callback, which is a promise about the file rather than the screen — accepted
deliberately, because treating prepared as no proof would walk every healthy EO2 clip up the ladder, and
the TsPlayer failures this hardware has actually recorded die in the native call *before* prepared,
where the clock does freeze.)
Nothing is judged during quiet hours, while another activity is in front
(`/state: watchdog.paused`, `PAUSED` in the heartbeat), or before the first asset has ever shown.
The limit is `max(20 min, 3 × rotation interval)`, and past it the ladder escalates — each rung at
most once per wedge, one rung per tick at most, and the counter resets as soon as the frame is
healthy again. The "at stale ≥" column is therefore what a rung *requires*, not when it fires: a
wedge that already looks hours old on the watchdog's first look still walks rungs 1→2→3→4 before it
reaches 5, because rung 5 is the one an unprivileged frame is not allowed to pull and must not be
arrived at by skipping the rung that would have worked:

| rung | at stale ≥ | what it does |
|---|---|---|
| 1 force rotation | limit | re-drives `showNextImage` (a lost tick or a skipped rotation) |
| 2 recover playback | limit + 5 min | forces the full player teardown an asset handoff would do (clears the same-asset skip, releases the player, uncovers the wallpaper) and then rotates — the documented TsPlayer recovery, never a per-duration recreate |
| 3 network repair | limit + 10 min, and only after 10 min offline | `svc wifi disable` → 3 s → `svc wifi enable` through the ROM's adbd (fixed constants only), which restarts the vendor Wi-Fi stack via WifiService — the ROM's supplicant is registered as `init.svc.p2p_supplicant`, so poking `ctl.start wpa_supplicant` by the AOSP name would be a guess. Effect is judged by connectivity on the next tick. Up to 3 attempts, ≥10 min apart; bails out at once if adbd cannot be reached. A rung that is actually
running may start that daemon for the seconds it needs it — but only if *Trusted Network* **and**
*Allow loopback ADB for update installs* are both on, and it shuts it down again in the same `finally`
when the rung ends, so adbd is never left listening between rungs and is never started by the ladder
deciding nothing yet. With the flags off (the default), on an EO1 that means this rung logs a skip
instead of running. This rung was for years reported as "adbd accepts the loopback connection but never answers"; that was a misreading of a protocol bug, not a property of the ROM — see `AGENTS.md`'s note on the fourcc tags and the byte-sum checksum. Verified working on an EO2 on 2026-10-23: `network-repair: svc wifi disable=ok; svc wifi enable=ok`, Wi-Fi back up on the next heartbeat. (A re-arm still restarts adbd, which drops any host `adb` session attached over USB — that part was real.) |
| 4 self-restart | two un-acked main-thread probes, or the climb arriving at it | schedules a relaunch and kills our own process — the only rung that works when the UI thread is the wedged part. Before it does, the first time a stall episode is confirmed, the watchdog writes a `mainloop` **diagnostics report** and waits for it (below): this rung is the only place in the ladder that knows a wedge is happening and still has a process in which to describe it, and everything after it either posts to the thread that is stuck or runs beside an exit that takes the capture thread down mid-write |
| 5 reboot | limit + 30 min | `reboot` via adbd. **Opt-in** via `config.autoReboot` — the *Reboot the frame if nothing else recovers it* checkbox in the options dialog, or the same field in the config editor below (trusted network + token); when off, the ladder logs that it stopped here. While there is no network it waits for rung 3's attempts to be spent first — an ISP outage is not fixed by rebooting the frame every day — and that wait re-runs the repairs even when the ladder had already climbed to this rung while the network was up and was then refused by the permission — the retry is keyed on the current verdict as well as the remembered rung, so a frame that loses its network after giving up on the reboot spends its repairs instead of sitting out the outage doing nothing. Every exit of this rung leaves a **diagnostics report** behind (below): the reboot case writes one immediately before dispatching the command, and the two cases in which nothing reboots write one named `exhausted` instead |

The 2026-10-13 incident is the reason rungs 3 and 5 exist: a `SurfaceFlinger` hang put
`system_server`'s WindowManager monitor under the system Watchdog, the Watchdog restarted the
framework, and the ROM never started `wpa_supplicant` afterwards — so the frame sat "waiting for
network" for 13 hours while every part of the app was correctly reporting the situation.

**A frame that has run out of material is not wedged, and the ladder holds rather than climbs.** When
the rotation pool is empty — every backend switched off with the `enabled` checkbox (which still counts
as configured, so no setup dialog appears), a rotated Immich password, a Flickr stream with nothing
public, a `local` entry before anyone has uploaded a file — the app makes *no* display call at all, so
the wedge clock cannot advance and the age grows for a cause no rung can repair. Left to itself the
climb reaches rung 4, and because a process restart re-seeds the wedge clock, an empty library would
restart roughly every limit + 30 min forever, replacing the photo still on the panel with a blank one
each time. So while `watchdog.nothingToDisplay` is true the ladder is capped at rung 2 — the two cheap
retries still get one attempt each, since a pool that came up empty in the middle of a config reload is
real — and the heartbeat line carries `NO-MEDIA` so the hold is legible instead of looking like a
watchdog that stopped working. Two states are deliberately **not** the hold, and both would be misread as
one if you only counted the pool: being **offline**, because a frame relaunched into a dead network has an
empty pool too and it is rung 3 and rung 5 that recover it; and a **catalog pass still in flight**,
because the rebuild empties the key set before it fetches, so a hung request on a live link looks exactly
like an answered "nothing here" while being an unanswered question — holding on it would park the frame
below the one rung (a restart) that can clear a stuck worker. The hold waits for a pass that completed
with nothing in it. The hold is also why the reboot permission being granted late is checked against the *current*
verdict, not only against the remembered rung: a frame whose library emptied after the ladder ran out
must not reboot on the strength of a decision it no longer makes.

Force any rung on a debug build with `POST /control?action=watchdog&level=<1..5>` — and name the
level: a missing or unparseable one is not rejected, it silently forces rung 1 and answers
`"fired":true`.

### Vendor OTA pollers

Not a rung — this runs once from `MainActivity.onCreate`, on its own thread, and never blocks or
restarts anything. The ROM ships two pollers the frame must not answer to: `com.geniatech.upgrade`
(`/system/app/Update.apk`, an hourly alarm plus BOOT_COMPLETED and every Wi-Fi/ethernet state change,
pointed at the dead `www.geniatech.net`) and `com.electricobjects.updater` (a 15-minute repeating
alarm pointed at Electric Objects' cloud). Both are `android.uid.system`.

At launch the app asks **the framework** whether they are already excluded from intent resolution
(`VendorPollers`, through `getApplicationEnabledSetting` / `getComponentEnabledSetting`, which API 19
gates on nothing but the cross-user check) and reaches for loopback adbd only when the answer says
work remains. Read the line in `/logs` accordingly:

| line | meaning |
|------|---------|
| `vendor updater: silenced, verified without adbd: …` | the framework says the wake paths are closed. Nothing was written this launch, and nothing needed writing |
| `vendor updater: after pm disable …=ok -> …=quiet(…)` | the write landed and was confirmed by re-reading |
| `vendor updater: after adbd is not listening, nothing written -> …=armed(…) \| needs human: adb shell pm disable com.geniatech.upgrade …` | this frame cannot silence itself. Type the commands the line carries, over USB root adb — the setting persists across reboots |

A frame with a host `adb` client attached on USB is in that last group by design: its loopback adbd
accepts the connection and never reads a byte, which is what used to make every bench run log
`unreachable (SocketTimeoutException)` on a device that had been silent for days. The read-back is
what separates that from a genuinely armed frame.

Two things the read is not: a `dumpsys package` **Resolver Table entry is not evidence a component is
enabled** — KitKat lists disabled components there regardless of state, which is why it must never be
used as the check. Read `User 0: … enabled=N` (0 DEFAULT, 1 ENABLED, 2 DISABLED, 3 DISABLED_USER, 4
DISABLED_UNTIL_USED), `pm list packages -d`, or `/data/system/users/0/package-restrictions.xml`. And a
disable does not dequeue an alarm that is already armed — `AlarmManagerService` cancels alarms for
removals, not for enable-state changes — so the hourly wake keeps firing, delivering nothing, until the
next boot, after which nothing re-arms it.

Rolling one back takes *both* forms, because `pm enable <package>` does not clear a leftover
`<disabled-components>` entry:

```bash
adb shell pm enable com.geniatech.upgrade && adb shell pm enable com.geniatech.upgrade/.UpdateReceiver
adb shell pm enable com.electricobjects.updater/.CheckUpdateReceiver && adb shell pm enable com.electricobjects.updater/.BootCompletedReceiver
```

## Logs / past state

Raw system logcat is not readable by a normal (non-root) Android app, so the log feature
captures the app's own curated event stream instead: `MainActivity.debugInformationProvided`
(and uncaught exceptions) feed `AppLogger`, which keeps a 500-event in-memory ring buffer
**and** a 256 KB rolling on-disk file. Device telemetry (battery, RAM and heap, disk, Wi-Fi, uptime) is
collected on demand by `DeviceTelemetry` for `/state`.

The rolling file log is a *general* post-mortem source, and it exists because on the EO2 the vendor
`ISystemWriteService` writes ~10 lines/second ("readSysfs could not contact remote"), so a
`logcat -d` ring holds roughly 13 minutes and any overnight incident is already gone by the time
anyone can plug in adb. The watchdog therefore writes a `heartbeat` line every 10 minutes even when
nothing is wrong (`tick`, `stale`, `limit`, `level`, `action`, `network`/`offlineFor`, `screen`,
`PAUSED`, `NO-MEDIA`, `UNACKED_PROBES`) — about two weeks of history inside the rolling cap, and enough
to tell "loop dead", "offline", "blocked main thread" and "out of material" apart after the fact.
`NO-MEDIA` is the one that prevents a wrong diagnosis: it marks a frame the ladder is deliberately
holding on a low rung (nothing in the rotation pool, network not being waited for), which otherwise
reads as a watchdog that stopped working — `stale` climbing forever beside `level=2`. It is only printed
after a catalog pass has *finished* empty: an empty pool mid-fetch looks identical from the outside, and
a frame still asking would otherwise be held as though it had been answered. A *crash* is no longer
something you have to catch in that window: it gets its own durable report, below.

The depth of that file is exactly **two generations** — `eo1-app.log` plus one `eo1-app.log.1`, because
`AppLogger.rotate()` deletes the previous `.1` before renaming onto it. Measured on three EO1 frames,
those two files held between 4.8 hours and 6.5 hours of history; a 600-line window bought 36 minutes on
one of them, at 17 lines a minute. So the honest answer to "what was this frame doing at 09:18?" is *not*
"read the log" but "read a report captured near 09:18, or the crash dump" — and the rolling file only
reaches back as far as the last two rotations, whichever route asks. See
[*The log section states its own window*](#the-log-section-states-its-own-window) for the report's side
of that, and for why `/log/file` deliberately reads one of the two files.

## Crash dumps

`CrashReporter` is the process's only `Thread.UncaughtExceptionHandler`, installed from
`Eo1Application.attachBaseContext` — before any Activity exists, because the crashes worth reading
are often the ones that happen during `MainActivity.onCreate`. Each one writes a plaintext report
into `filesDir/crashes`, then preserves the contract the app has always had: a +120 s HOME relaunch
alarm and `System.exit(2)`. It never chains to the framework handler (that would put a crash dialog
on an unattended screen) and the alarm/exit live in a `finally`, so a report that fails to write
still restarts the frame.

**One file per event**, named so that a listing needs no body reads:

```
crash-<epochMillis>-<seq>-<kind>-<versionCode>.txt     kind = java | logcat | dropbox | anr
```

The body is a `Key: value` header (time, version, device, thread, exception, memory, free disk,
uptime, and what each optional source found), the full trace with its `Caused by` chain, the last
50 `AppLogger` ring lines as the lead-up, and a JSON block for tooling. Traces are written by an
*iterative* cause walk, not `printStackTrace`: that recurses per cause and would raise
`StackOverflowError` on a dying thread's stack, losing the whole report.

**Retention**, enforced on write and at startup: 14 days, and a 4 MB total past which the oldest
reports go. The newest report is never evicted.

### What is captured, and what you may not get

| Source | When | Honest expectation |
|---|---|---|
| `java` | the instant it happens, from the handler | Always available. This is the one that matters. |
| `logcat` | `logcat -d -b system` at startup, filtered down to debuggerd's native-crash lines | Needs `READ_LOGS`. There is **no `crash` buffer on API 19** (`LOG_ID_CRASH` arrived in Android 7.0; this ROM's `logcat` knows only `main`/`system`/`radio`), so the `system` buffer is where a segfault lands. A denied or failing `logcat` is reported `unavailable`, never stored as a report — the child's exit status is checked, because its error text would otherwise look like output. |
| `dropbox` | a copy of the crash-named artifacts in `/data/system/dropbox` at startup | Most likely `unavailable`: a non-system uid cannot traverse it on API 19. Only `*crash*`/`*tombstone*`/`*anr*` `.txt`/`.txt.gz` files are copied (a real device's directory is ~159 `event_data@*.txt` per tombstone), and `.gz` is decompressed on the way in. |
| `anr` | the same, from `/data/anr` | Same. |

`/state`'s `crash.sources` distinguishes *"nothing crashed"* (`empty`) from *"we could not look"*
(`unavailable`) — and from `unchanged`, meaning a scrape found nothing new since the last boot, which
is what stops a night of boot loops from spending the whole 4 MB cap re-copying one ANR trace.
Because `unavailable` is five different failures wearing one word, `crash.sources.reason` names which
one it was whenever there is a failure to explain: a refused `exec`, a read that failed, a child we
ended at the deadline instead of one that failed on its own, an exit status the reap never returned, a
`logcat` that exited non-zero, a store that would not take the report — or the scrape thread never
publishing at all, which is also the only case that gets retried, once. The same string appears in a
report header as `Source-Logcat-Reason` and on one `EO1-crash` line in `files/eo1-app.log`, because
logcat on these frames holds about thirteen minutes and the reason has to outlive the diagnosis. When
the source *worked* but the buffer was larger than the retention cap, `reason` says so while `logcat`
still reads `empty` or `copied` — a big buffer is a source that was partly read, not a dead one.
Copying is capped per boot, and a copied artifact is **copied into `filesDir/crashes`** — no crash
route reads anywhere else, so nothing reaches `/data` in place. Harvesting the two framework
directories through the device's adbd would work, but it would mean opening TCP adb as root to
satisfy a diagnostics read, and the app does not do that for anything other than an install.

### Decoding a release trace

Release is R8-minified, and `proguard-rules.pro` keeps `SourceFile,LineNumberTable` — so a frame
reads `a.b.c(SourceFile:17)` and means nothing without the mapping the build produced. Every publish
archives it beside the APK as `mapping-<versionCode>.txt.gz`, and the `<versionCode>` in a report's
name is exactly the key that selects it:

```bash
curl -o dump.txt 'http://<frame>:8080/crash/<name>'   # 1. the report
gunzip -k mapping-<versionCode>.txt.gz                # 2. the build's mapping, from the update dir
"$ANDROID_HOME/cmdline-tools/latest/bin/retrace" mapping-<versionCode>.txt dump.txt   # 3. readable
```

The Diagnostics tab (`/crashes`) names that mapping file on every crash row, and
`/state`'s `crash.store.lastVersionCode` names it for the newest report without reading a single body —
which matters on the frame that is too wedged to serve a page. Both are ungated, like `/logs` and
`/files`: a report is the thing you need on the frame that is currently dead, and the flag that would
gate it can only be set at that frame's own screen. Reports hold absolute paths, versions and exception text — never the configuration, the
token, or SharedPreferences, which the reporter does not read.

## Diagnostics reports

A crash report says a process died. A **diagnostics report says the frame made a decision while every
process was still alive** — the wedge that walked the watchdog to its reboot rung, or the state an
operator wanted frozen before it changed. `DiagnosticsReport` writes them into `filesDir/reports`, one
file per event, on a thread of its own:

```
report-<epochMillis>-<seq>-<trigger>-<versionCode>.txt
                                                trigger = manual | reboot | exhausted | mainloop
```

The four tokens are compile-time constants and every name passes `isTrigger`, because the parser
finds the trigger by counting hyphens: a token carrying one (`ladder-exhausted`) would slide the
version code into the trigger's slot, and the version code is what selects the
`mapping-<versionCode>.txt.gz` that makes a release trace readable.

### When one is written

The reboot rung has three exits, and each gets its own trigger so a file can never claim something
that did not happen:

| trigger | when | written by |
|---|---|---|
| `reboot` | the rung really dispatches the reboot command | `MainActivity.rebootDevice(reason)`, on its adbd worker, **before** `DeviceRepair.reboot` — adbd answers nothing, so the renamed file is the only proof the request was made. Awaited with a deadline: the reboot proceeds whether or not the report landed |
| `exhausted` | the rung was reached and *Reboot the frame* is off, so nothing reboots | the watchdog's `captureDiagnostics(reason)`, asynchronously — that thread is the one `Timer` pacing the whole ladder |
| `exhausted` | reboot was permitted and the ROM's adbd is not there (**the EO1 default**: no loopback adbd without the app starting it, and it may only do that with both trusted-network flags on) | the same adbd worker that failed to reach it, since otherwise the commonest end of a ladder on an EO1 writes no report at all |
| `manual` | *Capture now* on the web page | `POST /reports/capture` |
| `mainloop` | the main thread ran nothing for `MAIN_LOOP_DEAD_TICKS` ticks, whichever rung that was heading for | `KioskWatchdog.captureMainThreadStall(idleTicks)`, **awaited** — see below |

`mainloop` is the one trigger that **waits**, and the reason is that its next statement ends the
process. Every other report road can leave its capture running on `eo1-diag-capture` because the frame
survives to rename the file; a `selfRestart()` beside it takes the daemon thread down mid-write, so the
join is what makes the evidence exist at all — bounded by `CAPTURE_DEADLINE_MS`, and a capture that
overruns is logged and abandoned rather than held against the recovery. It is taken once per stall
episode (a wedge that lasts an hour is one report, not sixty copies of the same stack evicting the
earlier evidence through retention), never while a dialog is in front (`paused` means the loop is
legitimately idle), and a snapshot that throws cannot swallow the restart. What the frame could not do
before this trigger existed was *name its own wedge*: an EO1 on 2026-11-29 logged two
`main thread ran nothing for 2 ticks in a row — restarting app process` lines with
`crash.sources` answering `logcat=empty, anr=empty, dropbox=unavailable` and
`diagnostics.store.count` still 0 — a symptom produced and no record kept, on the board that has no
adb path to settle it afterwards. Section 2 of the report carries the main thread first and states its
state, and opens with the kernel's own line for that task (`state=D` is a call that has not returned,
which no Java stack on this platform can show); the same line is mirrored into `files/eo1-app.log`, so
a frame whose stack dump hung still says what the thread was doing.

Because only a real dispatch writes `-reboot-`, `lastReboot()` can answer "did the frame's own last
reboot request land?" from the store alone: the newest `reboot` report older than **this boot** proves
the command was issued, and the gap is how long the device took to come back. "This boot" is the
device's, not the process's — `wall clock − elapsedRealtime` — which is what stops an app restart (a
crash relaunch, rung 4, an update install) from being mistaken for one. A power loss or a vendor reboot
is indistinguishable from that question never having been asked — the answer says so as its own case
rather than guessing, and an `exhausted` or `manual` report is no evidence either way, so a store full
of them still reads as "no app-requested reboot precedes this boot".

**A `-reboot-` file proves the frame asked, not that anything listened.** The file has to exist before
the command goes out, because a reboot that lands takes the process down before it could annotate
itself — which leaves exactly one outcome that can still be written afterwards: a refusal. So
`recordDispatchOutcome` leaves a one-line `<name>.txt.outcome` beside the report (invisible to `list()`,
refused by `resolve()`, deleted together with its report), and `lastReboot()` answers *"app-requested
at …, but the command was refused — `UNREACHABLE (SocketTimeoutException)`, so the boot that followed is
not its doing"* rather than crediting the next genuine boot to a command that never reached anyone.
`/state`'s `diagnostics.store.lastDispatch` carries the same three-way answer, because `latestIsReboot`
read alone mistakes a file name for a result. Measured on an EO2: the rung fired, the report landed in
182 ms, and adbd accepted the loopback connection, left the command unread, and timed out — the case
the record exists for.

### What one holds

Four sections, always those four, always in that order, each announced in the header by how it ended
(`ok` / `timeout` / `error` / `not-reached` / `unavailable`) and the milliseconds it cost:

| section | budget | content |
|---|---|---|
| `liveness` | none, inline | values read out of this process's own memory — counters, timestamps, the watchdog's cached view of network/pause/screen. No framework call, so it is the section that still answers when the framework is the thing that is stuck |
| `threads` | 1 s | a stack dump of this process |
| `applog` | 1.5 s | the tail of the rolling file log — **half the line budget from each of the two halves** `AppLogger` keeps, oldest first, under one `[log window: …]` line stating the span it covered (see below) |
| `state` | 5 s | the `/state` document — where anything that could block belongs, being the one section with a deadline of its own |

The budgets are the point of the design: these files get written precisely when the main thread is
wedged, so a collector stuck in a binder call is the expected case, not the exception. A budgeted
section runs on a short-lived daemon thread that is **abandoned** when its deadline passes — the
capture still finishes, still carries its other three sections, and names the one that never came
back. (The abandoned thread is left running; it writes only into its own `Section`, which by then
nobody reads, and it is a daemon, so it cannot keep the process alive.) The whole capture has a
deadline of its own, `CAPTURE_DEADLINE_MS` (8 s), past which the sections still to come are marked
`not-reached` rather than omitted, because a reader cannot otherwise tell "no data" from "no attempt".

The four deadlines are public fields on `Content` rather than fixed constants so that one test can
make a section hang on purpose. A guarantee that can only be exercised by a test which waits eight
seconds is a guarantee nobody keeps running.

### The log section states its own window

Every report's third section now opens with the answer to a question a reader used to have to reconstruct
from the timestamps in the body — and reconstructed wrongly, in silence:

One physical line, always — read it sideways:

```
[log window: 2026-11-15 15:55:38 -> 2026-11-15 16:21:10 | shown 400 lines (200 newest half + 200 oldest half) of live ~812, rotated ~840 | retention is 2 halves x 262144 bytes; everything older was rotated away with no trace]
```

It gives the shown span, how many lines came from each file, whether either file was read **whole**
(that half's estimate is then replaced by an exact `whole file, N lines`), and the retention ceiling.
It is the first line of the section on purpose: a section that runs past its 128 KiB cap is truncated
from the *end*, so anything allowed to sit below the log body could be dropped — and the sentence whose
job is to say what was dropped must not be droppable.

Two facts produced it. The first is a hardware measurement: a manual capture on 192.168.1.114
(`report-1794788472918-000-manual-19.txt`) carried exactly `APP_LOG_LINES` dated lines, spanned
**26 minutes** (`15:55:38 -> 16:21:10`), and contained no `oldest half` marker at all. The rotated file
beside it had never been opened, because `tailLog` consulted it only when the live file came back
*short* — and a frame with a full live half satisfies its quota from one file. Three
`watchdog: main thread ran nothing for 2 ticks in a row — restarting app process` lines from 09:18–09:24
that morning were unreachable through every route the app has, and the report gave no sign that it was
26 minutes rather than everything the frame remembered. `DiagnosticsReport.tailLog` therefore splits the
budget (`LogWindow.liveShare`) instead of falling through, and the line above is what makes a short
window legible as a short window. **Only the section's age grew, never its size**: the shown line count
is still bounded by `APP_LOG_LINES` (400, unchanged), and so are the bytes, so the 1500 ms budget and
the 128 KiB cap are reached no more often than before.

The second fact is the ceiling, and no fix here moves it: `AppLogger.rotate()` deletes the previous
`eo1-app.log.1` *before* renaming onto it, so **two halves is the entire history** — a report can now
say exactly which 400 lines it holds and cannot reach older ones. Everything older is gone with no
trace, on a frame that never wrote a report in the meantime. And *how much* those 400 lines are depends
on the line rate, not on the frame's memory: on a flooded EO1 the two files together spanned 4.8–6.5
hours, while 400 lines from the same frame covered 26 minutes. That gap is the whole reason the line
prints a span instead of a count — a reader who sees only `400 lines` will assume it means *everything*,
which is exactly the assumption that made three watchdog restarts look like they never happened.

**That 26-minute figure had a second producer, and it was not the light sensor.** Measured on the Kitchen
EO1 (2026-12-03, release 21): `/log/file`'s 200-line window spanned **5.5 minutes** — a quarter of the
~13 minutes logcat holds, which inverts the rule that sends an operator to the file — and all 200 lines
were `video: rendering start extra=0`, ~40 a minute out of `MediaPlayer.onInfo`; inside a report's 400-line
window it was 213 lines. Release 21 answered that by *folding* the repeats into one counted row
(`video renderer restarts`, count plus span plus the media-clock range) above the next line the video paths
write, and that is still the shape to copy for a producer that must keep reporting. Here it was the wrong
answer: folding reduced the bytes and left the traffic, because every folded event was still a message
posted to the main looper — the thread whose draw pass is what releases this board's video buffers. The
info listener is therefore not registered at all now, the fold and its class are deleted with it, and the
lines stop appearing because nothing produces them. Read an old frame's log with that in mind: a
`video: rendering start` storm is a 2026-12 build's fingerprint, not a live symptom, and a `video renderer
restarts: N …` row is the folded equivalent from the same window. None of that moves the ceilings above —
the retention is still two halves, and a report whose stated window begins later than the question is still
not evidence that nothing older happened.

**`/log/file` reads only the live half, by design.** That is not the gap above still being open. The
route is an interactive tail of the file being written *right now*; the report is the archival artifact
whose honesty this section is about. `AppLogger.tailFile(int)` is `synchronized` on the monitor every
`info()` call holds across an open, a write and a close, and it reads the whole file into a list — so
extending it to a second file would double a lock-holding full-file scan on the very route an operator
polls while diagnosing a wedged frame, which is the hazard `DiagnosticsReport.tailLog` exists to avoid.
A `?half=rotated` parameter would only let you watch the *current* rotated half, and the history it
would recover does not exist: `rotate()` deleted the generation before it. That is a retention change
in `AppLogger` — more generations, more disk on the 4.8 GB `/data` this app already fills to within its
128 MB cache floor, and more bytes for a 1500 ms budget to read — not a matching one, and it is out of
scope here. Read the coverage line as a statement about the report, not a promise the HTTP route keeps.

**What is never in one.** No collector reads `configuration.json`, SharedPreferences, or any
credential — the invariant is asserted against the rendered text in `DiagnosticsReportTest`, so a
future section cannot quietly break it. The banner at the top of every file names the fields an
operator may want to blank before publishing a report on a public issue: `network.wifi.ssid`,
`network.wifi.ip`, `device.name`, `media.current.originalFileName`.

**Retention**, enforced after every successful write: 30 days, 8 MB total, 40 files, oldest first. The
newest non-`manual` report is never evicted — otherwise taking a routine snapshot would be the thing
that deletes the evidence an issue was filed about — and no *capacity* gate may remove the newest
report of all, while retention may. See `DiagnosticsReport.prune` for the three gates.

**Reading them**: the routes are at the top of this document. Ungated like `/crashes`, for the same
reason: the frame you need the report from is the one whose screen you cannot reach. `/state`'s
`diagnostics.store` block summarises the store without opening a single body.

What the JVM tests do not cover is a report written by a real wedge: drive one with
`POST /control?action=watchdog&level=5` on a debug build (*Reboot the frame* on to get `reboot`, off
to get `exhausted`), then read `/reports` after the frame comes back. The file is the record of that
decision, and `latestIsReboot` in `/state` says whether the newest one is it.
