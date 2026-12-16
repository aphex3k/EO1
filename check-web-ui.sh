#!/usr/bin/env bash
#
# check-web-ui.sh — ask the tree, and a built APK when one is given, whether the frame's web UI
# could possibly work.
#
# Usage:
#   ./check-web-ui.sh [<app-release.apk>]
#
# Exit status:
#   0  every check that could run passed
#   1  at least one failed — printed with the file and the rule it broke
#   2  usage error, or the subject of a check is missing (no assets/web/, no unzip for an APK)
#
# Environment:
#   EO1_WEB_UI_DIR   Read the source checks from this directory instead of
#                    app/src/main/assets/web. This is a test seam, not an opt-out: it exists so
#                    the gate can be shown to fail (copy the three files, break one, point this
#                    at the copy). The APK half always reads the APK.
#   EO1_UPDATE_WEBUI_OPTIONAL / EO1_SKIP_WEBUI_CHECK are read by publish-update.sh and
#                    deploy-release.sh, not here — this script has no skip, only a verdict.
#
# WHY THIS EXISTS — the source half. The page used to be ~700 lines of HTML and JavaScript
# concatenated inside WebServer as Java string literals, which made it unauthorable (every quote
# escaped, every line a `+`) and, worse, uncheckable: a `<script>` element is parsed whole before
# any of it runs, so ONE STRAY TOKEN left every handler undefined on a page that still rendered,
# whose tabs still switched and whose buttons still looked pressable. The only guard that existed
# was a JVM test asserting on fragments of the Java string — a test of the concatenation, not of
# the program. As real files under assets/web/ the script can be handed to `node --check`, so the
# syntax is verified before anything is signed. That is what the first check does, and it is the
# reason node's absence is a loud warning rather than a pass: on a build host without node this
# gate says "syntax not checked" out loud, because the failure it prevents is a page that looks
# alive and does nothing.
#
# The other source checks are the invariants the page's own contract rests on, each one cheap and
# none of them visible in a JVM test: index.html must carry a viewport meta (its absence is why a
# phone rendered the tables at desktop width and pinched), must pull in exactly /app.css and
# /app.js (those two paths are hardcoded in WebAssets.assetPathFor — a third one is a 404, a
# renamed one is a blank shell), and app.js must not contain innerHTML, which is this repo's
# escaping rule now that nothing server-side escapes anything: app.js touches the DOM only through
# createElement/textContent, so a frame value can never be parsed as markup. The innerHTML test
# reads code, not prose — a comment explaining the rule is allowed to name it — by lexically
# dropping // and /* */ comments with string state tracked. That is a scanner, not a parser, and
# errs the safe way: it can only under-report a sink inside an exotic literal, never reject prose.
# It also asserts app.js carries no tab characters, because this repo writes 4-space JS and a raw
# tab in a file that is otherwise spaces is a paste artifact that renders as whatever the viewer's
# tab stop happens to be. And it asks git whether these three files are ignored: an assets/ tree
# excluded by .gitignore builds fine from THIS working tree and from no other, so the release built
# on another machine would carry no UI at all with nothing in Gradle to say so.
#
# WHY THE APK HALF EXISTS — the belt against the resource shrinker. app/build.gradle sets
# `shrinkResources = true` for release, and the shrinker is documented to work on resource entries
# and resources.arsc, leaving assets/ packaged verbatim. That belief is load-bearing: the frame's
# ENTIRE control plane — every button, every diagnostic, the upload path, the token — is these
# three files, and a shrinker that decided one of them was unreferenced would produce a release
# that builds, signs, publishes, installs and answers every JSON route, with no page to click
# them from. Nothing in the Java references an asset by resource id, so no compiler error would
# ever appear. This is the same "prove the thing shipped" spirit as check-release-reflection.sh,
# which reads a built APK because R8 can delete a class no Java statement constructs: here the
# question is whether the package a frame would download still contains the UI at the exact paths
# WebAssets asks the AssetManager for, and whether each of them has bytes. A zero-length asset is
# called out separately because that is not an abstract worry — WebAssets.load() throws "asset …
# is empty" on it and WebServer answers with a plain-text refusal, so catching it at publish time
# is the difference between a fixable build and a frame behind glass that says "empty".
#
# One clarification this file owes the reader: AGENTS.md emits the shipped CA roots as generated
# compile-time constants rather than `assets/`/`res/raw` for a `shrinkResources` reason. That is a
# different decision about a different mechanism — res/raw entries go through resources.arsc and
# the shrinker, assets/ does not — and it is NOT a ban on assets/. The web UI lives in assets/
# deliberately. What the roots note does teach is the posture this gate takes: do not rely on the
# build system's documented behaviour for the thing that must survive, read the artifact.
#
# If the APK half ever fails, the answer is the constants fallback (generate the three files into
# Java, as RootBundle does for the anchors) — not a skipped gate.

set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
WEB_DIR="${EO1_WEB_UI_DIR:-$ROOT/app/src/main/assets/web}"

usage() { sed -n '1,17p' "$0" >&2; }

APK="${1:-}"
if [ "$#" -gt 1 ]; then
    echo "ERROR: expected at most one argument (the APK to inspect), got $#." >&2
    usage
    exit 2
fi
if [ ! -d "$WEB_DIR" ]; then
    echo "ERROR: no such asset directory: $WEB_DIR" >&2
    echo "       (EO1_WEB_UI_DIR is a test seam — unset it to check the real tree.)" >&2
    exit 2
fi
if [ -n "$APK" ] && [ ! -f "$APK" ]; then
    echo "ERROR: no such APK: $APK" >&2
    exit 2
fi

INDEX="$WEB_DIR/index.html"
CSS="$WEB_DIR/app.css"
JS="$WEB_DIR/app.js"

PROBLEM=""
fail() { PROBLEM="$PROBLEM
  $1"; }

# ---------------------------------------------------------------------------
# 1. Does the JavaScript parse?
# ---------------------------------------------------------------------------
SYNTAX="not checked"
for f in "$INDEX" "$CSS" "$JS"; do
    if [ ! -f "$f" ]; then
        echo "ERROR: $WEB_DIR is missing $(basename "$f") — the UI cannot ship without it." >&2
        exit 1
    fi
    if [ ! -s "$f" ]; then
        fail "$(basename "$f") is zero bytes: WebAssets refuses an empty asset at runtime, so the frame would answer its own control plane with a plain-text 'asset is empty'."
    fi
done

# And they have to be able to REACH a build: an assets/ directory excluded by .gitignore ships from
# this working tree and from nowhere else, so the next clean checkout — CI, another machine, the
# release box after a fresh clone — produces an APK with no UI in it and no error anywhere. git
# status would say nothing because git ignores ignored files quietly; this says it.
if command -v git >/dev/null 2>&1; then
    IGNORED="$(git -C "$ROOT" check-ignore -- "$INDEX" "$CSS" "$JS" 2>/dev/null || true)"
    if [ -n "$IGNORED" ]; then
        fail "these UI files are gitignored, so they exist only in this working tree:
$(printf '%s\n' "$IGNORED" | sed 's/^/    /')
    A build from a clean checkout would carry no UI at all, and nothing in Gradle would say so."
    fi
fi

NODE_BIN="$(command -v node 2>/dev/null || true)"
if [ -n "$NODE_BIN" ]; then
    if NODE_OUT="$("$NODE_BIN" --check "$JS" 2>&1)"; then
        SYNTAX="parsed by $("$NODE_BIN" --version 2>/dev/null || echo node)"
    else
        fail "app.js does not parse — this is the failure that used to leave a page whose buttons did nothing:
$(printf '%s\n' "$NODE_OUT" | sed 's/^/    /')"
    fi
else
    {
        echo "!! WARNING: node is not on this host, so app.js WAS NOT SYNTAX-CHECKED."
        echo "!!"
        echo "!! The rest of this gate ran; the one check that catches a stray token in the"
        echo "!! page's <script> did not, and a page with a syntax error renders and looks"
        echo "!! usable while every button in it is dead. Install node and re-run to close it."
        echo "!!"
        echo "!! Skipping this whole gate instead (EO1_UPDATE_WEBUI_OPTIONAL=1 in"
        echo "!! publish-update.sh, EO1_SKIP_WEBUI_CHECK=1 in deploy-release.sh) does not"
        echo "!! run the syntax check — it removes the only check that has ever caught this."
    } >&2
fi

# ---------------------------------------------------------------------------
# 2. index.html: the shell's own contract
# ---------------------------------------------------------------------------
# Quotes and newlines are folded away before the match, so the checks below read the markup's
# meaning rather than the author's formatting — an attribute that moves onto its own line is still
# the same attribute, and a single-quoted href is still an href.
HTML_FLAT="$(tr '\n' ' ' < "$INDEX" | tr -d "\"'")"

if ! printf '%s' "$HTML_FLAT" | grep -Eq '<meta[[:space:]]+name[[:space:]]*=[[:space:]]*viewport'; then
    fail "index.html has no <meta name=viewport>. Without it a phone lays the page out at desktop width and the tables can only be read by pinching — the state docs/WEBSERVER.md recorded as current fact until this file existed."
fi

LINKS="$(printf '%s' "$HTML_FLAT" | grep -Eo '<link[^>]*>' \
    | grep -Ei 'rel[[:space:]]*=[[:space:]]*stylesheet' \
    | grep -Eo '[[:space:]]href[[:space:]]*=[^[:space:]>]+' | sed 's/.*=//' | sort -u || true)"
SCRIPTS="$(printf '%s' "$HTML_FLAT" | grep -Eo '<script[^>]*>' \
    | grep -Eo '[[:space:]]src[[:space:]]*=[^[:space:]>]+' | sed 's/.*=//' | sort -u || true)"

# Exactly these two, because they are the only two paths WebAssets.assetPathFor will serve: a third
# stylesheet or script is a request that answers the HTML shell as CSS, and a renamed one is a shell
# with no styling and no behaviour — which still looks like a page.
if [ "$(printf '%s' "$LINKS" | grep -c . || true)" != "1" ] || [ "$LINKS" != "/app.css" ]; then
    fail "index.html must link exactly one stylesheet, /app.css (WebAssets serves no other asset path). Found:
$(printf '    %s\n' "$LINKS")"
fi
if [ "$(printf '%s' "$SCRIPTS" | grep -c . || true)" != "1" ] || [ "$SCRIPTS" != "/app.js" ]; then
    fail "index.html must load exactly one script, /app.js (WebAssets serves no other asset path, and a page that loads nothing is a wall of inert buttons). Found:
$(printf '    %s\n' "$SCRIPTS")"
fi

# ---------------------------------------------------------------------------
# 3. app.js: no markup sink, no tabs
# ---------------------------------------------------------------------------
# Comments are dropped lexically, with quote state tracked so a "//" inside a string is not read as
# the start of a comment. The rule being enforced is about executable code; prose about the rule is
# allowed to name it, or the check would punish the next person who documents why it exists.
JS_CODE="$(awk '
    {
        line = $0
        out = ""
        i = 1
        n = length(line)
        while (i <= n) {
            c = substr(line, i, 1)
            if (inblock) {
                if (c == "*" && substr(line, i + 1, 1) == "/") { inblock = 0; i += 2; continue }
                i++; continue
            }
            if (quote != "") {
                if (c == "\\") { i += 2; continue }
                if (c == quote) quote = ""
                i++; continue
            }
            if (c == "\"" || c == "\047" || c == "`") { quote = c; i++; continue }
            if (c == "/" && substr(line, i + 1, 1) == "*") { inblock = 1; i += 2; continue }
            if (c == "/" && substr(line, i + 1, 1) == "/") break
            out = out c
            i++
        }
        print out
    }' "$JS")"

if printf '%s\n' "$JS_CODE" | grep -q 'innerHTML'; then
    # The line numbers come from the comment-stripped text (that is what was searched), the text
    # comes from the file — the stripped version has its string literals removed, and quoting that
    # back at an operator would show them a line their file does not contain.
    JS_HITS="$(printf '%s\n' "$JS_CODE" | grep -n 'innerHTML' | cut -d: -f1)"
    fail "app.js assigns innerHTML in executable code. Nothing server-side escapes anything any more: the escaping rule is that app.js builds nodes with createElement and writes text with textContent, so an assignment that parses a string as markup turns a device name, a file name or a crash line into script on the operator's screen. Offending lines:
$(printf '%s\n' "$JS_HITS" | while read -r ln; do
        [ -n "$ln" ] && sed -n "${ln}p" "$JS" | awk -v n="$ln" '{print "    line " n ": " $0}'
    done)"
fi

if grep -q "$(printf '\t')" "$JS"; then
    fail "app.js contains tab characters. Every other line in it is indented with 4 spaces, and a raw tab renders at whatever tab stop the reader has — it is a paste artifact, and it is also bytes the frame ships to every client that loads the page."
fi

# ---------------------------------------------------------------------------
# 4. The built APK: did the UI actually ship, and did it ship whole?
# ---------------------------------------------------------------------------
APK_CHECKED=0
if [ -n "$APK" ]; then
    if ! command -v unzip >/dev/null 2>&1; then
        echo "ERROR: unzip is required to inspect $APK" >&2
        exit 2
    fi
    NAMES="$(unzip -Z1 "$APK" 2>/dev/null || true)"
    if [ -z "$NAMES" ]; then
        echo "ERROR: could not list $APK — is it a real APK?" >&2
        exit 2
    fi
    APK_CHECKED=1

    for name in web/index.html web/app.css web/app.js; do
        entry="assets/$name"
        if ! printf '%s\n' "$NAMES" | grep -qxF "$entry"; then
            fail "$entry is not in $(basename "$APK"). WebAssets opens exactly these asset paths, so the frame would serve no page at all — this is the shrinkResources=true case, or a file that was never added to the tree the build ran from.
    Re-read it yourself: unzip -Z1 '$APK' | grep '^assets/'"
            continue
        fi
        SIZE="$( { unzip -p "$APK" "$entry" 2>/dev/null || true; } | wc -c | tr -d '[:space:]')"
        if [ "${SIZE:-0}" -eq 0 ]; then
            fail "$entry is 0 bytes inside $(basename "$APK"). WebAssets.load() throws \"asset $entry is empty\" on exactly that, and WebServer answers the operator with a plain-text refusal — so the frame's whole control plane would be one sentence saying 'empty'. Catch it here, not behind glass."
        fi
    done

    # A leftover page from the server-rendered era, or a UI file that landed outside web/: either
    # one is a half-finished migration, and the second is invisible until someone requests it.
    STRAY_HTML="$(printf '%s\n' "$NAMES" | grep -E '^res/raw/.*\.html?$' || true)"
    if [ -n "$STRAY_HTML" ]; then
        fail "the APK still carries HTML under res/raw:
$(printf '%s\n' "$STRAY_HTML" | sed 's/^/    /')
    There is one UI and it is assets/web/. A res/raw page is what the server-rendered era used, it is inside the resource shrinker's reach (unlike assets/), and two pages means two things to keep in sync."
    fi

    STRAY_UI="$(printf '%s\n' "$NAMES" | grep -E '^assets/(web/)?(index\.html|app\.css|app\.js)$' | grep -v '^assets/web/' || true)"
    if [ -n "$STRAY_UI" ]; then
        fail "the APK carries UI files outside assets/web/:
$(printf '%s\n' "$STRAY_UI" | sed 's/^/    /')
    WebAssets prefixes every asset path with \"web/\", so these are dead weight and the copy the frame serves is elsewhere."
    fi

    # Anything else the build dropped into the UI directory: a fourth zero-byte file reads as a
    # missing one, and nothing else in the app would say which.
    for entry in $(printf '%s\n' "$NAMES" | grep -E '^assets/web/[^/]+$' || true); do
        case "$entry" in
            web/index.html|web/app.css|web/app.js|assets/web/index.html|assets/web/app.css|assets/web/app.js) continue ;;
        esac
        SIZE="$( { unzip -p "$APK" "$entry" 2>/dev/null || true; } | wc -c | tr -d '[:space:]')"
        if [ "${SIZE:-0}" -eq 0 ]; then
            fail "$entry is in the APK with 0 bytes. WebAssets does not serve it, so it is either a file the build should not have carried or the remains of one — either way it is a zero-length asset in the directory the control plane reads."
        fi
    done
fi

# ---------------------------------------------------------------------------
# Verdict
# ---------------------------------------------------------------------------
echo "checked the web UI in $(basename "$WEB_DIR"): app.js syntax = $SYNTAX; shell contract = viewport + /app.css + /app.js; no innerHTML, no tabs; not gitignored"
if [ "$APK_CHECKED" -eq 1 ]; then
    echo "checked $(basename "$APK"): assets/web/{index.html,app.css,app.js} present and non-empty, no stray page"
else
    echo "no APK given — the package half (assets really shipped, none of them empty) was not run; publish-update.sh and deploy-release.sh pass the built APK"
fi

if [ -n "$PROBLEM" ]; then
    echo >&2
    echo "FAIL: this web UI would not work:$PROBLEM" >&2
    echo >&2
    echo "Nothing was published or installed by this script. To re-run just this check:" >&2
    echo "  ./check-web-ui.sh${APK:+ '$APK'}" >&2
    echo "The gates that call it step past it only on purpose: EO1_UPDATE_WEBUI_OPTIONAL=1" >&2
    echo "(publish-update.sh) or EO1_SKIP_WEBUI_CHECK=1 (deploy-release.sh)." >&2
    exit 1
fi

echo "ok: the page parses, asks for only what the server can serve, builds its DOM without markup, and — for a given APK — shipped whole"
exit 0
