# EO1 and EO2 Replacement APK

Replacement Android software for the Electric Objects **EO1** and **EO2** picture frames, which stops
them depending on a vendor cloud that no longer exists. It is a rewrite of
[spalt/EO1](https://github.com/spalt/EO1).

Where the pictures come from is your choice: files you upload straight to the frame over your own
LAN, an [immich.app](https://immich.app/) server you host, a [Flickr](https://www.flickr.com/) stream
you point it at, or web pages. All four merge into one rotation. Nothing in this app contacts a host you
did not put into its configuration, and it ships no credential of its own for any of them — every key,
password and address is yours to supply.

There is a short front page for all of this at <https://aphex3k.github.io/EO1/> — it is a card, not a
manual, and everything it says is expanded in the documents linked at the end of this one.

![photo of eo1 custom app development](docs/assets/IMG_1451.jpg) ![photo of eo1 running custom app](docs/assets/IMG_1452.jpg)

This concept guarantees that you control all aspects of the images displayed on your EO1 and/or EO2 and they will never go offline or stop displaying art ever again, because someone else decided to do so!

## Four sources

| Source | What you must have | What appears |
|---|---|---|
| **Files you upload to the frame** | Nothing but the frame and a browser on the same LAN. No server, no account, no password, no TLS — a connected LAN is enough | Every accepted file, straight off the frame's own storage |
| **An Immich server** | Immich **3.x**, and an account's email and password — there is no API key | Everything that account can see, minus trash and archived/hidden |
| **A Flickr stream** | A Flickr **application key** (free for non-commercial use, applied for under your own account) and the photostream or album to show | That stream's public photos marked Safe, at **1024px or smaller** — see [the Flickr section](#add-a-flickr-stream-optional) for why the size is Flickr's rule and not this app's |
| **A web page** | A URL something serves | That page, rendered fresh each time it comes up |

> **Uploads do not start working by themselves.** A frame's files only rotate once its configuration
> holds a backend entry of type `local`. Nothing writes that entry for you — not the upload, not a
> reboot — and until it exists, an uploaded file sits safely on disk, lists normally in the page's
> Files tab, looks perfectly healthy, and never reaches the screen. The options dialog's
> **"+ Add Local uploads"** button writes it in one tap, and that tap is the entire configuration of
> a serverless frame. [Why it needs hands once](docs/SETUP.md#the-one-step-that-needs-hands).

## Getting pictures on it with no server

Two minutes of this needs a browser; the first step needs the frame in your hands.

1. **Install the APK, once.** How depends on the board: [Setup for EO1](docs/SETUP.md#setup-for-eo1)
   (the ROM's own browser, a keyboard and mouse via OTG) or [Setup for EO2](docs/SETUP.md#setup-for-eo2)
   (`adb install -r`). Everything below needs only a browser.
2. **Power-cycle it.** The app is the HOME replacement, so it takes the screen. On a frame with
   nothing usable configured, the options dialog opens on the **Media** tab by itself — nothing to
   press, nothing to type.
3. **Press "+ Add Local uploads", then Save.** No server, no username, no password, no token.
4. **Read the address off that screen.** The dialog shows a `Wi-Fi IP:` line on every build, with
   nothing to enable. *Optional, and cheapest while you are there:* tick **Trusted Network**, which
   additionally prints the configuration token under it — the one credential that turns the page's
   reads into writes.
5. **Open `http://<frame>/` from any device on the LAN** — if that is refused, `http://<frame>:8080/`.
   No token, no flag, no login. The page header then names the address and port that actually bound.
6. **Select the photos, then press Start upload.** Nothing is sent until you press it; after that they
   go up **one file per request**, each with its own progress, and appear in the page's Files tab as
   they land. **Retry failed** re-sends only the ones that did not.
7. **They reach the panel within one interval** (minutes; default 5) — or when you press **Next**.
   New files are interleaved into the current cycle's unshown tail, so an upload may not be the very
   next picture.
8. **To replace a photo, Delete the old one first.** Re-uploading a name that is already there lands
   as `name_1.jpg`, and both stay in the rotation.

Uploads survive a self-update (install is `pm install -r`, and `/data` is untouched). A factory
reset, an uninstall, or *Clear data* erases them: they live inside the app's private directory.

## What the frame can show

The frame has no transcoder and resizes nothing — the file that arrives is the file that displays. So
these limits are yours to hit, and they appear in no other document:

| | Accepted | Recognised and then refused |
|---|---|---|
| **Stills** | `jpg` `jpeg` `png` `gif` `webp` `bmp` `dng` | `heic` `heif` `avif` — named HEIF/AVIF stills, undecodable here |
| **Video** | `mp4` `mov` `m4v` `mkv` `avi` `ts` `webm` `3gp` `mpg` `mpeg` | `h265` `hevc` `av1` — the extension names the codec itself |

A `.mov` or `.mp4` is a container, not a verdict: once it is on disk the sample description decides,
which is what catches the everyday iPhone file. That is deliberate — a name that *could* hold a bad
codec is never treated as proof that it does.

**Encode targets.** JPEG or PNG for a still. For video: H.264 in `mp4`/`mov`/`m4v`, longest side
**at most 1920 px**, **1080p30 or below**, and **under 15 Mbit/s** — and shaped like the panel it is going
to hang on: a portrait frame wants 9:16 specifically, not merely "portrait". There are three independent
ceilings, and a clip has to clear all three:
- **Sustained throughput** — 300 000 macroblocks a second: 1080p29.97 is 244 555 and plays at 1.00x,
  while 1080p59.97 is 489 355 and runs at **0.13x** — slow motion, forever, with no error raised. 720p60
  fits where 1080p60 does not.
- **Sustained bitrate** — 15 Mbit/s (the average the video track carries): 14.4 measured buttery, 15.6
  measured choppy on the same hardware. This one catches files that pass every size and frame-rate rule —
  a 1080p30 encode at 20 Mbit/s is fine on throughput and still rerouted.
- **Shape** — a clip whose *displayed* aspect is not the panel's own shape can only be drawn by the
  platform MediaPlayer (TsPlayer cannot turn or scale anything), and that pairing runs below realtime here,
  so the clip is shown from the server's smaller stream instead. "Not the panel's shape" is broader than
  "hung the wrong way round": a square, a 3:4 and a 2.4:1 letterbox all fail it on a 9:16 panel, and each
  is then center-cropped to fill — which keeps 56% of a square's width, so compose for the crop. A 1920x1080
  file that its own display matrix turns to 1080x1920 matches a portrait frame and is untouched, and so is
  macroblock padding: a 1920x1088 encode counts as native, within the 3% band that exists for exactly that.
  Because the crop's cost follows the clip's *shape* rather than its size, this ceiling now applies at
  640x640 as much as at 1080p — on a frame that has both engines. An EO1 only ever has one, so it keeps the
  older 1080p-only treatment and will still play a small non-native clip as its original.

A clip over any of these is not refused, it is shown from the server's lower-bitrate playback stream —
but only where such a stream exists; if the server has nothing transcoded, the clip plays as it arrived.
Files above 1 GiB are never fetched.

Three things people get wrong:

- A still is **center-cropped to fill** a portrait 1080x1920 panel, never letterboxed. Video behaves the
  same way now: anything not already the panel's own shape is cropped to fill rather than shown whole with
  bars. Compose for that — if the edges matter, make it 9:16.
- A video holds the whole interval and loops inside it, **muted** — and an EO1 has no audio output at all.
- An upload request that breaches a cap lands **zero** files, not a partial batch: 32 files
  (`MAX_UPLOAD_PARTS`), 512 MB each (`MAX_UPLOAD_BYTES`), 2 GB in one request
  (`MAX_UPLOAD_TOTAL_BYTES`) — everything is parsed into a staging area before any file is renamed.
  The page cannot put you in that position: it sends one file per request, and it reads those numbers
  from the frame (`GET /boot`) rather than copying them out of this document, so what it warns you about
  is what this build enforces. A `POST /upload` from anything else still can, which is why the route
  keeps checking.

And the consequence of having no server behind you: an uploaded clip is never routed to a lighter
copy, because there is no fallback source to route *to*. A file that is merely too heavy displays in
slow motion and nothing marks it as incompatible. With Immich that same file would be re-fetched as a
server transcode.

## When a photo doesn't show up

1. In the page's Files tab, look for **`<name>.incompat.txt`** beside the file that never appeared, and
   press **Read** on it (or open the **out of rotation** badge on the blocked file's own row). It carries the file's size and dimensions, the exact reason, a fix instruction, and a
   JSON block naming the model, Android version and app build — everything needed to file a bug
   report without going near the frame.
2. Apply its fix (JPEG or PNG; H.264 in MP4, long side ≤ 1920 px) and re-upload.
3. Or just **delete the `.txt`** — the frame re-checks the file on the next tick. Writing one by hand
   is a supported way to bench a file or keep it out of the rotation.

Two cases a report cannot cover, stated rather than papered over: a clip that is merely too heavy
gets no report at all (see above), and a file that fails *while being displayed* — as opposed to
being rejected when scanned — writes nothing and is retried every cycle. Marking it incompatible is a
no-op for a local file, so there is no tag to look for; the `flagged … in backend 'local'` line that
gets written anyway describes a tag that was never made, and it lands in logcat only — the ~13-minute
buffer, not `/logs`.

A report appears within a tick of the file's first scan, not the instant you upload. The minute after
an upload is too early to conclude it is broken.

## Which frame is this?

| | EO1 | EO2 | What it means |
|---|---|---|---|
| Soft-touch buttons | Two (top toggles the screen, BACK steps brightness; both within 250 ms checks for updates) | None | On an EO2 every one of those is a button on the web page |
| Light sensor | Yes | No | EO1's brightness floor rides ambient lux; on EO2 the floor *is* the brightness |
| TCP adb | Not configured — connecting gives `ECONNREFUSED` | Listens on 5555 from boot, unauthenticated | Silent updates work unattended on EO2; on EO1 only if you opt in twice. On EO2 that exposure is the shipped state |
| Web page port | 80, else 8080 | 8080 | The page header and `/state` say which won |
| Installing | Browser sideload over OTG | `adb install -r` | [Setup](docs/SETUP.md) |
| Touchscreen | No | No | A pointer appears in exactly one step, ever |

The board is detected from `Build.DEVICE`/`Build.MODEL`, and all of it sits behind
`HardwareCapabilities` flags. Reachable but not in front of you? `GET /state`'s `capabilities` block
answers `lightSensor`, `screenBrightness`, `brightnessButton` and `powerButton` without anyone
walking to the wall. Evidence for the whole table is in
[docs/EO2-CAPABILITIES.md](docs/EO2-CAPABILITIES.md).

## Day to day

**Rotation.** The merged pool is shuffled once and consumed **in order**, so every asset shows exactly
once per cycle; at the end of a pass the catalogs are re-fetched and the pool re-shuffled. It is not
random per tick — a photo cannot come up twice while the rest of the shelf waits, and that holds even
for a library where the same picture is listed by two different queries. The `interval` is in
**minutes**, defaults to
**5**, and is clamped to at least 1. The next asset is prefetched right after each display, so a
rotation is normally a cache hit and dwell time never waits on a download. Uploaded files **join** on
the next tick, with no restart. **Deleting** is different: the tick that noticed deletions only ever
*adds*, so the removed file stays a record in the current pass until the next pool rebuild, at the end
of the cycle. When its turn comes the frame finds no bytes, logs the failure, and moves straight on to
the next asset — a gap in the pass, never a blank panel.

**Quiet hours.** `quietHours` is a list of 5-field cron expressions (`minute hour day month weekday`);
the screen is off whenever **any** expression matches the current minute in `selectedTimeZoneId`, so
overlapping windows simply OR. `* 22-23,0-6 * * *` = off every night 22:00–06:59; `0 13 * * 1-5` = off
weekdays at 13:00. While the panel is off the rotation does not advance, so a frame wakes on the
*next* asset in the pass — not the one that would have shown at 03:00.

**Brightness.** Eight steps from 0.3 to 1.0, held as a per-device step index in the app's own
preferences — never in `configuration.json`, never exported. On an EO1 that index is a **floor** the
light sensor lifts toward 1.0 between 0.175 and 150 lux; on an EO2 the floor *is* the brightness, and
the page's **Brightness** action is the only control that frame has. BACK steps it on EO1, and its
wrap from the top back down to 0.3 is intentional — it is how a frame comes back down.

| From a keyboard (EO1) | From the web page (either board) |
|---|---|
| `C` options · `SPACE` screen · `S` next · `U` check updates · `F2`/`F4` | **Next** · **Screen** · **Brightness+** on the Info tab; **Check for updates**, and while something is staged **Install on the frame** and **Discard staged**, on Settings |

### The MQTT tab

The options dialog's second tab is real, and is named in no other document. Pointing it at a broker
makes the frame subscribe to `sonos/+` and paint a now-playing banner — track title, artist, group
name, one row each — over the current picture for the track's duration, then fade it. A state that
yields nothing readable draws nothing rather than an empty box, and a state that says nothing about the
track leaves the card already up alone. It is a display overlay, not
a control plane: no MQTT message rotates, installs, reconfigures or wakes anything, and nothing
outside the banner reads the payload. It is inherited from a Sonos experiment the upstream project
began, and it stays completely inert until you name a broker.

## The frame's web page

Every frame runs one, from the first launch, with no setting that turns it off. It listens on port
**80** and falls back to **8080** when binding fails — which it does for a sideloaded install, where
the low port answers `EACCES` — and both its own header and `/state`'s `app.webPort` report which one
won. It is plain HTTP with no login, reachable by anything on the LAN: **treat the network as the
perimeter.** It is one static shell with six tabs — **Info**, **Preview**, **Backends**, **Files**,
**Settings**, **Diagnostics** — that reads everything from the JSON routes, and it is written for a phone
rather than for the frame that serves it. **Preview** is the one that looks at the wall: the stage takes
the hung panel's own aspect ratio and aspect-fills it the way the panel does — `centerCrop` for images,
`aspectScale` about the view centre for video — so what you see is the crop the wall makes, not a
friendlier letterboxed version, and the caption states how much of the decode that crop discards. Clips
and animated images loop, because the frame loops them. Every fact the app already publishes about the
asset sits beside it, and the page asks the frame for no byte it does not already have on disk. A
photograph loads by itself; a clip waits for *Load video preview*, because a streaming video occupies one
of the frame's three web workers for its whole length and the server answers no partial request, so a clip
is one sequential read rather than a player with a scrubber. An uploaded or cached file
is served **inline** only when its type is one a browser draws rather than runs — `image/*`, `video/*`,
`text/*` — so the page previews the newest upload and reads a sidecar report instead of saving them;
anything else, including any extension the frame's content-type map does not know — which covers an
original named `.heic` on the wall as honestly as an odd upload — stays a **download**, because those bytes
would otherwise be sniffed into something executable at the frame's own origin, which is the origin that
holds the configuration token. Every response also carries `X-Content-Type-Options: nosniff` for the same
reason. The buttons that *should* download carry `?dl=1`, and crash and diagnostics reports always arrive
as attachments. The frame's screen is the gallery; the page is the loading dock, and a preview wall for
what is safe to preview.

| Needs | Routes |
|---|---|
| Nothing | upload, files, delete, control (next/screen/brightness/config), state (with `?skip=` for the blocks a phone does not display), boot, logs, crashes, reports, *Capture now*, health, and a read of the media cache the **Preview** tab shows the wall from (`GET /cache/<name>` — one cached artifact by name, no delete beside it) |
| *Trusted Network* **+** the per-device token | `/config`, config download and import, `POST /update`, `POST /devicename` |
| Debug builds only | `keyevent`, `watchdog`, `action=show` |

Two seams worth knowing before you need the page: the configuration **token** is readable in exactly
one place — the dialog's Media tab, and only while the flag is *already* on — and that flag has no
browser route at all, since the options dialog is its only writer. So **adding a second source or
changing the interval is the one thing that still needs hands.** Everything else, including deleting
a photo, does not. Every delete on the frame — a crash report, a diagnostics report, an uploaded
photo — asks the same same-origin question, which closes the one gap this document used to record as
deliberate: erasing a person's photograph used to be the only destructive route that checked nothing,
and the check is about *someone else's page*, not about you, since a script with no `Origin` header
still gets through on all three.

The full route-by-route reference is [docs/WEBSERVER.md](docs/WEBSERVER.md).

## Multiple media backends

The frame's configuration holds a list of **media backends**; the rotation pool merges the catalogs of
all of them into one shuffled pass. Any number of Immich hosts is allowed, plus one optional **local**
backend for files uploaded through the frame's [LAN web server](docs/WEBSERVER.md) — it joins the
rotation as an equal peer and needs no account — plus any number of **flickr** backends, each reading one
photostream or album, and any number of **web** backends, each showing one web page.

Template: [`configuration_example.json`](configuration_example.json).

```json
{
  "selectedTimeZoneId": "America/Los_Angeles",
  "quietHours": ["* 22-23,0-6 * * *"],
  "interval": 5,
  "backends": [
    { "type": "local", "id": "local" },
    { "type": "immich", "id": "immich-1", "host": "http://immich.local/", "userid": "frame1@example.com", "password": "secret", "apiVersion": "auto" },
    { "type": "immich", "id": "immich-2", "host": "https://other.example.com:3001/", "userid": "frame2@example.com", "password": "secret", "apiVersion": "3.1.0" },
    { "type": "flickr", "id": "flickr-1", "apiKey": "0123456789abcdef0123456789abcdef", "source": "https://www.flickr.com/photos/you/" },
    { "type": "web", "id": "web-1", "host": "http://192.168.1.20/dashboard/" }
  ]
}
```

- **Local backend** — optional, at most one (`"type": "local"`), and it is always valid with no host,
  user or password. **Its existence is what turns uploads on**: files uploaded through the web server
  appear in the rotation on the next interval tick, no restart — while a *deleted* file stays in the
  current pass until the pool is rebuilt at the end of the cycle. Unlike
  an Immich asset, an uploaded file that fails the compatibility check is *removed from the pool* by
  its sidecar report rather than merely tagged for a human — the exclusion is stronger, and it is the
  one door back in.
- **Enabled** — every row carries an `enabled` flag, default true, and an absent key means true, so a
  config written before the flag existed keeps its backends running. A backend switched off costs only
  its own assets, and the entry stays in the document, so switching it back is a checkbox rather than
  an edit. The page's config editor renders one for `immich`, `flickr` and `web` rows and **none** for the
  local row — the entry's existence is that row's switch — though a hand-written `"enabled": false` on a
  local entry is still honored.
- **`apiVersion`** — per backend, so one frame can point at servers of different vintages. `"auto"` (the default) probes the server's version on first contact and uses the matching client; a pinned semver like `"3.1.0"` skips the probe and selects the client for that band (the current band is **all of 3.x**). A version newer than the band is served best effort by the newest client with a compatibility toast; only a version older than every band — or a backend that genuinely fails — disables just that backend, while the others keep rotating.
- **Flickr backend** — `"type": "flickr"`, holding `apiKey` (a Flickr *application* key — it identifies
  your app, not a user) and `source` (a photostream or album URL, a username, or an nsid). It needs no
  server of ours, no account login, and no `host`: the endpoint is a constant, so there is nothing to
  mistype there. What it cannot do is stay secret-free in spirit — the key sits in `configuration.json`
  like every other credential — and it shows **public, Safe-flagged photos at 1024px or below**, because
  an unauthenticated call sees only Safe content and Flickr restricts larger files to paying accounts.
  Both limits are stated on the frame (options dialog's About tab, `/state`, `/logs`) rather than left as
  a mystery short list. A photo an owner asks to have removed is forgotten durably: see
  [docs/WEBSERVER.md](docs/WEBSERVER.md#removal-requests-and-why-a-delete-is-not-one).
- **Website backend** — `"type": "web"`, **one entry per page**, `host` holds that page's address used exactly as written (no trailing `/` is appended), and nothing else is needed — no account. What that engine can actually render, and how a dead page is abandoned, is [its own section](#show-a-web-page-limited).
- **Quiet hours** — a list of 5-field cron expressions, evaluated in `selectedTimeZoneId`; the matching rules and examples are under [Day to day](#day-to-day). Old `startQuietHour`/`endQuietHour` values are migrated to the equivalent expression on load; a single whole-hour window is mirrored back into those fields on save so older APKs keep working.
- **Legacy configs** — an old file with flat `host`/`userid`/`password` is migrated on load to a single `immich-1` backend and rewritten on disk; the flat fields are kept mirrored on save so older APK versions can still read the file.
- **Editing** — three routes: the options dialog's Media tab, which opens by itself on a frame with no
  valid backend (or on `C` on a connected keyboard); the `config` control route typed into any
  browser — `http://<frame>:8080/control?action=config`, which raises that same dialog on the frame's
  screen (the page has no button for it; it is a URL) — though operating it still needs a pointer, and
  the page's own editor needs *Trusted Network*, which has no browser route; or
  editing `configuration.json` directly, which on an EO2 is a `adb push` and a reboot.
- If a backend's server is unreachable or a credential is wrong, that backend is skipped for the cycle and the rest keep rotating. A web page that fails to load is abandoned the same way: the frame shows the next asset in the pool instead of a blank panel and retries the page on its next turn.

## Add an Immich server (optional)

Uploads need nothing, so this section only exists because a server buys three things a frame holding
its own files cannot: a phone app that pushes into a library you already maintain, one source feeding
several frames at once, and a server that can transcode for you.

- **Server** — Immich **3.x** — anything from **3.0.0** up to **4.0.0** (endpoints verified against the **3.3.3** OpenAPI spec). Immich's HTTP API does change between major releases: a server newer than anything this build knows is still tried, with a one-off compatibility toast, and the photos rotate if it works. A server older than 3.0.0 is skipped with a toast, since its API predates this app.
- **Login** — the configured **email and password**, and nothing else: there is no API-key field
  anywhere in the model, and an entry without both is invalid. Keep in mind that this password is
  stored in clear-text on the frame. Everyone with access to your device can recover the password!
  The pair is spent once at the login endpoint and the token it returns rides on everything after, so
  rotating the password and typing the new one into the config takes effect on the next tick with no
  reboot. A failed login cools down for 60 seconds rather than retrying.
- **Scoping is a limit, not a setting.** No album, tag or favourite filter exists: the pool is every
  asset in every album the account owns or is shared into, plus the whole visible timeline, minus
  trash and archived/hidden. So **a per-frame account fed by shared albums is the only way to aim a
  frame at particular pictures.**
- **Many frames, many hosts.** `apiVersion` is per entry, one frame can mix server vintages, and a
  dead backend costs only its own assets.

### Managing multiple frames with Immich

In a situation where you will want to manage multiple EO2s (or when you want to have granular control on what a single EO2 displays) you'll want to create an immich account for **each EO**. These accounts should be separate from your master (admin) account that manages the immich instance. In the immich Administration area, click the "Create User" button and name it for the EO2 (eg EO2-LivingRoom). _at the point of writing this, each account requires a separate email address, however in my testing this address is not used and does not need to be verified. If this changes in future versions of immich, you'll have to provide unique emails for each EO._ Use the created email/password combo for each EO2 as that device's `immich` backend entry in its `configuration.json` (one backend per device is the typical setup; extra backends can be added in the file or the options dialog). Create separate albums for your pictures — either organized as previously on the electricobjects website (each album is a playlist) or create albums specific for each device. Choose the album you want to show on each device, click the Share icon in the up-right of the immich app, and choose the account associated with the device. The app will only be able to see content from your immich database that is shared with it.

<img src="_img/single_user.png" width=403/> <img src="_img/multi_user.png" width=403/>

Then give each frame a name, so you can tell them apart without a DHCP lease: the options dialog's
**About** tab has a *Device name* field, and so does the frame's own web page (`POST /devicename`,
once *Trusted Network* is on). The label is stored on the device and never in `configuration.json`, so
it cannot be copied to another frame by an import — it appears in the frame's debug overlay and in the
web page header, which is what makes `http://192.168.1.87:8080` announce itself as the kitchen. A frame
with no name still says where it is: the options dialog's first tab prints its Wi-Fi address on every
build, so no router's DHCP table is needed to find one you have never configured.

> **Why an album's pictures are not privileged.** Immich answers a catalog with the album listings
> *and* the whole timeline, so a shared picture is named twice in one response. The rotation pool
> dedupes by asset key, so each one still takes exactly **one** slot in the pass — being filed in an
> album changes what the frame is allowed to see, never how often it shows. Two frames of the same
> photo from two different *hosts* are two assets, and both stay.

### When an Immich backend misbehaves

| What you see | What it means |
|---|---|
| A compatibility toast naming a version | The server is newer than every band this build knows. It is served best effort by the newest client and keeps trying — this is a notice, not a failure |
| A login failure in `/logs` | Bad credential or unreachable host; that backend is skipped and retries after a 60-second cooldown, while the others keep rotating |
| An asset tagged `EO1_INCOMPATIBLE` in your library | The frame tried everything it had and could not display it. The tag is **write-only**: the app never reads it back as a filter and re-tags an already-tagged asset, so a fixed asset needs no app-side unfreezing — and a stale tag cannot retire one that works. For video, what usually fixed it is the server's transcoding settings, not the frame |

HTTPS against that server is a separate problem with its own answer: the ROM's certificate store dates
from about 2013, and the app adds current roots to it for its own connections — see
[docs/TRUST.md](docs/TRUST.md). The server does **not** have to weaken itself: TLS 1.2 is enabled on
the frame side, forward secrecy is kept, and what remains is a matter of which gate your host trips.

### Known issue: some videos play corrupted

Some clips from an Immich server start clean and turn into a mosaic of large blocky, posterised colour
patches about a second in, and stay that way for the rest of the clip. The same file plays correctly on
a computer, and decodes without a single error if you download it. **Nothing is wrong with your file —
the frame did not show it.**

Two of the frame's routing rules hand a video to Immich's `GET /api/assets/<id>/video/playback`
endpoint instead of the original: a video track above 15 Mbit/s, and any clip whose shape is not the
panel's (on a portrait-hung frame, that is *every* landscape clip). That endpoint answers with a server
transcode, and a transcode can be **fewer bytes and harder to decode at the same time.** Measured on
the frame's own two cached copies of one affected asset (27 MB original, 2.9 MB transcode):

| | the original you uploaded | the transcode the frame showed |
|---|---|---|
| H.264 profile / level | High / 4.0 | High / **5.0** |
| B-frames | none | **3-deep reorder** |
| pictures held as references | 1 | **5** |
| recovery points (IDR) | one every 30 frames | **one for the entire clip** |
| video bitrate | 15.8 Mbit/s | 2.3 Mbit/s |
| frame rate | 29.97 | ~16 |

These boards carry 2013-generation video decoders, and High profile at level 5.0 with a five-frame
reference pool is beyond anything this hardware has ever been measured with. The reason the corruption
does not clear itself is the fourth row: the transcode holds **one** recovery point, so once the decode
goes wrong there is nothing left to reset it and the remaining frames are all error-concealment. Their
originals, by contrast, carry a recovery point every second — which is why the same content is fine
until it is re-encoded. Sampled across 16 transcodes cached on one EO2: **11 were High / level 5.0**,
most with only 1 to 3 recovery points for the whole file.

Three things make this hard to see coming, and they are worth knowing before you spend an evening on
your library:

- The frame's header probe reads coded size, rotation, frame rate and byte total from the file's
  `moov`. It never reads the codec **profile, level or B-frame structure**, so no rule in this app can
  see the property that broke playback — the rule that chose the transcode was comparing bitrates, and
  on that measure the transcode looked better.
- On the page, in `/state` and on the debug board the only thing naming the bytes on the wall is the
  **file name**: a `_fb` suffix means you are looking at the server's transcode. The word `ORIGINAL`
  printed beside it is the display ladder's rung, not the source, and it prints `ORIGINAL` for a
  transcode too.
- Transcode downloads are exempt from the checksum-and-size validation applied to originals — the code
  assumes they are always re-fetched — so a transcode the frame cannot decode is not retried; it is
  reused from the cache until the cache evicts it.

**What you can do today: transcode less.** Your Immich server's video transcoding settings (target
resolution, preferred codec, bitrate or quality, and whether transcoding runs at all) decide the
artifact every frame receives. Leaving 1080p H.264 originals alone makes the frames show the file you
uploaded, and then the only remaining failure is the honest one: a clip above 15 Mbit/s plays slowly
instead of corrupted. That is a server setting, not an app setting, and it affects every client of that
server.

To check your own library (EO2, `adb` as root):

```bash
adb shell ls -l /data/data/com.aphex3k.eo1/cache/ | grep _fb.mp4
adb pull /data/data/com.aphex3k.eo1/cache/<asset-id>_fb.mp4 .
ffprobe -v error -show_entries stream=profile,level,has_b_frames <asset-id>_fb.mp4
```

`profile=High level=50 has_b_frames=3` is the shape in the table. What is **not** established is which
of those three differences the decoder actually chokes on — settling that needs a decode on the board,
and no measurement available here can decide it.

## Add a Flickr stream (optional)

One credential and one address, and no server of yours: a Flickr **application key** (free for
non-commercial use, issued to your own Flickr account) plus the photostream or album to show. Either the
options dialog's **Basic** tab → *+ Add Flickr*, or `"type": "flickr"` in
[`configuration_example.json`](configuration_example.json)'s shape, applied by hand. Step-by-step, with the
form's caveats stated honestly, is in [docs/SETUP.md](docs/SETUP.md#flickr-getting-a-key-and-what-it-will-and-will-not-show).

What appears, and why those two limits are not bugs to file:

- **Public photos marked Safe.** The frame calls Flickr's API without a user login — there is no login
  handshake a chrome-less frame could complete — and an unauthenticated listing sees only public, Safe
  content. A stream that looks shorter than the library is that filter, and the frame says so rather than
  rotating quietly through a subset.
- **1024px on the longest edge.** Since May 2025 Flickr restricts originals and anything above 1024px to
  **paying accounts** — Creative Commons-licensed and Flickr Commons photos excepted. This is a rule about
  *the account being read*, not about this app's registration, and it is the whole of the "Flickr requires
  Pro for third-party apps" complaint that prompted this feature. Nothing in this app can lift it; a Pro
  or CC account simply shows larger files.

The other half of that complaint — that only three or four frames could be running at once — was a traffic
shape, and it is fixed here by design: this backend asks Flickr for its catalog **once per pool rebuild**
and makes no request per rotation tick and none per asset. Several frames on one household key is therefore
several clients, not several pollers.

Photos the frame has already fetched are cached on the frame like any other source, and the retention rule
is Flickr's, not the app's: a photo idle for 30 days gives up its cached copy, a photo still in rotation
does not churn, and a photo that has been deleted or made private is freed at the next pool rebuild. If an
owner asks for a photo to be removed, the page's gated Backends tab has a **Removal request** card:
paste the asset key — or leave it empty to forget everything that backend has ever listed — and press
**Forget**, which stops showing it permanently instead of re-downloading it on the next rotation. A
Flickr row also carries its own **Forget this backend** button.

## Show a web page (limited)

The least first-class source there is, because a page needs a server by definition. One entry is one
page is one asset in the pool — so with 300 photos and 2 pages, each page shows about once every 150
intervals — and it holds the screen for a whole `interval`.

A web asset has no bytes: it is never downloaded, cached, integrity-checked or codec-checked, and it
is fetched fresh every time it comes up, which is the point. The engine is Android 4.4's Chromium 33,
with JavaScript and DOM storage on, local-file and content access off, `alert`/`confirm`/`prompt`
auto-cancelled so an unattended frame never waits on a dialog nobody can dismiss, and any
`market:`/`tel:`/`intent:`/`mailto:` link swallowed rather than ejecting the frame from HOME. Plan on
LAN dashboards and deliberately legacy pages, not modern SPAs.

An `https://` page depends on the ROM's 2013 store: the shipped root bundle does **not** reach this
browser, because Chromium validates inside its own engine and ignores any Java trust manager. No app
update changes that.

When a page errors, or paints nothing for 30 seconds, the photo underneath is revealed and the pool
moves on — at most 3 dead pages are walked per cycle, so a server that is down cannot stall a frame.

## Living with it

**It recovers itself.** A watchdog runs on its own timer — off the main thread, because the main
thread is one of the things it watches — and climbs one rung per wedge:

1. force a rotation
2. tear the player down and redraw
3. repair Wi-Fi
4. restart the app
5. reboot the device — **only with your permission** (the `autoReboot` checkbox, off by default; the four rungs above are unaffected by it)

It starts watching after the larger of 20 minutes and three intervals, and a reboot rung that reboots
nothing still writes a report first.

**It leaves evidence.** `/crashes`, `/reports`, and the page's **Capture now** button are deliberately
ungated, because the frame you need a report from is the frame whose screen you cannot reach (one
capture per 30 seconds; reports kept 30 days and 8 MB, crashes 14 days and 4 MB). `logcat` holds about
13 minutes on these devices, so the app's own rolling log file and those two stores are what survives
to the next morning.

**TLS, in four sentences.** The ROM's certificate store dates from about 2013 — 156 anchors measured
on a live EO2, 63 of them past their own expiry, and none of them Let's Encrypt's — so a modern
certificate was once simply unvalidatable. The app enables TLS 1.2 itself and merges current public
roots into its own connections, and merging may only ever *add*: a narrowed set would break hosts that
work today. Four gates decide whether a connection succeeds — anchors, cipher suites, the server's own
cipher policy, and a device clock this app never syncs — and a frame that cannot connect now says
which one: its backend record and its update error string carry a `[TLS gate: …]` note, and carry no
note at all when the failure was never about certificates. [docs/TRUST.md](docs/TRUST.md) explains the
four. A frame whose only source is its own uploads consults no certificate at all.

**Keeping it current.** The frame can update itself: manifest over plain HTTP, four verification gates,
headless install, and a forward-only rule that never downgrades or uninstalls. That is a chapter of its
own — [docs/UPDATING.md](docs/UPDATING.md).

## What this will not do

- **Android 4.4 / API 19 is a product constraint, not laziness.** Java only, no Kotlin, and the
  dependency pins exist for that SDK. The browser inside it is Chromium 33.
- **A few gigabytes of storage, and nothing is transcoded or resized on the device.** An EO2's `/data`
  partition measures 4.8 GB and an EO1 carries a 4 GB eMMC; what is *free* on any given frame is mostly
  this app's own media cache, which revolves to keep at least 128 MB free, so read it from `/state`'s
  `telemetry.storage` rather than from any figure a document quotes. There is no
  on-device FFmpeg. The per-file ceiling is the smaller of 1 GiB and your free space.
- **Video:** 1080p30 is the practical ceiling, and on a portrait frame 1080p video has to actually *be*
  portrait — or carry a display matrix that says so; HEVC, AV1, VVC, Dolby-Vision, and every HEIF or AVIF
  still never decode. ExoPlayer and Media3 are forbidden here — they hang this SoC's media stack until
  a power cycle, which is why playback runs on Amlogic's TsPlayer with a `MediaPlayer` fallback — on the EO2; the EO1's silicon has no TsPlayer and plays everything on `MediaPlayer`.
- **Files you upload live inside the app.** A factory reset, an uninstall or *Clear data* erases them.
  Every one can also be downloaded back off the frame through the files route, if you want a second copy.
- **The LAN server is unsecured plain HTTP with no login, by design.** Anything about this frame is
  visible to the whole subnet. Config routes, APK upload and the device name sit behind the flag and
  token. Every delete — uploaded file included — asks whether the request came from this frame's own
  page, but that is a guard against *another site's* form, not authentication: a client that sends no
  `Origin` header at all, which is what curl and a script do, passes. On an EO2, TCP adb is open on
  port 5555 as root in the shipped ROM, and no setting in this app turns that off.
- **An Immich password sits in cleartext in `configuration.json`.** There is no API-key alternative.
  A Flickr **application key** is stored the same way, and is a credential in the same sense: anyone who
  can read that file can use your key against your quota and your name.
- **No server is not the same as no network.** Rotation needs a connected link (API 19's `isConnected`
  — there is no reachability probe), so a LAN-only Wi-Fi network is enough and a dead one is not.

## Building

```bash
git lfs pull          # the Amlogic TsPlayer native library
./gradlew assembleDebug
./gradlew test
```

Modern Android Studio no longer supports the Gradle/SDK pins this project needs for IDE debugging. Use:

```bash
./deploy-debug.sh
```

That builds the debug APK (armeabi-v7a carries the Amlogic TsPlayer `.so`; arm64-v8a is a native-lib-free emulator fallback), creates or reuses an AVD named `EO1` (API 19) constrained like the real hardware, installs and launches the app, then attaches to logcat. Press **Ctrl+C** to stop and quit the emulator. A physical frame attached over USB wins over the emulator — that is the usual path.

On **Apple Silicon**, API 19 images generally cannot boot, and 32-bit ARM emulators are unsupported. After API 19 fails, the script falls back to AVD `EO1_API21` (`system-images;android-21;default;arm64-v8a`). The committed LFS TsPlayer `.so` is **armeabi-v7a** only (EO1 hardware); the arm64-v8a fallback has no native player, so the app falls back to `MediaPlayer` there. That path is an approximation for development, not EO1 fidelity. Debug APKs omit `maxSdk` so they can install on the fallback AVD; **release** builds still use `maxSdk 19` and armeabi-v7a only for real devices.

```bash
./deploy-release.sh
```

The same flow with `assembleRelease` — one implementation, selected by `VARIANT` inside `deploy-debug.sh`, because the logcat filter and the adb timeout policy are each one rule, not two. It differs where the variant differs, and the script says so when it hits each: it needs the `eo1.signing.*` keys in `local.properties` (a worktree has none — copy it over), it installs on real hardware or an API 19 AVD only (the arm64 fallback AVD cannot take an armeabi-v7a / `maxSdk 19` APK), it passes `VERSION_CODE=…` through as `-PVERSION_CODE` since a bare release build is `versionCode 1` and a frame running a published build would refuse it as a downgrade, and when the installed build's signature clashes with the APK's — which it does the first time a frame goes from debug to release, and the ROM reports it as `INSTALL_PARSE_FAILED_INCONSISTENT_CERTIFICATES`, inside the family that also means "corrupt file" — it removes the old build and installs the new one in one pass, copying `configuration.json` and the app's SharedPreferences to `deploy-backups/` first. Uploaded media, the downloaded cache and `files/eo1-app.log` go with the package and are not copied; pass `--no-uninstall` to refuse the removal instead. It deploys to a device; publishing a version for frames to download is [`./publish-update.sh`](docs/UPDATING.md#publishing-a-new-version-operator-side).

Releases are built and signed locally — there is no CI. See
[Publishing a new version](docs/UPDATING.md#publishing-a-new-version-operator-side).

## History

This repository began as a rewrite of [spalt/EO1](https://github.com/spalt/EO1), whose author started
from the same premise that keeps this one alive: an Electric Objects frame stopped displaying because
someone, somewhere, decided to stop the service behind it. Immich was the first source built, because
it was the answer to "where do the pictures come from now" for the people who had already left the
vendor cloud — and it stays a good one, especially for a library you already maintain on a phone. It is
no longer the premise. The frame carrying its own files is.

This repository is not the only answer to that. [EO1bian](https://github.com/eo1bian/eo1bian) boots a Debian
system on an EO1 from a USB stick, on its own terms: the frame's boot chip is never written, Android stays on
the frame and stays startable, and no vendor server stands between the frame and its pictures. The hardware
half is a stick and something to put it in the frame's micro-USB port; what you send from a phone lands on the
frame's own storage and plays with no internet at all. Its two conveniences are optional and are named where
they live: a gallery is a repository in your own GitHub account, and a live remote talks through a relay that
only ever sees encrypted bytes. It is one board's work, the EO1's i.MX6 — what an Amlogic EO2 will boot is
still an open question here, carried as a lead in [the research log](docs/RESEARCH.md), and nobody has tried
it. The credit runs both ways: EO1bian names this repository among the projects it stands on, and its author
opened [aphex3k/EO1#109](https://github.com/aphex3k/EO1/issues/109) to say so. Two efforts sharing a frame, not
a plan — and neither one's code is in the other.

## Further Reading

1. [Installing the APK](docs/SETUP.md) — EO1 and EO2 bootstrap, and writing config by hand
1. [Updating a frame](docs/UPDATING.md) — self-update, verification, recovery, publishing
1. [The frame's web server](docs/WEBSERVER.md) — every route, and what gates it
1. [TLS trust and the 2013 CA store](docs/TRUST.md) — why a modern certificate failed, and what fixed it
1. [TsPlayer and Amlogic video](docs/TSPLAYER.md) — playback, the failure ladder, the watchdogs
1. [EO2 capabilities investigation](docs/EO2-CAPABILITIES.md) — the evidence behind the parity table
1. [EO1 Hardware specifications](EO1-specs.md)
1. [External research log](docs/RESEARCH.md): what was read outside this repo in November 2026, what is
   still only a lead, and the probes that would settle it
1. [AGENTS.md](AGENTS.md) — repository map for AI coding agents

## Contribution

1. You can provide feedback by opening [Issues](https://github.com/aphex3k/EO1/issues) and describing an idea or problem.
1. You can donate in Dollar via [PayPal](https://www.paypal.me/aphex3k) or in [Bitcoin](https://getalby.com/p/michaelhenke).
1. If you happen to have a working but no longer needed EO1/EO2 picture frame, please reach out via email!
