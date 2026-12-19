/*
 * EO1 / EO2 frame control page.
 *
 * One file, no build step, no dependency. Everything it knows about the frame comes from the JSON
 * routes: /boot (identity and the upload caps), /state (everything live), /config (the editable
 * document), /files, /log*, /crash.json, /reports.json. Nothing here renders markup from frame or
 * operator text — every dynamic string reaches the DOM through textContent, so a file name, a device
 * name or an exception line cannot become an element. That is the whole escaping story: there is no
 * escaping table to forget, because there is no table.
 *
 * Floor is ES2017 (fetch, async/await), which is where the previous page already sat; Android 4.4's
 * Chromium 33 cannot parse any of it, so this page has always been for a second device and says so in
 * the HTML's noscript block.
 *
 * Costs the frame are counted in requests, not bytes: WebServer has three worker threads and closes
 * every connection, so /state is polled only while this tab is visible, only for the blocks the view
 * actually reads, and never while a modal is open on top of it.
 */
'use strict';

/* ---------------------------------------------------------------- transport */

var TOKEN_KEY = 'eo1.cfg.token';   // same localStorage key the old editor used, so no re-typing
var POLL_MS = 10000;

var boot = null;          // /boot, fetched once
var state = null;         // last polled /state document
var cfg = null;           // the loaded configuration document (only when it was fetched with a token)
var pollTimer = 0;
var lastErrorShown = '';

function token() {
  var t = '';
  try { t = localStorage.getItem(TOKEN_KEY) || ''; } catch (e) { /* private mode: no memory */ }
  return t.trim();
}

function rememberToken(t) {
  try { localStorage.setItem(TOKEN_KEY, t || ''); } catch (e) { /* as above */ }
}

/* Paths are literals rather than built strings, so that WebUiContractTest can prove the page only
   calls routes the server actually has. */
function withToken(path) {
  return path + (path.indexOf('?') >= 0 ? '&' : '?') + 'token=' + encodeURIComponent(token());
}

/**
 * A JSON request with the token already attached where the route wants one.
 *
 * @param tokenGate the route requires the configuration token; refuse locally, with the reason, rather
 *        than collecting a 403 whose text ("trusted network is off") reads like a frame fault.
 */
function req(method, path, opt) {
  var o = opt || {};
  var wantToken = !!o.tokenGate && path.indexOf('token=') < 0;
  if (wantToken && !token()) {
    return Promise.reject(new Error('configuration token needed — press “token” above'));
  }
  var url = wantToken ? withToken(path) : path;
  var init = { method: method, headers: {} };
  if (o.body !== undefined) {
    init.body = o.body;
    if (o.json) { init.headers['Content-Type'] = 'application/json'; }
  }
  return fetch(url, init).then(function (r) {
    return r.text().then(function (text) {
      var data = null;
      if (text) {
        try { data = JSON.parse(text); } catch (e) { data = null; }
      }
      if (!r.ok) {
        var msg = (data && (data.msg || data.reason || data.error)) || ('HTTP ' + r.status);
        if (r.status === 403 && !o.silent403) {
          msg += ' — ' + (token() ? 'token refused by the frame' : 'no token in this browser');
        }
        throw new Error(msg);
      }
      return data;
    });
  });
}

/* fetch() only rejects on a transport failure, so a 404 or a 500 resolves and its body is a perfectly
   readable string. Without this check a deleted file, a wedged route or a 403 renders the server's
   error text as if it were the report's contents — which is the one thing a person opens a crash body
   to avoid. */
var getText = function (path) {
  return fetch(path).then(function (r) {
    return r.text().then(function (text) {
      if (!r.ok) { throw new Error('HTTP ' + r.status + (text ? ': ' + text.slice(0, 200) : '')); }
      return text;
    });
  });
};

/* ---------------------------------------------------------------- small helpers */

function $(id) { return document.getElementById(id); }

/** Text only, always. There is no innerHTML in this file by design — see the header. */
function el(tag, cls, text) {
  var n = document.createElement(tag);
  if (cls) { n.className = cls; }
  if (text !== undefined && text !== null) { n.textContent = String(text); }
  return n;
}

function clear(node) { while (node && node.firstChild) { node.removeChild(node.firstChild); } }

function num(v, dflt) { return (typeof v === 'number' && isFinite(v)) ? v : dflt; }
function str(v) { return (v === undefined || v === null) ? '' : String(v); }
function bool(v) { return v === true; }

function fmtBytes(n) {
  n = num(n, -1);
  if (n < 0) { return '?'; }
  if (n >= 1073741824) { return (n / 1073741824).toFixed(2) + ' GiB'; }
  if (n >= 1048576) { return (n / 1048576).toFixed(1) + ' MiB'; }
  if (n >= 1024) { return Math.round(n / 1024) + ' KiB'; }
  return n + ' B';
}

/**
 * A duration. `ms` is the value and `dflt` what to print when the field was absent — absent is a real
 * answer on this document ("never measured"), and printing 0 for it would be the mistake /state itself
 * goes out of its way not to make.
 */
function fmtAge(ms, dflt) {
  ms = num(ms, NaN);
  if (isNaN(ms)) { return dflt === undefined ? '—' : dflt; }
  if (ms < 0) { return 'never'; }
  var s = Math.round(ms / 1000);
  if (s < 60) { return s + ' s'; }
  var m = Math.floor(s / 60);
  if (m < 60) { return m + ' min ' + (s % 60) + ' s'; }
  var h = Math.floor(m / 60);
  if (h < 48) { return h + ' h ' + (m % 60) + ' min'; }
  return Math.floor(h / 24) + ' d';
}

function fmtTime(ms) {
  ms = num(ms, 0);
  if (!ms) { return 'never'; }
  var d = new Date(ms);
  function p(n) { return (n < 10 ? '0' : '') + n; }
  return d.getFullYear() + '-' + p(d.getMonth() + 1) + '-' + p(d.getDate()) + ' '
      + p(d.getHours()) + ':' + p(d.getMinutes()) + ':' + p(d.getSeconds());
}

function fmtBool(v, yes, no) {
  if (v === undefined || v === null) { return 'unknown'; }
  return v ? (yes || 'yes') : (no || 'no');
}

/** A fact row. `tone` colours the value, never the label. */
function fact(dl, label, value, tone) {
  if (value === undefined || value === null || value === '') { return; }
  var row = el('div');
  row.appendChild(el('dt', null, label));
  var dd = el('dd', tone, value);
  row.appendChild(dd);
  dl.appendChild(row);
}

/**
 * Builds one fact card, and isolates it.
 *
 * This exists because of a failure seen on real hardware: a formatting helper was called with -1 in
 * its `digits` argument, `toFixed(-1)` threw halfway through the Info tab, and every card below the
 * first rendered as an empty box — while `node --check` passed, the JVM suite passed, and nothing in
 * review of that row looked wrong. One bad row must cost one card, not the whole tab, and a broken
 * card has to say so rather than look like a frame with nothing to report.
 */
function fillCard(id, build) {
  var node = $(id);
  if (!node) { return; }
  clear(node);
  try {
    build(node);
  } catch (e) {
    node.appendChild(el('div', 'bad', 'this card failed to render: ' + (e && e.message ? e.message : e)));
  }
}

var toastTimer = 0;
function toast(msg, kind) {
  var t = $('toast');
  if (!t) { return; }
  clear(t);
  t.appendChild(el('span', null, msg));
  t.className = 'toast' + (kind ? ' ' + kind : '');
  t.hidden = false;
  if (toastTimer) { clearTimeout(toastTimer); }
  toastTimer = setTimeout(function () { t.hidden = true; }, 9000);
}

function statusLine(id, msg, kind) {
  var n = $(id);
  if (!n) { return; }
  clear(n);
  n.appendChild(el('span', null, msg || ''));
  n.className = 'status' + (kind ? ' ' + kind : '');
}

/* The one error surface for a failed request. Repeats of the same message are swallowed, or a frame
   that cannot answer becomes a dialog per poll. */
function fail(where, e) {
  var msg = (e && e.message) ? e.message : String(e);
  var line = where + ': ' + msg;
  if (line === lastErrorShown) { return; }
  lastErrorShown = line;
  toast(line, 'bad');
}

/* ---------------------------------------------------------------- sheet / overlay */

function openSheet(title, build) {
  var o = $('overlay');
  clear($('sheetTitle'));
  $('sheetTitle').appendChild(el('span', null, title));
  var body = $('sheetBody');
  clear(body);
  build(body);
  o.hidden = false;
  // pollingWanted() refuses to poll while a sheet is up, so opening one has to say so out loud —
  // otherwise the rule only bites on the next tab switch and the sheet silently keeps whatever the last
  // poll left behind it.
  restartPolling();
}

function closeSheet() {
  $('overlay').hidden = true;
  var body = $('sheetBody');
  clear(body);          // stops any video the sheet opened
  restartPolling();     // the other half of the same rule: resume now, not on the next tab change
}

/* ---------------------------------------------------------------- views */

var VIEWS = ['info', 'preview', 'backends', 'files', 'settings', 'diag'];
var current = 'info';

/* The three legacy page URLs are the shell now (WebAssets.assetPathFor maps them onto index.html), so
   a bookmarked /crashes must land on the tab it used to be. */
var PATH_TO_VIEW = { '/logs': 'diag', '/crashes': 'diag', '/reports': 'diag' };

function pickInitialView() {
  var hash = (location.hash || '').replace(/^#\/?/, '');
  if (VIEWS.indexOf(hash) >= 0) { return hash; }
  var mapped = PATH_TO_VIEW[location.pathname];
  return mapped || 'info';
}

function showView(name, replace) {
  if (VIEWS.indexOf(name) < 0) { name = 'info'; }
  current = name;
  for (var i = 0; i < VIEWS.length; i++) {
    var v = $('view-' + VIEWS[i]);
    if (v) { v.hidden = VIEWS[i] !== name; }
  }
  var tabs = $('tabs').children;
  for (var j = 0; j < tabs.length; j++) {
    tabs[j].setAttribute('aria-selected', tabs[j].getAttribute('data-view') === name ? 'true' : 'false');
  }
  if (replace !== false) {
    // The hash is the only state the shell is allowed to write into the URL: a real route would be a
    // request to a frame with three worker threads, and a deep link is already handled by
    // pickInitialView().
    try { history.replaceState(null, '', '#' + name); } catch (e) { /* file:// or a hostile shell */ }
  }
  // Leaving Diagnostics ends its log follow rather than leaving it ticking at the frame.
  if (name !== 'diag') { stopLogFollow(); }
  onShow(name);
}

function onShow(name) {
  // Leaving the tab stops the clip: audio out of a hidden tab is not what anyone asked for, and the
  // stream holds one of the frame's three worker threads open while it runs.
  if (name !== 'preview') { pausePreview(); }
  restartPolling();
  // The preview is the one tab whose content is the thing that just changed, so don't wait up to a
  // full poll interval to show it.
  if (name === 'preview') { pollState(); }
  if (name === 'backends') { ensureConfig(); }
  if (name === 'settings') { ensureConfig(); loadFontFacts(); }
  if (name === 'files') { loadFiles(); }
  if (name === 'diag') { loadDiag(); }
}

/* ---------------------------------------------------------------- boot */

function loadBoot() {
  return req('GET', '/boot').then(function (j) {
    boot = j || {};
    renderBoot();
  });
}

function renderBoot() {
  var name = str(boot.deviceName);
  document.title = (name ? name + ' · ' : '') + str(boot.platform) + ' frame';
  clear($('deviceName'));
  $('deviceName').appendChild(el('span', null, name || str(boot.platform) || 'frame'));
  clear($('deviceMeta'));
  $('deviceMeta').appendChild(el('span', null, (str(boot.ip) || '?') + ' · port '
      + num(boot.webPort, -1)));
  if (str(boot.buildSummary)) {
    // The build identity belongs where a person reads it before quoting it in a bug report, and the
    // header has no room for a whole line. It is on Info too, as its own fact.
    $('deviceMeta').setAttribute('title', str(boot.buildSummary));
  }
  var pill = $('trustedState');
  clear(pill);
  pill.appendChild(el('span', null, 'trusted net: ' + fmtBool(boot.trustedNetwork, 'on', 'off')));
  pill.className = 'pill ' + (bool(boot.trustedNetwork) ? 'on' : 'off');
  // The note is a disclosure, not a notice: it starts hidden and says nothing until asked. Re-rendering
  // the label above must not silently collapse a note the operator already opened, so the open state
  // lives in the attribute and is only rewritten when the frame's answer changes.
  renderTrustedNote();
  document.body.className = boot.debug ? 'build-debug' : 'build-release';
  var debugBits = document.querySelectorAll('.debug-only');
  for (var i = 0; i < debugBits.length; i++) { debugBits[i].hidden = !bool(boot.debug); }
  var caps = boot.upload || {};
  var note = $('uploadCapNote');
  if (note) {
    clear(note);
    // Key names come from bootJson()'s "upload" block. Reading a name the server never sends prints "?"
    // in a sentence whose whole job is to state a limit — which is how issue #133 started.
    note.appendChild(el('span', null,
        'Files go one at a time, so an interrupted transfer costs one photo rather than the set — the '
        + 'frame takes up to ' + fmtBytes(caps.maxBytesPerFile) + ' in one file and '
        + fmtBytes(caps.maxBytesTotal) + ' in one request, read from the frame rather than copied '
        + 'into this page.'));
  }
  renderBootWarnings();
}

/*
 * The startup banner strip. Both notices are appended into one node and the node is un-hidden once, at
 * the end: written as two independent branches (which is how this first read), whichever notice was
 * written last either cleared the other or — the reboot line, on a frame with Trusted Network on —
 * stayed inside a div that shipped hidden and nothing ever opened.
 */
function renderBootWarnings() {
  var w = $('bootWarn');
  if (!w) { return; }
  clear(w);
  // A self-recovery is not a crash, and the crash count says nothing about it. The frame already wrote
  // the report; this line only says it happened. This one stays permanently on the wall — unlike the
  // Trusted Network explanation, which is a thing an operator asks about, not an event that happened.
  if (str(boot.rebootNote)) {
    w.appendChild(banner('warn', str(boot.rebootNote) + ' — the report is on the Diagnostics tab.'));
  }
  w.hidden = !w.firstChild;
}

/* What the Trusted Network switch actually opens, in the frame's own current state — written out on
 * demand behind the header pill rather than parked above the panel facts on every tab. The wording is
 * deliberately asymmetric: while it is off the consequence is an inconvenience, and while it is on the
 * consequence is that the configuration (with stored credentials), the media cache the frame fetched,
 * an APK to stage and a removal request are reachable by anything that can route to this port, gated
 * only by a token printed on the frame's own screen. */
function renderTrustedNote() {
  var box = $('trustedNote');
  var pill = $('trustedState');
  if (!box || !pill) { return; }
  var open = pill.getAttribute('aria-expanded') === 'true';
  box.hidden = !open;
  if (!open) { return; }
  clear(box);
  var on = bool(boot && boot.trustedNetwork);
  if (on) {
    box.appendChild(el('b', null, 'Trusted Network is ON. '));
    box.appendChild(el('span', null,
        'This browser can read and write the frame’s configuration — including the credentials it '
        + 'stores in cleartext — stage an APK, change the label and text size, honour a removal '
        + 'request, and read the media cache: the library this frame fetched from Immich or Flickr. '
        + 'The only thing between that and any other machine on your network is the configuration '
        + 'token, which is printed on the frame’s own screen, and a same-origin check that a script '
        + 'running in this browser passes by definition. It does not time out. Switch it off at the '
        + 'frame when you are done.'));
  } else {
    box.appendChild(el('b', null, 'Trusted Network is OFF. '));
    box.appendChild(el('span', null,
        'Closed to this browser: the configuration and its stored credentials, the frame’s label and '
        + 'text size, staging an APK, honouring a removal request, and previewing anything the frame '
        + 'fetched rather than uploaded. Everything read-only still works — state, logs, the files you '
        + 'uploaded, crash and diagnostics reports, and the control buttons — because a frame you '
        + 'cannot even look at is worth nothing. The switch lives on the frame itself (options dialog '
        + '→ Media); no route here can turn it on, which is the point.'));
  }
}

function toggleTrustedNote() {
  var pill = $('trustedState');
  if (!pill) { return; }
  pill.setAttribute('aria-expanded',
      pill.getAttribute('aria-expanded') === 'true' ? 'false' : 'true');
  renderTrustedNote();
}

/* ---------------------------------------------------------------- /state polling */

/**
 * The blocks the visible views read. `skip` is a denylist over the expensive blocks — the anchor
 * census, the two report stores, the debug board — because the frame builds /state on one of its
 * three web threads, and those are the reads worth not asking for every ten seconds.
 */
var STATE_SKIP = 'trust,crash,diagnostics,debug';

function pollState() {
  return req('GET', '/state?skip=' + STATE_SKIP, { silent403: true }).then(function (j) {
    state = j || {};
    lastErrorShown = '';
    renderInfo();
    renderStorageNote();
    renderLocalBanner();
  }).catch(function (e) { fail('state', e); });
}

/* Poll only when this tab is actually in front of somebody: a phone with the page in a background tab
   should cost the frame nothing, and a page hidden behind a sheet has nothing to refresh. */
function pollingWanted() {
  return !document.hidden && $('overlay').hidden;
}

function restartPolling() {
  if (pollTimer) { clearInterval(pollTimer); pollTimer = 0; }
  if (!pollingWanted()) { return; }
  pollState();
  pollTimer = setInterval(pollState, POLL_MS);
}

/* ---------------------------------------------------------------- Info */

function toneFor(ok) { return ok ? 'ok' : 'bad'; }

function renderInfo() {
  if (!state) { return; }
  var s = state;
  var media = s.media || {};
  var screen = media.screen || {};
  var attempt = media.attempt || null;
  var video = s.video || {};
  var wd = s.watchdog || {};
  var app = s.app || {};
  var dev = s.device || {};
  var caps = s.capabilities || {};
  var br = s.brightness || {};
  var hold = br.hold || {};
  var upd = s.update || {};
  var tel = s.telemetry || {};
  var batt = tel.battery || {};
  var mem = tel.memory || {};
  var store = tel.storage || {};
  var disp = tel.display || {};
  var net = s.network || {};
  var wifi = net.wifi || {};
  var input = s.input || {};
  var font = s.font || {};

  renderNotices(upd, wd, media, hold, screen);

  fillCard('panelFacts', function (p) {
  fact(p, 'On the wall', str(screen.type) || 'none');
  fact(p, 'Since', fmtAge(sinceOrNull(screen.sinceMs)));
  if (attempt) {
    fact(p, 'Putting up now', str(attempt.type)
        + (bool(attempt.parked) ? ' (parked: panel is dark)' : ''),
        bool(attempt.parked) ? 'warn' : null);
  }
  fact(p, 'Selected by rotation', (media.current && media.current.key) ? str(media.current.type)
      + ' · ' + str(media.current.backendId) : undefined);
  fact(p, 'Handoffs', num(screen.generation, 0) + ' (generation)');
  fact(p, 'Engine', str(video.engine));
  fact(p, 'Panel shape', str(video.panelShape), str(video.panelShape) === 'unmeasured' ? 'warn' : null);
  fact(p, 'Screen', fmtBool(media.screenOn, 'on', 'off'));
  fact(p, 'Backlight', (br.floor !== undefined ? fmtFloat(br.floor, 2) : '?')
      + ' (step ' + num(br.step, -1) + ', applied ' + fmtFloat(br.applied, 2) + ')');
  // Only a fault when the panel is supposed to be lit. During quiet hours an unheld window is the
  // correct state, and red on a frame that is dark on purpose reads as a fault that is not there.
  fact(p, 'Display hold', flagLine(hold),
      (hold.keepScreenOn === false && bool(media.screenOn)) ? 'bad' : null);
  // Deliberately not coloured: this is what the rotation has NOT reached yet in this pass, not the
  // size of the library, so a healthy frame reads 0 at the end of every cycle. docs/WEBSERVER.md
  // says the key cannot tell an empty library from a frame mid-cycle, and warn-colouring it said so.
  fact(p, 'Remaining this pass', num(media.rotationAssets, 0) + ' assets (not library size)');
  // Warn only while the panel is supposed to be lit. During quiet hours nothing is proven on the wall
  // and that age climbing is the schedule, not a stall — the same mistake as colouring an unheld
  // display hold red on a frame that is dark on purpose.
  fact(p, 'Proven on panel', fmtAge(ageSince(media.lastDisplayProvenAtMs)),
      bool(media.screenOn) ? 'warn' : null);
  fact(p, 'Last rotation tick', fmtAge(ageSince(media.lastRotationTickAtMs)));
  });

  fillCard('healthFacts', function (h) {
  fact(h, 'Wedge age', fmtAge(wd.staleMs) + ' of ' + fmtAge(wd.staleLimitMs));
  fact(h, 'Ladder rung', num(wd.level, 0) + (str(wd.lastAction) ? ' · last: '
      + str(wd.lastAction) + ' ' + fmtAge(ageSince(wd.lastActionAtMs)) : ''));
  fact(h, 'Main loop', fmtBool(wd.mainLoopAlive) + ' (idle ' + fmtAge(wd.mainLoopStallMs) + ')',
      wd.mainLoopAlive === false ? 'bad' : null);
  fact(h, 'Missed probes', num(wd.probeMisses, 0), num(wd.probeMisses, 0) > 0 ? 'warn' : 'ok');
  fact(h, 'Stall snapshots', num(wd.stallSnapshots, 0));
  fact(h, 'Out of material', fmtBool(wd.nothingToDisplay, 'holding the ladder', 'no'),
      wd.nothingToDisplay ? 'warn' : null);
  fact(h, 'Paused', fmtBool(wd.paused, 'dialog in front', 'no'));
  fact(h, 'Offline for', fmtAge(wd.offlineMs), num(wd.offlineMs, 0) > 0 ? 'warn' : 'ok');
  fact(h, 'Reboot allowed', fmtBool(wd.autoReboot));
  fact(h, 'Update', str(upd.state) + (str(upd.command) ? ' · busy: ' + str(upd.command) + ' '
      + fmtAge(upd.commandAgeMs) : ''), str(upd.lastError) ? 'bad' : null);
  if (str(upd.lastError)) { fact(h, 'Update error', str(upd.lastError), 'bad'); }
  fact(h, 'Queue', num(upd.queueDepth, 0) + ' waiting · worker '
      + fmtBool(upd.workerRunning, 'alive', 'gone'),
      (num(upd.queueDepth, 0) > 0 && upd.workerRunning === false) ? 'bad' : null);
  fact(h, 'Install path', str(upd.installMode),
      str(upd.installMode) === 'defer-to-human' ? 'warn' : null);
  });

  fillCard('deviceFacts', function (d) {
  fact(d, 'Build', str(app.version) + ' (' + str(app.variant) + ')'
      + ' · ' + str(app.gitSha) + (app.gitDirty ? '-dirty' : ''));
  fact(d, 'Built', str(app.buildDate));
  fact(d, 'Signed by', str(app.signer && app.signer.keyVerdict),
      (app.signer && app.signer.signed) ? 'ok' : 'bad');
  fact(d, 'Platform', str(dev.platform) + ' · Android ' + str(dev.android));
  fact(d, 'Hardware', str(dev.buildHardware) + ' / ' + str(dev.boardPlatform));
  fact(d, 'Activity builds', num(app.createCount, 0),
      num(app.createCount, 0) > 3 ? 'warn' : null);
  fact(d, 'Process up', fmtAge(ageSince(app.processStartMs)));
  fact(d, 'Engines', 'TsPlayer ' + fmtBool(video.tsSupported) + ' · loaded '
      + fmtBool(video.tsAvailable) + ' · chosen ' + fmtBool(video.preferTsPlayer));
  fact(d, 'Media stack', str(video.playerImpl));
  fact(d, 'Input focus', fmtBool(input.windowFocused) + ' · ' + str(input.focusedView)
      + (input.lastKeyCode ? ' · last key ' + num(input.lastKeyCode, 0) : ''));
  fact(d, 'Text size', num(font.percent, 100) + '% (' + fmtFloat(font.pxPerSp, 0) + ' px per sp'
      + (font.appliedPxPerSp !== undefined && Math.abs(font.appliedPxPerSp - num(font.pxPerSp, 0)) > 1e-3
          ? ', applied ' + fmtFloat(font.appliedPxPerSp, 0) : '') + ')');
  fact(d, 'Web server', 'port ' + num(app.webPort, -1));
  });

  fillCard('netFacts', function (n) {
  fact(n, 'Network', fmtBool(net.available, 'up', 'down'), net.available ? 'ok' : 'bad');
  fact(n, 'Wi-Fi', [str(wifi.ssid), str(wifi.ip), str(wifi.linkSpeed ? wifi.linkSpeed + ' Mbit' : '')]
      .filter(function (x) { return x; }).join(' · '));
  fact(n, 'Battery', (batt.level !== undefined && batt.scale ? Math.round(100 * batt.level / batt.scale)
      + '%' : '?') + (str(batt.status) ? ' · ' + str(batt.status) : ''));
  fact(n, 'RAM', fmtBytes(mem.availBytes) + ' free of ' + fmtBytes(mem.totalBytes)
      + (mem.lowMemory ? ' (low)' : ''), mem.lowMemory ? 'bad' : null);
  fact(n, 'Dalvik heap', fmtBytes(mem.heapUsedBytes) + ' of ' + fmtBytes(mem.heapMaxBytes));
  fact(n, '/data', fmtBytes(store.availBytes) + ' free of ' + fmtBytes(store.totalBytes),
      num(store.availBytes, 1) < 134217728 ? 'warn' : null);
  fact(n, 'Panel', num(disp.widthPx, 0) + 'x' + num(disp.heightPx, 0)
      + ' @ ' + num(disp.densityDpi, 0) + ' dpi');
  fact(n, 'Uptime', str(tel.uptime && tel.uptime.uptime));
  });

  fillCard('mqttFacts', function (m) {
  var mq = s.mqtt || {};
  fact(m, 'Configured', fmtBool(mq.configured));
  fact(m, 'Connected', fmtBool(mq.connected));
  fact(m, 'Held for panel', fmtBool(mq.heldForPanel, 'closed while dark', 'no'));
  fact(m, 'Broker', str(mq.uri) + (str(mq.clientId) ? ' · ' + str(mq.clientId) : ''));
  fact(m, 'Last message', fmtAge(ageSince(mq.lastMessageAtMs)));
  fact(m, 'Reconnects', num(mq.reconnects, 0));
  fact(m, 'Note', str(mq.note));
  fact(m, 'Last error', str(mq.lastError), 'bad');
  });

  var stamp = $('infoStamp');
  clear(stamp);
  stamp.appendChild(el('span', null, 'Refreshed ' + fmtTime(Date.now())
      + ' · polled every ' + (POLL_MS / 1000) + ' s while this tab is in front'));

  // The staged-update card reads /state too, so it is refreshed here rather than only when Settings is
  // opened — renderStaged rebuilds only when the staged facts changed, so this cannot steal a press.
  if (current === 'settings') { renderStaged(); }
  if (current === 'preview') { renderPreview(); }
}

/* A standing notice for each state that needs an operator, rather than a fact line they will not read. */
function renderNotices(upd, wd, media, hold, screen) {
  var box = $('infoNotice');
  clear(box);
  if (bool(upd.needsHumanConfirmation)) {
    box.appendChild(banner('warn',
        'Update ' + (str(upd.expectedVersionName) || num(upd.expectedVersionCode, 0))
        + ' is staged, but this frame cannot install it by itself (install mode: '
        + str(upd.installMode) + '). Use “Install on the frame” in Settings, then confirm the dialog on '
        + 'the frame — an OTG keyboard or mouse works. It stays staged and retryable until then.',
        'Settings', function () { showView('settings'); }));
  }
  if (str(upd.state) === 'INSTALL_PENDING') {
    box.appendChild(banner('warn', 'An install is in flight; the frame retries on its own if it does not '
        + 'land, and will not check for updates again until it settles.'));
  }
  if (bool(wd.nothingToDisplay)) {
    box.appendChild(banner('warn', 'Nothing to display: the rotation pool is empty and no network is '
        + 'being waited for. The recovery ladder is holding on purpose rather than restarting the frame '
        + 'on a loop — check the Backends tab, or upload something on Files.'));
  }
  if (hold.keepScreenOn === false && bool(media.screenOn)) {
    box.appendChild(banner('bad', 'This window is not holding the panel up while the screen should be '
        + 'on, so the backlight follows the ROM’s standby dim and the applied level is invisible. '
        + 'Brightness+ asserts the hold.'));
  }
  if (bool(wd.paused)) {
    box.appendChild(banner('warn', 'The options dialog is in front of the kiosk, so the watchdog is '
        + 'pausing — a frame that looks stuck here is waiting for that dialog to close.'));
  }
}

function banner(kind, text, linkLabel, linkFn) {
  var b = el('div', 'banner ' + kind);
  b.appendChild(el('span', null, text));
  if (linkFn) {
    b.appendChild(el('br'));
    var a = el('button', 'link', linkLabel);
    a.type = 'button';
    a.addEventListener('click', linkFn);
    b.appendChild(a);
  }
  return b;
}

function sinceOrNull(ms) {
  return num(ms, 0) ? ageSince(ms) : NaN;
}

/** The frame reports instants as epoch ms; this turns one into an age on this device's clock. */
function ageSince(ms) {
  var at = num(ms, 0);
  if (!at) { return -1; }
  return Date.now() - at;
}

function fmtFloat(v, digits) {
  v = num(v, NaN);
  if (isNaN(v)) { return '?'; }
  // Clamped, not trusted: digits is a positional argument a caller can pass -1 to by mistake, and
  // toFixed answers that with a RangeError that takes the whole render down.
  var d = Math.max(0, Math.min(20, num(digits, 2)));
  return v.toFixed(d);
}

function flagLine(hold) {
  if (hold.keepScreenOn === undefined) { return ''; }
  return fmtBool(hold.keepScreenOn, 'held', 'NOT held')
      + ' · wake lock ' + fmtBool(hold.wakeLockHeld)
      + ' · asserted ' + fmtAge(ageSince(hold.assertedAtMs))
      + ' · repairs ' + num(hold.repairs, 0);
}

/* ---------------------------------------------------------------- Preview
 *
 * The asset the frame is showing, at its own resolution, with every fact the app already publishes
 * about it. Two rules shape it:
 *
 * - Nothing here asks the frame for more than it has. The media URL points at bytes already on disk
 *   (an upload via /files, a fetched asset via /cache); no route fetches from Immich or Flickr to make
 *   a preview appear, because a page that is only looking must not be able to spend the frame's data,
 *   its time, or one of its three worker threads waiting on a network.
 * - Nothing is invented for display. Every row is a key /state already emits, which is the same
 *   argument that keeps the asset DTO from growing fields a UI wants: if it isn't in the document, the
 *   app isn't deciding with it, and printing it here would create a second source of truth.
 *
 * The media element is re-pointed only when the asset changes, never on a poll — otherwise the facts
 * refreshing every ten seconds would restart a video and re-request an image nobody asked to reload. */

var UPLOAD_STORE_DIR = 'uploaded/';   // the directory uploads land in, from UploadedMedia
var prevShown = '';       // key|path of the media element currently in the stage
var prevWanted = '';      // the URL the stage should be showing
var prevLoaded = false;   // for video: the operator has asked for it
var prevFailed = '';      // what this render could not decode, in the browser's own words
var prevEl = null;        // the <img> or <video> in the stage, so it can be paused

/** Takes the media element out of the stage — paused first. */
function dropStage(stage) {
  // A detached <video> keeps playing: audio out of a phone with nothing on screen, and a stream still
  // held open against a server that has three worker threads and closes every connection.
  pausePreview();
  clear(stage);
  stage.hidden = true;
}

/** Stops the clip without discarding it, for when the tab stops looking at it. */
function pausePreview() {
  var n = prevEl;
  prevEl = null;
  if (n && typeof n.pause === 'function') {
    try { n.pause(); } catch (e) { /* a detached element that refuses to pause is already harmless */ }
  }
}

function previewRecord(s) {
  var m = s.media || {};
  var screen = m.screen || {};
  // What is provably on the wall first; what a display path is putting up next (an image still loading
  // or a clip still preparing is the interesting case); what rotation selected only as a last resort,
  // because "selected" is a decision, not a picture.
  if (str(screen.type) && str(screen.type) !== 'none') {
    return { rec: screen, source: 'what the panel provably holds' };
  }
  if (m.attempt) { return { rec: m.attempt, source: 'what a display path is putting up now' }; }
  if (m.current) { return { rec: m.current, source: 'what rotation selected (not yet on the wall)' }; }
  return { rec: null, source: '' };
}

/** The URL for an asset's bytes, choosing the route by where the path says they live. */
function assetUrl(pathOrUrl) {
  var p = str(pathOrUrl);
  if (!p || p.indexOf('/') < 0) { return ''; }
  var name = p.substring(p.lastIndexOf('/') + 1);
  if (!name) { return ''; }
  var enc = encodeURIComponent(name);
  // The uploads dir is served ungated, like every other read of what the operator put there. The media
  // cache is not: it holds the library this frame fetched from Immich or Flickr, so it asks for the
  // configuration token, and an <img> or <video> has to carry it in the URL to load at all.
  return p.indexOf(UPLOAD_STORE_DIR) >= 0 ? '/files/' + enc : withToken('/cache/' + enc);
}

function fmtBitRate(bps) {
  bps = num(bps, -1);
  if (bps < 0) { return undefined; }
  return (bps / 1e6).toFixed(1) + ' Mbit/s';
}

var PREVIEW_CARDS = ['prevAsset', 'prevBytes', 'prevProbe', 'prevPlay', 'prevGate'];

/**
 * Hides a Preview card whose fact list came out empty. An empty bordered box under a heading reads as a
 * panel that lost its data, and on a frame that has not drawn anything yet — just restarted, or in quiet
 * hours — five of them read as a broken page rather than as "nothing to say about nothing".
 */
function trimEmptyCards() {
  PREVIEW_CARDS.forEach(function (id) {
    var dl = $(id);
    var card = dl && dl.closest ? dl.closest('.card') : null;
    if (card) { card.hidden = !dl.firstChild; }
  });
}

/**
 * Sizes the stage to the panel and says so.
 *
 * The box takes the hung frame's own aspect ratio from /state — video.panelShape, which is the viewport
 * the app measured at layout time, before falling back to telemetry.display — and media inside it is
 * aspect-filled, which is what the frame does to the same file: centerCrop for images, aspectScale
 * max(vw/iw, vh/ih) about the view centre for clips. A letterboxed preview would be a friendlier picture
 * and a lie about the wall.
 */
function sizeStage(stage, s, v) {
  var shape = str(v.panelShape);            // "1080x1920", or "unmeasured"
  var m = /^(\d+)\s*[x×]\s*(\d+)$/i.exec(shape);
  var pw = 0, ph = 0;
  if (m) { pw = parseInt(m[1], 10); ph = parseInt(m[2], 10); }
  if (!pw || !ph) {
    var disp = (s.telemetry || {}).display || {};
    pw = num(disp.widthPx, 0); ph = num(disp.heightPx, 0);
  }
  if (pw > 0 && ph > 0) {
    stage.style.setProperty('--panel-ar', pw + ' / ' + ph);
    return { w: pw, h: ph, source: m ? 'panelShape' : 'telemetry.display' };
  }
  return null;                              // leave the CSS default in place
}

/** How much of the decoded file the panel's crop throws away, in the browser's own numbers. */
function cropReport(natW, natH, boxW, boxH) {
  if (!(natW > 0 && natH > 0 && boxW > 0 && boxH > 0)) { return ''; }
  var scale = Math.max(boxW / natW, boxH / natH);
  var shown = (boxW * boxH) / (natW * natH * scale * scale);
  var pct = Math.round(shown * 100);
  if (pct >= 99) { return ' · nothing cropped: same shape as the panel'; }
  return ' · aspect-fill crops to ' + pct + '% of the frame — the wall never sees the rest';
}

function renderPreview() {
  var s = state || {};
  var v = s.video || {};
  var pick = previewRecord(s);
  var rec = pick.rec;
  var note = $('prevNote');
  var stage = $('prevStage');
  var loadBtn = $('prevLoad');
  var reloadBtn = $('prevReload');
  // The stage takes the hung panel's shape before anything is put in it.
  var panel = sizeStage(stage, s, v);

  clear(note);
  if (!rec) {
    note.appendChild(el('span', null, 'Nothing has been displayed yet in this process.'));
    dropStage(stage);
    loadBtn.hidden = true; reloadBtn.hidden = true;
    prevShown = ''; prevWanted = ''; prevLoaded = false;
    PREVIEW_CARDS.forEach(function (id) { fillCard(id, function () {}); });
    trimEmptyCards();
    return;
  }

  var type = str(rec.type);
  var path = str(rec.pathOrUrl);
  var url = type === 'web' ? str(rec.pathOrUrl) : assetUrl(path);
  var stamp = str(rec.key) + '|' + path;
  prevWanted = url;

  note.appendChild(el('span', null, 'Showing ' + (type || '?') + ' · ' + pick.source
      + (str(v.stage) ? ' · stage ' + str(v.stage) : '')
      + (bool(rec.parked) ? ' · parked: the panel is dark, so this has not landed yet' : '')));

  // Re-point only on an actual change of asset.
  if (stamp !== prevShown) {
    prevShown = stamp;
    prevLoaded = false;
    prevFailed = '';
    dropStage(stage);
  }

  var isImage = type === 'image';
  var isVideo = type === 'video';
  // A cache artifact needs the token, and asking an <img> for a URL the frame will refuse produces a
  // broken-image icon with no reason in it. Say the reason instead — the gate is Trusted Network, which
  // is off on most frames by design.
  var needsToken = url && url.indexOf('/cache/') === 0;
  var gateShut = needsToken && (!bool((s.app || {}).trustedNetwork) || !token());
  loadBtn.hidden = !(isVideo && !prevLoaded && !prevFailed && url && !gateShut);
  reloadBtn.hidden = !(url && !gateShut && (isImage || prevLoaded));

  if (gateShut && (isImage || isVideo)) {
    stage.hidden = true;
    var gs = $('prevSize');
    clear(gs);
    gs.appendChild(el('span', null, 'this asset lives in the media cache, and the cache is served only '
        + 'with the frame’s Trusted Network switch on and the configuration token in this browser — '
        + 'because those bytes are the library it fetched from Immich or Flickr, not something the '
        + 'frame wrote about itself. Its facts below are still complete.'));
  } else if (url && (isImage || (isVideo && prevLoaded)) && !stage.firstChild && !prevFailed) {
    stage.hidden = false;
    var madeFor = stamp;      // THIS render, not whatever is on the wall when the error arrives
    var fail = function (what) {
      // A decode can fail after the rotation has already moved on — the image that errored is then not
      // the one on the panel, and clearing the stage would wipe the NEW asset's element and print the
      // OLD asset's failure and download link.
      if (madeFor !== prevShown) { return; }
      prevFailed = what;
      dropStage(stage);
      stage.hidden = false;
      // The frame does not transcode anything for anyone, so a file the browser cannot decode is the
      // real state of the library, not an error to hide. Say what could not be rendered and hand over
      // the bytes instead of leaving an empty box that looks like a bug in this page.
      stage.appendChild(el('p', 'note', 'the browser could not ' + what + ' these bytes — the frame '
          + 'stores what you sent and does no converting, so this is the asset as it is on disk. '
          + 'A HEIC, AVIF or raw original is the usual reason: nothing here converts, and Android 4.4 '
          + 'cannot decode those either.'));
      var d = el('a', null, 'Save the file');
      d.href = url + (url.indexOf('?') >= 0 ? '&' : '?') + 'dl=1';
      stage.appendChild(d);
    };
    if (isImage) {
      var img = el('img');
      // Aspect-filled into a box with the panel's shape, which is what a centerCrop ImageView and Glide's
      // centerCrop do to the same file. A letterboxed preview would flatter the asset and misreport the
      // wall — the crop is the thing an operator is looking at, so the crop is what gets shown, and the
      // caption says how much of the decode it throws away.
      img.alt = str(rec.originalFileName) || str(rec.key);
      img.addEventListener('error', function () { fail('render'); });
      img.src = url;
      prevEl = img;
      stage.appendChild(img);
    } else {
      var vd = el('video');
      vd.controls = true;
      // The wall loops its clips — natively on TsPlayer, setLooping(true) on the platform player — so a
      // preview that stops after one pass is showing something the frame never does. playsinline keeps
      // an iPhone from stealing it into fullscreen.
      vd.loop = true;
      vd.playsInline = true;
      vd.setAttribute('playsinline', '');
      // Autoplay with a soundtrack is blocked by every current browser, and the clip is already here on
      // an explicit press from the operator, so it starts muted and rolling; the controls carry unmute.
      vd.muted = true;
      vd.autoplay = true;
      vd.preload = 'auto';
      vd.addEventListener('error', function () { fail('play'); });
      vd.src = url;
      prevEl = vd;
      stage.appendChild(vd);
      // A gesture was spent to get here; if the engine still refuses to roll, say so rather than leave
      // a still frame that looks like the file is broken.
      var p = vd.play();
      if (p && typeof p.catch === 'function') {
        p.catch(function () {
          var g = $('prevSize');
          if (!g || gateShut) { return; }
          g.appendChild(el('span', 'warn', ' · not rolling on its own — press play.'));
        });
      }
    }
  }

  var sz = $('prevSize');
  if (!gateShut) { clear(sz); }
  // When the gate is shut the paragraph above already says everything true. Without this first branch
  // the caption chain below still ran and appended "loading bytes… · from the media cache" straight
  // onto the end of it — a size line claiming a pending load for media that will never be requested.
  if (gateShut) {
    /* the disclosure above is the whole statement */
  } else if (prevFailed) {
    // Without this branch the line under a failed render reads "loading bytes…" forever, directly
    // contradicting the failure notice above it — and it keeps saying it on every poll, because the
    // stage has no element left to measure.
    sz.appendChild(el('span', 'warn', 'not decoded in this browser.'));
  } else if (url && (isImage || prevLoaded)) {
    var nat = stage.querySelector('img,video');
    var nw = nat && (nat.naturalWidth || nat.videoWidth);
    var nh = nat && (nat.naturalHeight || nat.videoHeight);
    var bw = stage.clientWidth, bh = stage.clientHeight;
    // The browser's own numbers, not the file's metadata: an unmapped type is never decoded here at all
    // (the failure branch above says so), and a rotated clip's decoded size is not its container's.
    sz.appendChild(el('span', null, (nw
        ? 'decoded ' + nw + ' × ' + nh + ' px, aspect-filled into ' + bw + ' × ' + bh
          + (panel ? ' inside the panel’s ' + panel.w + ' × ' + panel.h : '')
        : 'loading bytes…')
        + (nw ? cropReport(nw, nh, bw, bh) : '')
        + ' · from ' + (path.indexOf(UPLOAD_STORE_DIR) >= 0 ? 'the upload store' : 'the media cache')
        + (isVideo ? ' · loops, the way the frame loops it; starts muted because browsers block audible '
            + 'autoplay — the controls unmute it' : '')));
  } else if (isVideo) {
    sz.appendChild(el('span', null, 'video is not loaded until you ask: this server has three worker '
        + 'threads and closes every connection, so a streaming clip occupies one for its whole length. '
        + 'It also answers no Range request, so a clip plays from the start and seeking in the player '
        + 'will not work — that is the transport, not the file.'));
  } else if (type === 'web') {
    sz.appendChild(el('span', null, 'a web asset has no bytes — the frame renders this URL in its own '
        + 'Android 4.4 WebView. '));
    var a = el('a', null, 'open it in this browser');
    a.href = url;
    a.target = '_blank';
    a.rel = 'noopener';
    sz.appendChild(a);
  } else {
    sz.appendChild(el('span', null, 'no preview available for this asset.'));
  }

  var cur = (s.media || {}).current || {};
  // Only media.current carries backendId / originalFileName / local / sizeBytes — the panel and attempt
  // records structurally do not — so borrowing them silently describes the rotation's selection under the
  // panel asset's own key. Same source or labelled as different, never mixed.
  var sameAsset = str(cur.key) && str(cur.key) === str(rec.key);
  fillCard('prevAsset', function (a) {
    fact(a, 'Type', type);
    fact(a, 'Asset key', str(rec.key), 'mono');
    fact(a, 'Backend', sameAsset ? str(cur.backendId) : undefined);
    fact(a, 'Original file', sameAsset ? str(cur.originalFileName) : undefined);
    fact(a, 'Source', sameAsset ? (cur.local === true ? 'local upload (played from disk)'
        : (cur.local === false ? 'fetched from the backend' : undefined)) : undefined);
    fact(a, 'Selected by rotation', sameAsset ? 'this asset' : (str(cur.key)
        ? 'a different asset: ' + str(cur.key) : undefined),
        sameAsset || !str(cur.key) ? null : 'warn');
    fact(a, 'Catalog size (of the selection)', sameAsset ? fmtBytes(cur.sizeBytes) : undefined);
    fact(a, 'Catalog dimensions (of the selection)',
        sameAsset && num(cur.width, 0) ? cur.width + ' × ' + cur.height : undefined);
    fact(a, 'Catalog duration (of the selection)',
        sameAsset && num(cur.durationMs, -1) >= 0 ? fmtAge(cur.durationMs) : undefined);
    fact(a, 'Page URL', str(rec.url));
  });

  if (type === 'web') {
    // A page address is not a file on this frame, so the Bytes card would label the operator's URL
    // "(media cache)" and call it an original artifact. Say what it is instead.
    fillCard('prevBytes', function (b) {
      fact(b, 'Address', str(rec.pathOrUrl));
      fact(b, 'Bytes on this frame', 'none — a web asset has no file; the frame renders the address '
          + 'in its own Android 4.4 WebView');
    });
  } else {
  fillCard('prevBytes', function (b) {
    fact(b, 'Path', path);
    fact(b, 'Stage', str(rec.stage));
    fact(b, 'Served at', url && url.indexOf('/files/') === 0
        ? url + ' (upload store)' : (url ? url + ' (media cache)' : undefined));
    // Worth printing side by side because they come from different places and the pair is the only way
    // to tell an original from the backend's encode of it. `_fb` is the fallback artifact's name, at any
    // rung and for either media type; stage is what the acquisition ladder recorded. When they point
    // different ways the display path and the record disagree, which is worth seeing rather than
    // asserting a verdict about — so the line names the pair and stops there.
    // `_fb` is only meaningful on a cache artifact, whose name this app chose. An upload keeps the
    // operator's own file name, and the sanitiser leaves underscores and dots alone — so a photo called
    // holiday_fb.jpg is not the acquisition ladder's fallback rung, and saying it was would send
    // somebody looking for a descent that never happened.
    var fromCache = path.indexOf(UPLOAD_STORE_DIR) < 0;
    var fb = fromCache && /_fb\.[a-z0-9]+$/i.test(path);
    fact(b, 'Name says', path ? (fromCache
        ? (fb ? 'fallback artifact (_fb)' : 'original artifact')
        : 'uploaded file, named by whoever sent it') : undefined);
    fact(b, 'Name and stage disagree',
        (fb && str(rec.stage) === 'ORIGINAL')
            ? 'path is a _fb artifact while the record says stage ORIGINAL' : undefined,
        (fb && str(rec.stage) === 'ORIGINAL') ? 'warn' : null);
  });
  }

  fillCard('prevProbe', function (p) {
    fact(p, 'Codec', str(v.codec));
    fact(p, 'Coded size', num(v.width, 0) ? v.width + ' × ' + v.height : undefined);
    fact(p, 'Display rotation', v.rotation !== undefined ? v.rotation + '°' : undefined);
    fact(p, 'Frame rate', num(v.fpsMilli, -1) > 0 ? fmtFloat(v.fpsMilli / 1000, 1) + ' fps' : undefined);
    fact(p, 'Bit rate', fmtBitRate(v.bitRateBps));
    fact(p, 'Macroblocks / s', num(v.macroblocksPerSecond, -1) > 0
        ? Math.round(v.macroblocksPerSecond).toLocaleString('en-US') : undefined);
    fact(p, 'Average frame', fmtBytes(v.avgFrameBytes));
    fact(p, 'Peak frame', fmtBytes(v.peakFrameBytes));
    fact(p, 'Player duration', num(v.durationMs, -1) >= 0 ? fmtAge(v.durationMs) : undefined);
    fact(p, 'File duration', num(v.fileDurationMs, -1) >= 0 ? fmtAge(v.fileDurationMs) : undefined);
    fact(p, 'Audio track', str(v.audioTrack));
    fact(p, 'Rendered silent?', v.renderSilent === undefined ? undefined
        : fmtBool(v.renderSilent, 'yes — shown as its still preview', 'no'),
        v.renderSilent ? 'warn' : null);
  });

  fillCard('prevPlay', function (p) {
    fact(p, 'On screen', fmtBool(v.onScreen, 'a clip is up', 'nothing of the sort'));
    fact(p, 'Showing', str(v.showing));
    fact(p, 'Engine', str(v.engine));
    fact(p, 'Position', num(v.positionMs, -1) >= 0 ? fmtAge(v.positionMs) : undefined);
    fact(p, 'Paint signal', v.paintSignal === undefined ? undefined
        : fmtBool(v.paintSignal, 'this engine reports composited frames', 'this engine reports none'));
    fact(p, 'Painted', v.painted === undefined ? 'not reported by this engine' : fmtBool(v.painted));
    fact(p, 'Last frame', v.lastFrameAgeMs === undefined ? undefined : fmtAge(v.lastFrameAgeMs));
    fact(p, 'Frame gap now', v.frameGapMs === undefined ? undefined
        // -1 is FrameGapWindow.NO_GAP: nothing recorded yet. That is not the claim "never a gap",
        // which is what a negative routed through fmtAge would say.
        : (num(v.frameGapMs, -1) < 0 ? 'no record yet' : fmtAge(v.frameGapMs)));
    fact(p, 'Frame gap worst', v.frameGapMaxMs === undefined ? undefined
        : (num(v.frameGapMaxMs, -1) < 0 ? 'no record yet (not the same as smooth)'
            : fmtAge(v.frameGapMaxMs)), num(v.frameGapMaxMs, 0) > 8000 ? 'warn' : null);
    // Nested under video.loopPerf and published only on a debug build — reading them off the top of the
    // video block would make these two rows dead code that never prints on any release frame.
    var lp = v.loopPerf || {};
    fact(p, 'Loop counters', lp.manualLoopRestarts === undefined && lp.engine === undefined
        ? undefined : (str(lp.engine) + (lp.manualLoopRestarts !== undefined
            ? ' · restarts ' + lp.manualLoopRestarts
            + (num(lp.manualLoopCycleMs, -1) > 0 ? ', cycle ' + fmtAge(lp.manualLoopCycleMs) : '')
            : '') + ' · debug builds only'));
    fact(p, 'Panel shape', str(v.panelShape), str(v.panelShape) === 'unmeasured' ? 'warn' : null);
    fact(p, 'Frame orientation', str(v.frameOrientation));
  });

  fillCard('prevGate', function (g) {
    var gate = v.tsGate || {};
    fact(g, 'TsPlayer supported', fmtBool(v.tsSupported));
    fact(g, 'Library loaded', fmtBool(v.tsAvailable));
    fact(g, 'Preferred for this frame', fmtBool(v.preferTsPlayer));
    fact(g, 'Chosen now', str(v.engine));
    fact(g, 'Media stack', str(v.playerImpl));
    fact(g, 'Gate decided by', str(gate.decidedBy));
    fact(g, 'Silicon', str(gate.silicon));
    fact(g, 'Model profile', str(gate.modelProfile));
    fact(g, 'Model allows', fmtBool(gate.modelAllows));
    fact(g, 'Build flag', fmtBool(gate.buildFlag));
    fact(g, 'Library loaded (gate)', fmtBool(gate.libraryLoaded));
  });

  var st = $('prevStamp');
  clear(st);
  st.appendChild(el('span', null, 'Every value above is a key /state already publishes; nothing here '
      + 'fetches from a backend or adds a field. Refreshed ' + fmtTime(Date.now()) + '.'));
  trimEmptyCards();
}

/* ---------------------------------------------------------------- Backends + Settings (one document) */

function configReady() { return !!cfg; }

/** Fetch /config if it is not already loaded, and drive both gated tabs' gates. */
function ensureConfig(force) {
  renderGates();
  if (cfg && !force) { renderBackends(); return Promise.resolve(cfg); }
  if (!boot || !bool(boot.trustedNetwork)) { return Promise.resolve(null); }
  if (!token()) { return Promise.resolve(null); }
  return req('GET', '/config', { tokenGate: true, silent403: true }).then(function (j) {
    cfg = j || {};
    renderGates();
    renderBackends();
    renderSettings();
    return cfg;
  }).catch(function (e) { fail('configuration', e); return null; });
}

function renderGates() {
  var trusted = boot && bool(boot.trustedNetwork);
  var msg = trusted
      ? 'The frame accepts configuration changes, but this browser has not given it the configuration '
        + 'token yet — press “token” above. The token is printed in the options dialog on the frame '
        + 'itself, under the Trusted Network checkbox.'
      : 'Trusted Network is off on the frame, so its configuration cannot be read or changed from here. '
        + 'Everything else on this page still works.';
  [[ $('backendGate'), $('backendsBody') ], [ $('settingsGate'), $('settingsBody') ]]
      .forEach(function (pair) {
        var gate = pair[0], body = pair[1];
        if (!gate || !body) { return; }
        clear(gate);
        if (configReady()) { gate.hidden = true; body.hidden = false; return; }
        gate.hidden = false;
        body.hidden = true;
        gate.appendChild(banner('warn', msg, 'I have the token', function () { openTokenDialog(); }));
      });
}

/* Backend rows.
 *
 * The old editor rendered cells into a table with innerHTML and rebuilt `backends` by reading those
 * cells back — which is why it carried a rule that every rendered field must also be collected, and a
 * test that a field rendered but not collected is deleted from the user's document on save. Here each
 * input keeps its own value in the record it came from, so the parity rule cannot be broken the same
 * way: there is no second read of the DOM to fall out of step with the first render.
 *
 * Fields the frame never showed a control for are preserved untouched, because a save replaces the
 * whole document. */

var BACKEND_FIELDS = {
  immich: [
    { key: 'host', label: 'Server URL', ph: 'http://immich:2283' },
    { key: 'userid', label: 'Username' },
    { key: 'password', label: 'Password', secret: true },
    { key: 'apiVersion', label: 'API version (auto = probe)', ph: 'auto' }
  ],
  flickr: [
    { key: 'source', label: 'Stream or album URL', ph: 'https://www.flickr.com/photos/you/' },
    { key: 'apiKey', label: 'Application key', secret: true }
  ],
  web: [
    { key: 'host', label: 'Page URL', ph: 'http://host/page' }
  ],
  local: []
};

var BACKEND_NOTES = {
  immich: 'Immich 3.x; the version field pins a client band, “auto” probes the server.',
  flickr: 'No server field: the endpoint is fixed. An application key is free for non-commercial use; '
      + 'there is no key in this app to fall back on.',
  web: 'Rendered in the frame’s Android 4.4 WebView: a LAN page or something deliberately legacy, '
      + 'not a modern SPA.',
  local: 'Files stored on this frame — no server, no login. At most one is honoured. The Files tab '
      + 'lists uploads whether or not this row exists; without it nothing joins the rotation.'
};

function renderBackends() {
  var box = $('backendRows');
  if (!box || !cfg) { return; }
  clear(box);
  var list = Array.isArray(cfg.backends) ? cfg.backends : [];
  if (!list.length) {
    box.appendChild(banner('warn', 'No backends configured — the frame has nothing to show.'));
  }
  for (var i = 0; i < list.length; i++) { box.appendChild(renderBackendRow(list, i)); }
}

function renderBackendRow(list, i) {
  var b = list[i];
  var type = str(b.type) || '?';
  var card = el('div', 'card');
  var head = el('div', 'row');
  var title = el('h2', null, type + (str(b.id) ? ' · ' + str(b.id) : ''));
  head.appendChild(title);
  var state = str(b.enabled) === '' ? 'on' : (b.enabled !== false ? 'on' : 'off');
  var badge = el('span', 'badge' + (state === 'on' ? '' : ' warn'),
      state === 'on' ? 'enabled' : 'disabled');
  head.appendChild(badge);
  if (b.valid === false) { head.appendChild(el('span', 'badge bad', 'invalid')); }
  card.appendChild(head);
  card.appendChild(el('p', 'note', BACKEND_NOTES[type] || ''));

  if (type !== 'local') {
    var chk = el('input');
    chk.type = 'checkbox';
    chk.checked = b.enabled !== false;
    chk.addEventListener('change', function () { b.enabled = chk.checked; badge.textContent = chk.checked ? 'enabled' : 'disabled'; badge.className = 'badge' + (chk.checked ? '' : ' warn'); });
    var lab = el('label', 'check');
    lab.appendChild(chk);
    var span = el('span', null, 'Enabled');
    lab.appendChild(span);
    card.appendChild(lab);
  }

  var fields = BACKEND_FIELDS[type] || [];
  fields.forEach(function (f) {
    var input = el('input');
    input.type = f.secret ? 'password' : 'text';
    input.value = str(b[f.key]);
    if (f.ph) { input.placeholder = f.ph; }
    if (f.key === 'host') { input.setAttribute('autocapitalize', 'none'); input.setAttribute('spellcheck', 'false'); }
    // Secrets are written back verbatim. A password or Flickr key can legitimately carry a leading or
    // trailing space, and trimming on save would silently change the credential the frame then sends —
    // a wrong secret that looks like the right one, and a login failure with no edit to point at.
    input.addEventListener('change', function () {
      b[f.key] = f.secret ? input.value : input.value.trim();
    });
    card.appendChild(labelled(f.label, input));
  });

  var actions = el('div', 'actions');
  if (type === 'flickr') {
    var forget = el('button', 'ghost', 'Forget this backend');
    forget.type = 'button';
    forget.addEventListener('click', function () { forgetBackend(str(b.id)); });
    actions.appendChild(forget);
  }
  if (type === 'local' && b.enabled === false) {
    // True statement, and the opposite of the first draft of this note. The editor renders no checkbox
    // for a local row, and collectConfig() hands back the loaded row objects untouched, so a
    // hand-written "enabled": false SURVIVES a save rather than being silently switched back on.
    card.appendChild(el('p', 'note', 'Switched off in the configuration document. There is no checkbox '
        + 'for a local row here, and saving leaves this off state as it is — switch it back on by '
        + 'removing the flag in the raw JSON.'));
  }
  var del = el('button', 'danger', 'Remove');
  del.type = 'button';
  del.addEventListener('click', function () {
    if (!window.confirm('Remove the ' + type + ' entry ' + str(b.id)
        + ' from the configuration? Its files stay on the frame.')) { return; }
    list.splice(i, 1);
    renderBackends();
  });
  actions.appendChild(del);
  card.appendChild(actions);
  return card;
}

function addBackend(type) {
  if (!cfg) { return; }
  if (!Array.isArray(cfg.backends)) { cfg.backends = []; }
  if (type === 'local' && cfg.backends.some(function (b) { return str(b.type) === 'local'; })) {
    toast('A local uploads entry is already configured.');
    return;
  }
  if (type === 'immich') {
    cfg.backends.push({ type: 'immich', id: nextId('immich'), host: '', userid: '', password: '',
      apiVersion: 'auto', enabled: true });
  } else if (type === 'web') {
    cfg.backends.push({ type: 'web', id: nextId('web'), host: '', enabled: true });
  } else if (type === 'flickr') {
    cfg.backends.push({ type: 'flickr', id: nextId('flickr'), apiKey: '', source: '', enabled: true });
  } else {
    cfg.backends.push({ type: 'local', id: 'local' });
  }
  renderBackends();
  toast('Added — remember to press Save configuration.');
}

function nextId(prefix) {
  var max = 0;
  var re = new RegExp('^' + prefix + '-(\\d+)$');
  backends().forEach(function (b) {
    var m = re.exec(str(b.id));
    if (m) { max = Math.max(max, parseInt(m[1], 10)); }
  });
  return prefix + '-' + (max + 1);
}

function backends() { return (cfg && Array.isArray(cfg.backends)) ? cfg.backends : []; }

function hasLocalBackend() {
  return backends().some(function (b) {
    return str(b.type) === 'local' && b.enabled !== false;
  });
}

function forgetBackend(id) {
  var q = withToken('/forget?backend=' + encodeURIComponent(id));
  var key = str($('forgetAsset').value).trim();
  if (key) { q += '&asset=' + encodeURIComponent(key); }
  statusLine('forgetStatus', key ? 'forgetting ' + key + '…' : 'forgetting everything ' + id
      + ' has listed…');
  return req('POST', q).then(function (j) {
    var n = (j && j.forgotten !== undefined) ? j.forgotten : '?';
    statusLine('forgetStatus', 'stopped holding ' + n + ' asset(s)'
        + (n === 0 ? ' — 0 from a backend with no such obligation and 0 because nothing matched are '
            + 'different answers; check the id and the key.' : ''), 'ok');
  }).catch(function (e) { statusLine('forgetStatus', 'failed: ' + e.message, 'bad'); });
}

/* ---------------------------------------------------------------- Settings */

function renderSettings() {
  if (!cfg) { return; }
  $('cfgInterval').value = num(cfg.interval, 5);
  $('cfgTimezone').value = str(cfg.selectedTimeZoneId);
  $('cfgUpdateUrl').value = str(cfg.updateManifestUrl);
  $('cfgUpdateCheck').value = num(cfg.updateCheckIntervalMinutes, 120);
  $('cfgAutoReboot').checked = cfg.autoReboot === true;
  $('cfgMqttHost').value = str(cfg.mqttHost);
  $('cfgMqttPort').value = num(cfg.mqttPort, 1883);
  $('cfgMqttProtocol').value = str(cfg.mqttProtocol);
  $('cfgMqttUser').value = str(cfg.mqttUser);
  $('cfgMqttPassword').value = str(cfg.mqttPassword);
  renderQuiet();
  renderStaged();
}

function renderQuiet() {
  var box = $('quietRows');
  clear(box);
  var rows = Array.isArray(cfg.quietHours) ? cfg.quietHours : [];
  rows.forEach(function (expr, i) {
    var row = el('div', 'quietRow');
    var input = el('input');
    input.type = 'text';
    input.value = str(expr);
    input.spellcheck = false;
    input.addEventListener('change', function () { cfg.quietHours[i] = input.value.trim(); });
    var del = el('button', 'danger', 'Remove');
    del.type = 'button';
    del.addEventListener('click', function () { cfg.quietHours.splice(i, 1); renderQuiet(); });
    row.appendChild(input);
    row.appendChild(del);
    box.appendChild(row);
  });
  if (!rows.length) {
    box.appendChild(el('p', 'note', 'No quiet windows: the panel stays lit. The screen is off whenever '
        + 'any expression matches the current minute in the time zone above.'));
  }
}

function collectConfig() {
  var out = JSON.parse(JSON.stringify(cfg));
  out.backends = backends();
  var quiet = [];
  var inputs = $('quietRows').querySelectorAll('input');
  for (var i = 0; i < inputs.length; i++) {
    var v = (inputs[i].value || '').trim();
    if (v) { quiet.push(v); }
  }
  out.quietHours = quiet;
  out.interval = Math.max(1, parseInt($('cfgInterval').value, 10) || 1);
  out.selectedTimeZoneId = ($('cfgTimezone').value || '').trim();
  out.updateManifestUrl = ($('cfgUpdateUrl').value || '').trim();
  var uc = parseInt($('cfgUpdateCheck').value, 10);
  out.updateCheckIntervalMinutes = isNaN(uc) ? 120 : Math.max(5, Math.min(1440, uc));
  out.autoReboot = $('cfgAutoReboot').checked;
  out.mqttHost = ($('cfgMqttHost').value || '').trim();
  var mp = parseInt($('cfgMqttPort').value, 10);
  out.mqttPort = isNaN(mp) ? 1883 : mp;
  out.mqttProtocol = ($('cfgMqttProtocol').value || '').trim();
  out.mqttUser = ($('cfgMqttUser').value || '').trim();
  out.mqttPassword = $('cfgMqttPassword').value || '';
  return out;
}

function saveConfig() {
  if (!cfg) { toast('Load the configuration first.'); return; }
  var body = $('rawJson').hidden ? collectConfig() : null;
  if (body === null) {
    try { body = JSON.parse($('rawJson').value); }
    catch (e) { statusLine('cfgStatus', 'the raw JSON will not parse: ' + e.message, 'bad'); return; }
  }
  statusLine('cfgStatus', 'saving…');
  req('POST', '/config', { body: JSON.stringify(body), json: true, tokenGate: true })
      .then(function () {
        statusLine('cfgStatus', 'saved — configuration written, time zone re-applied, rotation '
            + 'restarted, pool rebuilt on the next tick', 'ok');
        // Re-read the document rather than rendering the one just posted. The frame normalises on the
        // way in — it assigns missing backend ids, appends the trailing slash an immich host needs,
        // blanks the API pin on a non-immich row, drops duplicate web and local entries — so
        // rendering the POSTed body would show a document that is not what is stored, and the next
        // Save would push the un-normalised version back. Skipping the re-render altogether was the
        // original bug: a raw-JSON edit followed by a press of Save on the visible form silently
        // reverted every field the raw text had changed and the controls had never been told about.
        return ensureConfig(true);
      })
      .catch(function (e) { statusLine('cfgStatus', 'not saved: ' + e.message, 'bad'); });
}

function exportConfig() {
  if (!token()) { toast('Configuration token needed — press “token” above.'); return; }
  location.href = withToken('/config/download');
}

function importConfig(file) {
  var rd = new FileReader();
  rd.onload = function () {
    var text = String(rd.result);
    try { JSON.parse(text); }
    catch (e) { statusLine('cfgStatus', 'that file is not JSON: ' + e.message, 'bad'); return; }
    statusLine('cfgStatus', 'importing…');
    req('POST', '/config/import', { body: text, tokenGate: true }).then(function () {
      statusLine('cfgStatus', 'imported — reloading the editor', 'ok');
      ensureConfig(true);
    }).catch(function (e) { statusLine('cfgStatus', 'import failed: ' + e.message, 'bad'); });
  };
  rd.readAsText(file);
}

/* Text size: the response reports the value now in effect rather than the one that was sent, so a
   refusal reads as a refusal; and it reports no measured number at all, because the apply lands on the
   UI thread and a read taken beside it on a web worker describes the instant, not the change. Hence the
   reload, and the measured number coming from /state's font block. */
function setFontScale(value) {
  statusLine('fontStatus', 'applying…');
  req('POST', '/fontscale', { body: value, tokenGate: true }).then(function (j) {
    var inEffect = num(j.percent, 0);
    statusLine('fontStatus', (inEffect === num(j.requestedPercent, -1) ? 'set to ' : 'refused, still ')
        + inEffect + '% (' + fmtFloat(j.pxPerSp, 3) + ' px per sp) — reloading the page', 'ok');
    setTimeout(function () { location.reload(); }, 700);
  }).catch(function (e) { statusLine('fontStatus', e.message, 'bad'); });
}

function loadFontFacts() {
  var n = $('fontNote');
  if (!n) { return; }
  req('GET', '/state?skip=' + STATE_SKIP, { silent403: true }).then(function (j) {
    var f = (j && j.font) || {};
    clear(n);
    n.appendChild(el('span', null,
        'A multiplier on every text size this frame draws — the debug board, the now-playing banner, '
        + 'the options dialog. One sp currently costs ' + fmtFloat(f.appliedPxPerSp, 3) + ' px here '
        + '(the rule asks for ' + fmtFloat(f.pxPerSp, 3) + ' px; the ROM alone would have used '
        + fmtFloat(f.romPxPerSp, 3) + ' px). Per-frame state: importing a configuration cannot resize '
        + 'another frame’s text. Store says: ' + str(f.store) + '.'));
  }).catch(function () { /* the note stays as authored; the frame is unreachable, not the control */ });
}

/* ---------------------------------------------------------------- update */

var stagedSig = '';

function renderStaged() {
  var box = $('stagedBlock');
  if (!box) { return; }
  var u = (state && state.update) || {};
  var staged = u.stagedApk || {};
  // The page polls /state every ten seconds and Settings is a form a person is typing into and
  // about to press buttons in. Rebuilding this card on every poll would swallow the press, so it is
  // rebuilt only when the staged facts actually moved.
  var sig = [staged.present, staged.bytes, u.expectedVersionName, u.expectedVersionCode,
             u.stagedSha256, u.stagedSource, staged.owned, u.state].join('|');
  if (sig === stagedSig && box.firstChild) { return; }
  stagedSig = sig;
  clear(box);
  if (!bool(staged.present)) {
    box.appendChild(el('p', 'note', 'Nothing staged.'
        + (str(u.state) ? ' Update state: ' + str(u.state) + '.' : '')));
    return;
  }
  var card = el('div', 'banner');
  card.appendChild(el('div', null, 'Staged: ' + (str(u.expectedVersionName)
      || num(u.expectedVersionCode, 0)) + ' · ' + fmtBytes(staged.bytes)));
  card.appendChild(el('div', 'note', 'SHA-256 ' + str(u.stagedSha256)
      + ' — check it against the published release before installing. Source: '
      + str(u.stagedSource) + '; owned by the update state: ' + fmtBool(staged.owned) + '.'));
  var actions = el('div', 'actions');
  var install = el('button', 'primary', 'Install on the frame');
  install.type = 'button';
  install.addEventListener('click', function () { control('install-staged'); });
  var reset = el('button', 'danger', 'Discard staged');
  reset.type = 'button';
  reset.addEventListener('click', function () { control('update-reset'); });
  var check = el('button', 'ghost', 'Check for updates');
  check.type = 'button';
  check.addEventListener('click', function () { control('check-updates'); });
  actions.appendChild(install);
  actions.appendChild(reset);
  actions.appendChild(check);
  card.appendChild(actions);
  box.appendChild(card);
}

function uploadApk(file) {
  statusLine('apkStatus', 'uploading ' + fmtBytes(file.size) + '…');
  var fd = new FormData();
  fd.append('file', file);
  req('POST', withToken('/update'), { body: fd }).then(function (j) {
    if (j && j.ok) {
      statusLine('apkStatus', 'staged · SHA-256 ' + str(j.sha256) + ' — verify it against the published '
          + 'release, then Install on the frame.', 'ok');
      pollState().then(renderStaged);
    } else if (j && str(j.reason) === 'staging-queued') {
      statusLine('apkStatus', 'not refused — your file is kept and queued for verification, which can '
          + 'still reject it. Check /logs and the update state for the verdict; do not upload again.',
          'warn');
    } else {
      statusLine('apkStatus', 'rejected: ' + str(j && j.reason), 'bad');
    }
    $('apkFile').value = '';
  }).catch(function (e) { statusLine('apkStatus', 'upload failed: ' + e.message, 'bad'); });
}

/* ---------------------------------------------------------------- control actions */

function control(action, method) {
  var path = '/control?action=' + encodeURIComponent(action);
  return req(method || 'GET', path).then(function (j) {
    toast(str(j && j.action) + ': ' + (bool(j && j.fired) ? 'fired' : 'unknown action'));
    if (str(j && j.action) === 'brightness') {
      // A press is also a wake-up: it asserts the display hold and uncovers what quiet hours hid, so
      // the read-back below is the part that matters.
      pollState();
    }
  }).catch(function (e) { fail(action, e); });
}

function sendKey(code) {
  req('POST', '/control?action=keyevent&code=' + encodeURIComponent(code)).then(function (j) {
    toast('keyevent ' + code + ': ' + (bool(j && j.fired) ? 'fired' : 'refused'));
  }).catch(function (e) { fail('keyevent', e); });
}

function runWatchdogRung(level) {
  var l = parseInt(level, 10);
  if (!(l >= 1 && l <= 5)) { toast('Name a rung from 1 to 5.'); return; }
  if (l === 5 && !window.confirm('Rung 5 reboots the device if “Reboot if nothing else recovers it” '
      + 'is on. Continue?')) { return; }
  req('POST', '/control?action=watchdog&level=' + l).then(function (j) {
    toast('watchdog rung ' + l + ': ' + (bool(j && j.fired) ? 'ran' : 'refused'));
    pollState();
  }).catch(function (e) { fail('watchdog', e); });
}

/* ---------------------------------------------------------------- Files */

var files = [];
var queue = [];

function localBanner(node) {
  if (!node) { return; }
  clear(node);
  // docs/WEBSERVER.md: with no `local` entry nothing ever scans filesDir/uploaded. An upload then
  // lands, lists, downloads, and never reaches the screen — with no error anywhere. Say it here,
  // where somebody is about to upload.
  // "no enabled one", not "none": an entry switched off with the enabled flag scans nothing either, and
  // the operator's fix is to switch it on rather than to add a second row.
  node.appendChild(banner('warn', 'This frame has no enabled local uploads backend, so files you send '
      + 'will arrive and list here but will never appear on the wall. Add one on the Backends tab, or '
      + 'switch the existing row back on, and save.',
      'Add one now', function () {
        showView('backends');
        ensureConfig().then(function () {
          if (cfg && !hasLocalBackend()) { addBackend('local'); }
        });
      }));
  node.hidden = false;
}

function renderLocalBanner() {
  var missing = cfg && !hasLocalBackend();
  [['localMissing', $('localMissing')], ['localMissingFiles', $('localMissingFiles')]]
      .forEach(function (pair) {
        var node = pair[1];
        if (!node) { return; }
        if (!cfg) { node.hidden = true; return; }
        if (missing) { localBanner(node); } else { clear(node); node.hidden = true; }
      });
}

function loadFiles() {
  req('GET', '/files', { silent403: true }).then(function (j) {
    files = Array.isArray(j) ? j : [];
    renderFiles();
    renderLastUploaded();
  }).catch(function (e) { fail('files', e); });
}

function renderFiles() {
  var list = $('fileList');
  clear(list);
  $('fileCount').textContent = files.length ? '(' + files.length + ')' : '';
  if (!files.length) {
    list.appendChild(el('li', null, 'Nothing uploaded yet.'));
    return;
  }
  for (var i = 0; i < files.length; i++) { list.appendChild(fileRow(files[i])); }
}

function fileRow(f) {
  var name = str(f.name);
  var li = el('li');
  li.appendChild(el('div', 'fname', name));
  var meta = el('div', 'fmeta', fmtBytes(f.size) + ' · ' + fmtTime(f.lastModified)
      + (isVideo(name) ? ' · video' : (isImage(name) ? ' · image' : '')));
  li.appendChild(meta);
  if (/\.incompat\.txt$/i.test(name)) {
    li.appendChild(el('div', 'fside', 'compatibility report'));
  }
  var side = sidecarFor(files, name);
  if (side) {
    var badge = el('span', 'badge warn', 'out of rotation');
    badge.addEventListener('click', function () { openTextFile(fileUrl(side, false), side); });
    li.appendChild(badge);
  }
  var acts = el('div', 'fact');
  if (isImage(name) || isVideo(name)) {
    acts.appendChild(smallBtn('Preview', function () { openMedia(name, false); }));
  } else if (/\.txt$/i.test(name)) {
    acts.appendChild(smallBtn('Read', function () { openTextFile(fileUrl(name, false), name); }));
  }
  acts.appendChild(smallBtn('Save', function () { location.href = fileUrl(name, true); }));
  var del = smallBtn('Delete', function () { deleteFile(name); });
  del.classList.add('danger');
  acts.appendChild(del);
  li.appendChild(acts);
  return li;
}

function smallBtn(label, fn) {
  var b = el('button', null, label);
  b.type = 'button';
  b.addEventListener('click', fn);
  return b;
}

/* /files/<name> is inline now, which is what makes a preview possible; ?dl=1 keeps the attachment form
   for the Save button. */
function fileUrl(name, download) {
  return '/files/' + encodeURIComponent(name) + (download ? '?dl=1' : '');
}

function sidecarFor(list, name) {
  if (/\.incompat\.txt$/i.test(name)) { return null; }
  var want = name + '.incompat.txt';
  for (var i = 0; i < list.length; i++) {
    if (str(list[i].name) === want) { return want; }
  }
  return null;
}

function isImage(name) { return /\.(jpe?g|png|gif|webp)$/i.test(name); }
function isVideo(name) { return /\.(mp4|m4v|mov|mkv|ts|webm)$/i.test(name); }

function openMedia(name, download) {
  openSheet(name, function (body) {
    var url = fileUrl(name, download);
    if (isVideo(name)) {
      var v = el('video');
      v.src = url;
      v.controls = true;
      body.appendChild(v);
    } else {
      var img = el('img');
      img.src = url;
      img.alt = name;
      body.appendChild(img);
    }
    body.appendChild(el('p', 'note', 'Served at its full size — the frame stores what you sent and '
        + 'does no resizing of its own.'));
  });
}

/* Reads a body from whichever route serves it. The URL is passed in rather than derived from the name,
   because three stores hold text a person opens here and each has its own prefix: /files/, /report/,
   /crash/. Deriving it from the name sent every report and crash body to /files/, where the frame
   answers 404 — and the Read button looked like a broken file rather than a wrong route. */
function openTextFile(url, title) {
  openSheet(title, function (body) {
    var pre = el('pre');
    pre.textContent = 'loading…';
    body.appendChild(pre);
    getText(url).then(function (text) { pre.textContent = text; })
        .catch(function (e) { pre.textContent = 'could not read: ' + e.message; });
  });
}

function deleteFile(name) {
  if (!window.confirm('Delete ' + name + ' from the frame? Its place in the rotation clears at the next '
      + 'pool rebuild.')) { return; }
  req('POST', '/files/' + encodeURIComponent(name) + '/delete')
      .then(function () { loadFiles(); })
      .catch(function (e) { fail('delete', e); });
}

function renderStorageNote() {
  var node = $('storageNote');
  if (!node) { return; }
  var st = ((state || {}).telemetry || {}).storage || {};
  clear(node);
  if (num(st.totalBytes, 0) <= 0) { return; }
  var free = num(st.availBytes, 0);
  var used = st.totalBytes - free;
  var margin = num(st.marginBytes, 0);
  node.appendChild(el('span', null, fmtBytes(free) + ' free on /data of ' + fmtBytes(st.totalBytes)
      + ' — the media cache keeps at least ' + fmtBytes(margin) + ' free, and this app’s own uploads '
      + 'live outside that cache and are never evicted.'));
  if (free < margin * 2) { node.className = 'note'; node.style.color = 'var(--warn)'; }
}

/** The newest upload, at full size in a small frame — what the issue asked for and the reason
 *  /files/<name> is inline now. One image request per page load, and nothing else fetches an image. */
function renderLastUploaded() {
  var box = $('lastShot');
  if (!box) { return; }
  clear(box);
  // The entry, not just its name: the caption underneath prints this file's own timestamp, and taking
  // it from files[0] described a different file whenever the newest upload was a video or a sidecar
  // report — exactly the case where the newest thing on disk is not the newest photo.
  var newest = null;
  for (var i = 0; i < files.length; i++) {
    var n = str(files[i].name);
    if (isImage(n) && !/\.incompat\.txt$/i.test(n)) { newest = files[i]; break; }
  }
  if (!newest) {
    box.appendChild(el('span', 'note', files.length
        ? 'no image among the uploaded files yet'
        : 'nothing uploaded yet'));
    return;
  }
  var nm = str(newest.name);
  box.appendChild(el('p', 'note', nm + ' · ' + fmtTime(newest.lastModified)
      + ' — where you left off'));
  var img = el('img');
  img.loading = 'lazy';
  img.alt = nm;
  img.src = fileUrl(nm, false);
  box.appendChild(img);
}

/* Upload queue.
 *
 * One file per request: the frame's own caps — MAX_UPLOAD_PARTS, MAX_UPLOAD_BYTES per file,
 * MAX_UPLOAD_TOTAL_BYTES per request, all three read from /boot rather than repeated here — become
 * unreachable from this page, and more to the point a request that breaches one lands zero files — so
 * an all-or-nothing batch is exactly what lost the operator in #133 their first big run. Sending
 * nothing until Start is pressed is the other half: the cap note is readable before bytes move.
 *
 * XHR rather than fetch because fetch cannot report upload progress, and the whole point is that the
 * bar moves while the frame is still accepting bytes. */

var uploading = false;

function onPickFiles(input) {
  // Choosing files replaces the queue, so doing it mid-upload would drop the file currently in flight
  // off the list while its request is still running against the frame — the list would say nothing was
  // happening and then a stray success would appear. Say so instead of quietly losing the record.
  if (uploading) {
    toast('An upload is running — wait for it to finish, then choose files again.');
    input.value = '';
    return;
  }
  queue = [];
  for (var i = 0; i < input.files.length; i++) { queue.push({ file: input.files[i], state: 'wait' }); }
  renderQueue();
}

function renderQueue() {
  var start = $('uploadStart');
  var retry = $('uploadRetry');
  var note = $('queueNote');
  var pending = queue.filter(function (q) { return q.state === 'wait'; }).length;
  var failed = queue.filter(function (q) { return q.state === 'fail'; }).length;
  var done = queue.filter(function (q) { return q.state === 'ok'; }).length;
  note.hidden = !queue.length;
  clear(note);
  if (queue.length) {
    var bytes = queue.reduce(function (a, q) { return a + q.file.size; }, 0);
    note.appendChild(el('span', null, queue.length + ' file(s), ' + fmtBytes(bytes)
        + ' in total. ' + (pending ? pending + ' still waiting' : '')
        + (failed ? ' · ' + failed + ' failed' : '')
        + (done ? ' · ' + done + ' sent' : '')
        + (uploading ? '' : '. Nothing has been sent until you press Start.')));
  }
  // One rule, one place. Disabling Start inside runQueue() and then calling renderQueue() two
  // statements later recomputed it from the still-queued files and re-enabled the button on every item,
  // so a second press started a second run over the same files.
  start.disabled = uploading || pending === 0;
  retry.hidden = uploading || failed === 0;
  renderUploadList();
}

function renderUploadList() {
  var list = $('uploadList');
  clear(list);
  queue.forEach(function (q) {
    var cls = q.state === 'ok' ? 'ok' : (q.state === 'fail' ? 'bad' : (q.state === 'doing' ? 'doing' : ''));
    list.appendChild(el('li', cls, q.file.name + ' — ' + fmtBytes(q.file.size)
        + (q.error ? ' — ' + q.error : '')));
  });
}

function setBar(done, total) {
  var box = $('uploadProgress');
  var bar = $('uploadBar');
  box.hidden = total <= 0;
  var p = total > 0 ? Math.max(0, Math.min(1000, Math.round(1000 * done / total))) : 0;
  bar.style.width = (p / 10) + '%';
  return p;
}

function runQueue(onlyFailed) {
  var todo = queue.filter(function (q) { return onlyFailed ? q.state === 'fail' : q.state === 'wait'; });
  if (!todo.length) { return; }
  if (onlyFailed) { queue.forEach(function (q) { if (q.state === 'fail') { q.state = 'wait'; q.error = ''; } }); }
  uploading = true;
  renderQueue();
  var i = 0;
  var sent = 0;
  var next = function () {
    if (i >= todo.length) {
      uploading = false;
      statusLine('uploadStatus', sent + ' of ' + todo.length + ' sent'
          + (queue.some(function (q) { return q.state === 'fail'; })
              ? ' — some failed; Retry failed sends only those' : ''),
          queue.some(function (q) { return q.state === 'fail'; }) ? 'bad' : 'ok');
      setBar(0, 0);
      renderQueue();
      loadFiles();
      return;
    }
    var item = todo[i];
    item.state = 'doing';
    item.error = '';
    renderQueue();
    statusLine('uploadStatus', 'sending ' + (i + 1) + ' of ' + todo.length + ' — ' + item.file.name);
    uploadOne(item, function (done, total) {
      var overall = setBar(done, total);
      statusLine('uploadStatus', 'sending ' + (i + 1) + ' of ' + todo.length + ' — ' + item.file.name
          + ' (' + (overall / 10).toFixed(0) + '%)');
    }).then(function () {
      item.state = 'ok';
      sent++;
      i++;
      pollState();
      next();
    }).catch(function (e) {
      item.state = 'fail';
      item.error = e.message;
      i++;
      next();
    });
  };
  next();
}

function uploadOne(item, onProgress) {
  return new Promise(function (resolve, reject) {
    var fd = new FormData();
    fd.append('file', item.file, item.file.name);
    var xhr = new XMLHttpRequest();
    xhr.open('POST', '/upload', true);
    xhr.upload.onprogress = function (ev) {
      if (ev.lengthComputable && onProgress) { onProgress(ev.loaded, ev.total); }
    };
    xhr.onload = function () {
      var j = null;
      try { j = JSON.parse(xhr.responseText); } catch (e) { j = null; }
      if (xhr.status >= 200 && xhr.status < 300 && j && j.ok) {
        var names = Array.isArray(j.files) ? j.files : [];
        // A rename failure on the destination is the only way a part is dropped while ok stays true,
        // so the answer's file list is the record, not the status code.
        resolve(names.length ? names[0] : item.file.name);
      } else {
        reject(new Error((j && (j.msg || j.error)) || ('HTTP ' + xhr.status)));
      }
    };
    xhr.onerror = function () { reject(new Error('connection lost')); };
    xhr.ontimeout = function () { reject(new Error('timed out')); };
    xhr.send(fd);
  });
}

/* ---------------------------------------------------------------- Diagnostics */

var logLines = 400;
var logTimer = 0;

function loadDiag() {
  loadLog();
  loadReports();
  loadCrashes();
  loadStateDoc();
}

function loadLog() {
  var node = $('logText');
  node.textContent = 'loading…';
  // The on-disk half first: it is the durable record, and logcat's ~13 minutes is why this app keeps it.
  getText('/log/file?lines=' + logLines).then(function (text) {
    node.textContent = text || '(empty)';
  }).catch(function (e) { node.textContent = 'could not read: ' + e.message; });
}

/* Follow is the one place this page polls something other than /state, so it obeys the same two
   rules: stop when the view is not Diagnostics, and stop when the tab is hidden. A phone left on the
   Diagnostics tab should not keep tailing a log it is no longer looking at — every request here takes
   one of the frame's three web threads. */
function stopLogFollow() {
  if (!logTimer) { return; }
  clearInterval(logTimer);
  logTimer = 0;
  var chk = $('logFollow');
  if (chk) { chk.checked = false; }
}

function logFollowChanged(on) {
  if (logTimer) { clearInterval(logTimer); logTimer = 0; }
  if (!on) { loadLog(); return; }
  var node = $('logText');
  var tick = function () {
    if (document.hidden || current !== 'diag') { return; }
    req('GET', '/log.json?lines=200', { silent403: true }).then(function (j) {
      var rows = (Array.isArray(j) ? j : []).map(function (e) {
        return str(e.ts) + ' ' + str(e.level) + ' [' + str(e.tag) + '] ' + str(e.msg);
      });
      node.textContent = rows.join('\n') || '(empty)';
      node.scrollTop = node.scrollHeight;
    }).catch(function () { /* a dropped request is not worth a dialog per 5 s */ });
  };
  tick();
  logTimer = setInterval(tick, 5000);
}

function loadReports() {
  req('GET', '/reports.json', { silent403: true }).then(function (j) {
    var list = $('reportList');
    clear(list);
    var arr = Array.isArray(j) ? j : [];
    if (!arr.length) {
      list.appendChild(el('li', null, 'No reports stored. One is written when the ladder reaches its '
          + 'reboot rung (whether or not the reboot was allowed), when the main thread stops running, '
          + 'and when you press Capture now. Kept 30 days, or until 8 MB / 40 files.'));
      return;
    }
    arr.forEach(function (r) { list.appendChild(reportRow(r)); });
  }).catch(function (e) { fail('reports', e); });
}

function reportRow(r) {
  var name = str(r.name);
  var li = el('li');
  li.appendChild(el('div', 'fname', fmtTime(r.epochMillis) + ' · ' + str(r.trigger)));
  li.appendChild(el('div', 'fmeta', str(r.reason || name) + ' · ' + fmtBytes(r.size)
      + ' · build ' + num(r.versionCode, 0)));
  var acts = el('div', 'fact');
  acts.appendChild(smallBtn('Read', function () {
    openTextFile('/report/' + encodeURIComponent(name), name);
  }));
  acts.appendChild(smallBtn('Save', function () { location.href = '/report/'
      + encodeURIComponent(name); }));
  var del = smallBtn('Delete', function () {
    if (!window.confirm('Delete ' + name + '?')) { return; }
    req('POST', '/report/' + encodeURIComponent(name) + '/delete').then(loadReports)
        .catch(function (e) { fail('delete report', e); });
  });
  del.classList.add('danger');
  acts.appendChild(del);
  li.appendChild(acts);
  return li;
}

function captureReport() {
  // Said before the fetch resolves: a capture on a wedged frame can take the whole deadline, and a
  // button that appears to do nothing invites a second press.
  statusLine('captureStatus', 'capturing… (up to 8 s)');
  $('captureReport').disabled = true;
  req('POST', '/reports/capture').then(function (j) {
    if (j && j.ok) {
      statusLine('captureStatus', 'wrote ' + str(j.name) + ' (' + fmtBytes(j.bytes) + ' in '
          + num(j.elapsedMs, 0) + ' ms)', 'ok');
      loadReports();
    } else {
      statusLine('captureStatus', str(j && j.msg) || 'no report written', 'bad');
    }
  }).catch(function (e) { statusLine('captureStatus', e.message, 'bad'); })
      .then(function () { $('captureReport').disabled = false; });
}

function clearMediaCache() {
  // A whole-store purge, so it asks first — the same shape as the Delete buttons. The count it reports is
  // files the frame was entitled to delete, which is not the same as bytes: a file that refused to unlink
  // is not counted.
  if (!window.confirm('Clear this frame’s media cache? It deletes every downloaded original and server'
      + ' transcode. Nothing you uploaded is touched, and the frame re-downloads what it needs.')) {
    return;
  }
  statusLine('clearCacheStatus', 'clearing…');
  $('clearCache').disabled = true;
  req('POST', '/cache/clear', { tokenGate: true }).then(function (j) {
    if (j && j.ok) {
      statusLine('clearCacheStatus', 'removed ' + num(j.removed, 0) + ' cached files', 'ok');
      // The raw document on this same tab is where the new free space is readable; the Info tab's note
      // keeps its older figure until the next poll.
      loadStateDoc();
    } else {
      statusLine('clearCacheStatus', str(j && j.msg) || 'nothing cleared', 'bad');
    }
  }).catch(function (e) { statusLine('clearCacheStatus', e.message, 'bad'); })
      .then(function () { $('clearCache').disabled = false; });
}

function loadCrashes() {
  req('GET', '/crash.json', { silent403: true }).then(function (j) {
    var list = $('crashList');
    clear(list);
    var arr = Array.isArray(j) ? j : [];
    if (!arr.length) {
      list.appendChild(el('li', null, 'No crash reports stored. Kept 14 days or 4 MB. /state’s '
          + 'crash.sources says whether each capture source was readable — “unavailable” is not the '
          + 'same as “nothing crashed”.'));
      return;
    }
    arr.forEach(function (c) { list.appendChild(crashRow(c)); });
  }).catch(function (e) { fail('crashes', e); });
}

function crashRow(c) {
  var name = str(c.name);
  var li = el('li');
  li.appendChild(el('div', 'fname', fmtTime(c.epochMillis) + ' · ' + str(c.kind)));
  li.appendChild(el('div', 'fmeta', str(c.exception || name) + ' · ' + fmtBytes(c.size)));
  li.appendChild(el('div', 'fmeta', 'A release trace is obfuscated: retrace it against mapping-'
      + num(c.versionCode, 0) + '.txt.gz, archived beside the APK.'));
  var acts = el('div', 'fact');
  acts.appendChild(smallBtn('Read', function () {
    openTextFile('/crash/' + encodeURIComponent(name), name);
  }));
  acts.appendChild(smallBtn('Save', function () { location.href = '/crash/' + encodeURIComponent(name); }));
  var del = smallBtn('Delete', function () {
    if (!window.confirm('Delete crash report ' + name + '?')) { return; }
    req('POST', '/crash/' + encodeURIComponent(name) + '/delete').then(loadCrashes)
        .catch(function (e) { fail('delete crash', e); });
  });
  del.classList.add('danger');
  acts.appendChild(del);
  li.appendChild(acts);
  return li;
}

/* The whole document, skip-list free: this is where `panelShape`, the four TLS gates and a store's
   lastDispatch are read when a fact on Info is not enough. */
function loadStateDoc() {
  var node = $('stateText');
  node.textContent = 'loading…';
  req('GET', '/state', { silent403: true }).then(function (j) {
    node.textContent = JSON.stringify(j, null, 1);
  }).catch(function (e) { node.textContent = 'could not read: ' + e.message; });
}

/* ---------------------------------------------------------------- device name */

function setDeviceName() {
  var v = $('devName').value;
  statusLine('nameStatus', 'saving…');
  req('POST', withToken('/devicename'), { body: v }).then(function (j) {
    var name = str(j && j.name);
    statusLine('nameStatus', (bool(j && j.cleared) ? 'name cleared' : 'name saved')
        + ' — reloading the page', 'ok');
    setTimeout(function () { location.reload(); }, 700);
  }).catch(function (e) { statusLine('nameStatus', 'rejected: ' + e.message, 'bad'); });
}

/* ---------------------------------------------------------------- token dialog */

function openTokenDialog() {
  $('tokenInput').value = token();
  if (typeof $('tokenDialog').showModal === 'function') { $('tokenDialog').showModal(); }
  else { $('tokenInput').focus(); }
}

function saveTokenDialog() {
  rememberToken(($('tokenInput').value || '').trim());
  if (typeof $('tokenDialog').close === 'function') { $('tokenDialog').close(); }
  renderGates();
  ensureConfig(true);
  toast(token() ? 'token remembered in this browser' : 'token cleared');
}

/* ---------------------------------------------------------------- wiring */

function labelled(text, input) {
  var lab = el('label');
  lab.appendChild(el('span', null, text));
  lab.appendChild(input);
  return lab;
}

function wire() {
  $('tabs').addEventListener('click', function (ev) {
    var t = ev.target;
    if (t && t.getAttribute && t.getAttribute('data-view')) { showView(t.getAttribute('data-view')); }
  });
  document.querySelectorAll('.actions [data-act]').forEach(function (b) {
    b.addEventListener('click', function () { control(b.getAttribute('data-act'),
        b.getAttribute('data-method') || 'GET'); });
  });
  $('refreshBtn').addEventListener('click', function () { pollState(); });
  $('tokenBtn').addEventListener('click', openTokenDialog);
  // A disclosure, not a link: tapping the pill once explains what the switch costs, tapping it again
  // gets it out of the way. Keyboard-reachable through the button, announced by aria-expanded.
  $('trustedState').addEventListener('click', toggleTrustedNote);
  $('tokenSave').addEventListener('click', saveTokenDialog);
  $('sheetClose').addEventListener('click', closeSheet);
  $('overlay').addEventListener('click', function (ev) { if (ev.target === $('overlay')) { closeSheet(); } });

  $('addImmich').addEventListener('click', function () { addBackend('immich'); });
  $('addFlickr').addEventListener('click', function () { addBackend('flickr'); });
  $('addLocal').addEventListener('click', function () { addBackend('local'); });
  $('addWeb').addEventListener('click', function () { addBackend('web'); });
  $('forgetBtn').addEventListener('click', function () {
    var flickrs = backends().filter(function (b) { return str(b.type) === 'flickr'; });
    if (!flickrs.length) { toast('No Flickr backend is configured on this frame.'); return; }
    if (flickrs.length > 1) {
      var pick = window.prompt('Which Flickr backend? One of: '
          + flickrs.map(function (b) { return str(b.id); }).join(', '));
      if (pick) { forgetBackend(pick.trim()); }
      return;
    }
    forgetBackend(str(flickrs[0].id));
  });

  $('fileInput').addEventListener('change', function () { onPickFiles(this); });
  $('uploadStart').addEventListener('click', function () { runQueue(false); });
  $('uploadRetry').addEventListener('click', function () { runQueue(true); });

  $('addQuiet').addEventListener('click', function () {
    if (!cfg) { return; }
    if (!Array.isArray(cfg.quietHours)) { cfg.quietHours = []; }
    cfg.quietHours.push('* 22-23,0-6 * * *');
    renderQuiet();
  });
  $('saveCfg').addEventListener('click', saveConfig);
  $('exportCfg').addEventListener('click', exportConfig);
  $('importCfg').addEventListener('click', function () { $('cfgImportFile').click(); });
  $('cfgImportFile').addEventListener('change', function () {
    var f = this.files && this.files[0];
    this.value = '';
    if (f) { importConfig(f); }
  });
  $('rawToggle').addEventListener('click', function () {
    var box = $('rawJson');
    box.hidden = !box.hidden;
    if (!box.hidden) { box.value = JSON.stringify(collectConfig(), null, 1); }
  });
  $('setFontScale').addEventListener('click', function () { setFontScale($('fontScale').value); });
  $('resetFontScale').addEventListener('click', function () { setFontScale('1'); });
  $('setName').addEventListener('click', setDeviceName);
  $('uploadApk').addEventListener('click', function () {
    var f = $('apkFile').files && $('apkFile').files[0];
    if (!f) { toast('Choose an APK file first.'); return; }
    uploadApk(f);
  });

  $('sendKey').addEventListener('click', function () { sendKey($('keycode').value); });
  document.querySelectorAll('[data-fill]').forEach(function (b) {
    b.addEventListener('click', function () { $('keycode').value = b.getAttribute('data-fill'); });
  });
  $('wdRun').addEventListener('click', function () { runWatchdogRung($('wdLevel').value); });

  $('logRefresh').addEventListener('click', loadLog);

  $('prevLoad').addEventListener('click', function () { prevLoaded = true; renderPreview(); });
  $('prevReload').addEventListener('click', function () {
    // Reload, not unload: drop the element and put the same one back, because a <video> that already
    // buffered keeps its old stream and the operator pressing this is asking for the file as it is now.
    // prevLoaded stays true so a clip comes back as a clip rather than falling back to the Load button.
    prevFailed = '';
    prevShown = '';
    var st = $('prevStage');
    dropStage(st);
    renderPreview();
  });
  $('logMore').addEventListener('click', function () { logLines = Math.min(4000, logLines * 2); loadLog(); });
  $('logFollow').addEventListener('change', function () { logFollowChanged(this.checked); });
  $('captureReport').addEventListener('click', captureReport);
  $('clearCache').addEventListener('click', clearMediaCache);
  $('stateRefresh').addEventListener('click', loadStateDoc);

  document.addEventListener('visibilitychange', restartPolling);
}

function start() {
  wire();
  showView(pickInitialView(), false);
  loadBoot().catch(function (e) { fail('boot', e); }).then(function () {
    renderGates();
    return pollState();
  }).then(function () {
    return ensureConfig();
  }).catch(function () { /* each surface reports its own failure; the page must still stand */ });
}

if (document.readyState === 'loading') {
  document.addEventListener('DOMContentLoaded', start);
} else {
  start();
}
