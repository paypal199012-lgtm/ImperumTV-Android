# ImperumTV für Android und Fire TV

WebView-Oberfläche (`app.js`, `style.css`) mit Kotlin-Kern (Player, Aufnahmen, Updates).

## Regeln für Agenten

- Nur prüfen und Fehler melden. Keine Commits, keine neuen Zweige, nichts zusammenführen.
- Niemals nach `main` schreiben: Jeder Push dort veröffentlicht sofort eine neue APK an alle Kunden.
- Keine Workflows starten.
- Keine Zugangsdaten, Schlüssel oder persönlichen Daten in Kommentare schreiben.

## Code Review Rules

- Antworte auf Deutsch, kurz und verständlich.
- Melde nur echte Fehler: Abstürze, Hänger, Datenverlust, Speicherlecks, Sicherheitslücken, Rückschritte.
- Nenne immer Datei, Zeile und wie der Fehler ausgelöst wird.
- Die App läuft auch auf alten, schwachen Fire TV Sticks mit alter WebView. Achte auf Tempo und Verträglichkeit.
- Keine Vorschläge zu Stil, Umbenennungen oder Umbauten.
