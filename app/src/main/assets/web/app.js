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

var VIEWS = ['info', 'backends', 'files', 'settings', 'diag'];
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
  restartPolling();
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
        'Files go one at a time, so a batch that loses its way loses one photo rather than the whole '
        + 'set. The frame itself refuses more than ' + num(caps.maxParts, 32) + ' files in a single '
        + 'request, ' + fmtBytes(caps.maxBytesPerFile) + ' in one file or '
        + fmtBytes(caps.maxBytesTotal) + ' in one request — limits this page reads from the frame '
        + 'rather than from a manual.'));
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
  // the report; this line only says it happened.
  if (str(boot.rebootNote)) {
    w.appendChild(banner('warn', str(boot.rebootNote) + ' — the report is on the Diagnostics tab.'));
  }
  if (!bool(boot.trustedNetwork)) {
    w.appendChild(banner('warn',
        'Trusted Network is off on the frame, so its configuration, label, text size, APK upload and '
        + 'removal requests are closed. Everything on the Info, Files and Diagnostics tabs still works. '
        + 'Switch it on in the options dialog on the frame itself.'));
  }
  w.hidden = !w.firstChild;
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
    // Said at pick time, before a byte moves: #133 asked for the 32-file limit to be visible the moment
    // an oversized selection is made, and an operator who learns it from a manual mid-transfer has
    // already lost the batch. The cap is not a failure here — files go one per request — but the
    // operator should still see that the frame would have refused this as a single request.
    var cap = ((boot || {}).upload || {}).maxParts;
    if (cap && queue.length > cap) {
      note.appendChild(el('span', 'warn', ' ' + queue.length + ' is more than the ' + cap
          + ' files this frame accepts in one request. Sent as one batch that would have been refused '
          + 'outright and nothing would have been saved; here each file goes on its own, so all '
          + queue.length + ' will be sent and a dropped transfer costs one photo, not the set.'));
    }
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
  $('logMore').addEventListener('click', function () { logLines = Math.min(4000, logLines * 2); loadLog(); });
  $('logFollow').addEventListener('change', function () { logFollowChanged(this.checked); });
  $('captureReport').addEventListener('click', captureReport);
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
