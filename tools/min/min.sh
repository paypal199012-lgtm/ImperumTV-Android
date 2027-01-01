#!/bin/sh
# app.js klein packen: min.sh <ein> <aus>. Gleiche Eingabe = gleiche Ausgabe (fester Packer, fester Aufruf).
# Kein „compress“: Der Ablauf des Programms bleibt unverändert. Funktionsnamen bleiben (Bildschirm-Namen und Fehlerberichte brauchen sie).
# Kurze Zeilen (max_line_len), damit Fehlerberichte eine brauchbare Stelle nennen. Mit drittem Wort entsteht die Landkarte dazu.
set -e
D=$(cd "$(dirname "$0")" && pwd)
[ -d "$D/node_modules/terser" ] || (cd "$D" && npm ci --ignore-scripts --no-audit --no-fund >/dev/null)
if [ -n "$3" ]; then set -- "$1" "$2" --source-map "url=none"; else set -- "$1" "$2"; fi
IN=$1; OUT=$2; shift 2
"$D/node_modules/.bin/terser" "$IN" --mangle --keep-fnames --ecma 5 --format max_line_len=500,comments=false -o "$OUT" "$@"
node --check "$OUT"
