#!/usr/bin/env bash
# check-site.sh BASE_URL : fails on any broken page, link, redirect, HTTPS or Google Play link problem.
set -uo pipefail
BASE=${1%/}; ok=1; PLAY="https://play.google.com/store/apps/details?id=com.zoomify.camera"
check() { code=$(curl -sS -o /dev/null -w '%{http_code}' "$BASE$1"); echo "$code $1"; [ "$code" = "$2" ] || { echo "  expected $2"; ok=0; }; }
# follows PATH through at most 5 redirects; it must end with HTTP 200 on this same site (no loops, no off-site hop).
follow() {
  r=$(curl -sS -L --max-redirs 5 -o /dev/null -w '%{http_code} %{num_redirects} %{url_effective}' "$BASE$1")
  read -r fc fn fu <<<"$r"; echo "$1 -> $fn redirects -> $fc $fu"
  [ "$fc" = 200 ] && [[ "$fu" == "$BASE"/* || "$fu" == "$BASE" ]] || { echo "  expected a final 200 on $BASE"; ok=0; }
}
check / 200; check /help 200; check /privacy 200; check /contact 200; check /beta 200; check /assets/pages.css 200
check /robots.txt 200; check /sitemap.xml 200; check /this-page-does-not-exist 404
# Old .html addresses must still work (Cloudflare 308-redirects them to the pretty URL).
follow /help.html; follow /privacy.html; follow /contact.html; follow /beta.html
for path in /download /Zoomify.apk /release-notes; do
  loc=$(curl -sS -o /dev/null -w '%{redirect_url}' "$BASE$path"); echo "$path -> $loc"
  [ "$loc" = "$PLAY" ] || { echo "  expected $PLAY"; ok=0; }
done
case "$BASE" in https://*)
  http="http://${BASE#https://}"
  code=$(curl -sS -o /dev/null -w '%{http_code} %{redirect_url}' "$http/"); echo "HTTP -> $code"
  [[ "$code" == 30[178]\ https://* ]] || { echo "  plain HTTP is not redirected to HTTPS"; ok=0; } ;;
esac
# Fetch bodies into variables first: piping curl into "grep -q" can kill curl with SIGPIPE (curl error 23).
HOME_HTML=$(curl -sS -L "$BASE/") || { echo "could not fetch home page"; ok=0; }
HELP_HTML=$(curl -sS -L "$BASE/help") || { echo "could not fetch help page"; ok=0; }
BETA_HTML=$(curl -sS -L "$BASE/beta") || { echo "could not fetch beta page"; ok=0; }
for html in "$HOME_HTML" "$HELP_HTML" "$BETA_HTML"; do
  grep -F "href=\"$PLAY\"" >/dev/null <<<"$html" || { echo "a page has no Google Play link"; ok=0; }
done
grep -E 'href="/(download|Zoomify\.apk)"|releases/(latest|download)' >/dev/null <<<"$HOME_HTML$HELP_HTML$BETA_HTML" && { echo "site still links to an APK"; ok=0; }
grep -F 'android-latest' >/dev/null <<<"$HOME_HTML$HELP_HTML" && { echo "site still mentions android-latest"; ok=0; }
# Internal links: follow redirects (301/302/307/308) and require a successful final response.
for page in / /help /privacy /contact /beta /404.html; do
  body=$(curl -sS -L "$BASE$page")
  for href in $(grep -oE 'href="/[^"#]*' <<<"$body" | sed 's/href="//' | sort -u); do
    r=$(curl -sS -L --max-redirs 8 -r 0-1023 -o /dev/null -w '%{http_code} %{num_redirects}' "$BASE$href")
    read -r c n <<<"$r"; [[ "$c" =~ ^(200|206)$ ]] || { echo "BROKEN $page -> $href (final $c after $n redirects)"; ok=0; }
  done
done
for href in $(curl -sS -L "$BASE/" "$BASE/help" "$BASE/privacy" "$BASE/contact" "$BASE/beta" | grep -oE 'href="https://[^"]+' | sed 's/href="//' | sort -u); do
  c=$(curl -sS -L -o /dev/null -w '%{http_code}' -A "Mozilla/5.0" "$href"); echo "$c $href"
  [[ "$c" =~ ^(200|403|429)$ ]] || { echo "BROKEN external $href ($c)"; ok=0; }
done
[ $ok = 1 ] && echo "SITE CHECK PASSED: $BASE" || { echo "SITE CHECK FAILED: $BASE"; exit 1; }
