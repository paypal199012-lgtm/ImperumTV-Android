#!/bin/sh
# Ordnet die flachen Dateien aus dem Repository in die Android-Projektstruktur ein.
# Wird automatisch von GitHub Actions ausgeführt.
set -e
OUT=build-project
rm -rf "$OUT"
mkdir -p "$OUT/app/src/main/java/tv/imperum/app" \
         "$OUT/app/src/main/res/drawable" \
         "$OUT/app/src/main/res/drawable-mdpi" \
         "$OUT/app/src/main/res/drawable-hdpi" \
         "$OUT/app/src/main/res/drawable-xhdpi" \
         "$OUT/app/src/main/res/drawable-xxhdpi" \
         "$OUT/app/src/main/res/drawable-xxxhdpi" \
         "$OUT/app/src/main/assets/www/css" \
         "$OUT/app/src/main/assets/www/js" \
         "$OUT/app/src/main/assets/www/img"

cp settings.gradle.kts build.gradle.kts gradle.properties imperum.keystore "$OUT/"
cp app.build.gradle.kts "$OUT/app/build.gradle.kts"
cp AndroidManifest.xml "$OUT/app/src/main/AndroidManifest.xml"
cp MainActivity.kt "$OUT/app/src/main/java/tv/imperum/app/MainActivity.kt"
cp Recorder.kt "$OUT/app/src/main/java/tv/imperum/app/Recorder.kt"
cp ChatPush.kt "$OUT/app/src/main/java/tv/imperum/app/ChatPush.kt"
cp ListMapper.kt "$OUT/app/src/main/java/tv/imperum/app/ListMapper.kt"
cp LevelCore.kt "$OUT/app/src/main/java/tv/imperum/app/LevelCore.kt"
cp LevelSound.kt "$OUT/app/src/main/java/tv/imperum/app/LevelSound.kt"
cp MultiView.kt "$OUT/app/src/main/java/tv/imperum/app/MultiView.kt"
cp SyncTap.kt "$OUT/app/src/main/java/tv/imperum/app/SyncTap.kt"
cp TvCast.kt "$OUT/app/src/main/java/tv/imperum/app/TvCast.kt"
cp LiveUpdate.kt "$OUT/app/src/main/java/tv/imperum/app/LiveUpdate.kt"
# Bilder in der richtigen Auflösung, damit sie auf dem Fernseher scharf und mittig sind
# (Fire TV nimmt je nach Modell eine andere Größe, deshalb liegt das Logo in allen Ordnern)
RES="$OUT/app/src/main/res"
# Freigabe-Ordner für Updates aus der App
mkdir -p "$RES/xml"
cat > "$RES/xml/update_paths.xml" <<'XML'
<?xml version="1.0" encoding="utf-8"?>
<paths>
    <cache-path name="updates" path="updates/" />
    <external-cache-path name="updates_ext" path="updates/" />
</paths>
XML
# Fire TV / Android TV: Banner in Standard-Größe (320x180 dp) je Dichte, App-Symbol als mipmap.
# Manche Fire-TV-Versionen zeigen bei selbst installierten Apps sonst nur ein graues Bild.
# Vorgabe für Fernseher: 320x180 Pixel bei xhdpi (= 160x90 dp). Alle Dichten haben dieselbe dp-Größe –
# vorher war das Banner je nach Ordner 2- bis 4-mal zu groß, Fire TV zeigte dann einen vergrößerten Ausschnitt.
for d in mdpi hdpi xhdpi xxhdpi xxxhdpi; do cp "icons/banner-$d.png" "$RES/drawable-$d/banner.png"; done
for d in mdpi hdpi xhdpi xxhdpi xxxhdpi; do
  mkdir -p "$RES/mipmap-$d"
  cp "icons/icon-$d.png" "$RES/mipmap-$d/ic_launcher.png"
  cp "icons/icon-$d.png" "$RES/drawable-$d/ic_launcher.png"
done
cp icons/icon-mdpi.png "$RES/drawable/ic_launcher.png"

cp index.html "$OUT/app/src/main/assets/www/index.html"
cp style.css "$OUT/app/src/main/assets/www/css/style.css"
cp app.js qrcode.js "$OUT/app/src/main/assets/www/js/"
cp logo.png "$OUT/app/src/main/assets/www/img/icon.png"
cp logo-frei.png "$OUT/app/src/main/assets/www/img/logo-frei.png"

# FFmpeg-Ton-Decoder (MP2 vieler TV-Sender, Dolby, DTS …) – nur eintragen, wenn es die passende Version gibt,
# damit der Build sonst trotzdem klappt
MEDIA3=1.8.0
BASE=https://repo1.maven.org/maven2/org/jellyfin/media3/media3-ffmpeg-decoder
FFV=$(curl -fsSL --max-time 20 "$BASE/maven-metadata.xml" 2>/dev/null | grep -o "<version>$MEDIA3+[0-9]*</version>" | sed 's/<[^>]*>//g' | sort -t+ -k2 -n | tail -1 || true)
if [ -n "$FFV" ] && curl -fsI --max-time 20 "$BASE/$FFV/media3-ffmpeg-decoder-$FFV.pom" >/dev/null 2>&1; then
    sed -i "s|// FFMPEG_DECODER.*|implementation(\"org.jellyfin.media3:media3-ffmpeg-decoder:$FFV\")|" "$OUT/app/build.gradle.kts"
    echo "FFmpeg-Ton-Decoder $FFV eingebunden"
else
    echo "Kein passender FFmpeg-Ton-Decoder für Media3 $MEDIA3 gefunden – Build ohne FFmpeg"
fi

JAVA_DIR="$OUT/app/src/main/java/tv/imperum/app"

# VLC (libVLC) als zweiter Player für Live TV – neueste stabile 3.x-Version von Maven Central.
# Nicht zu finden (oder VLC=0): Ersatzdatei, die App baut trotzdem (dann ohne VLC-Auswahl).
VLCBASE=https://repo1.maven.org/maven2/org/videolan/android/libvlc-all
VLCV=""
if [ "${VLC:-1}" != "0" ]; then
    VERS=$(curl -fsSL --max-time 20 "$VLCBASE/maven-metadata.xml" 2>/dev/null | grep -o "<version>3\.[0-9]*\.[0-9]*</version>" | sed 's/<[^>]*>//g' | sort -t. -k1,1n -k2,2n -k3,3n || true)
    echo "libVLC-Versionen: $(echo $VERS | tr '\n' ' ')"
    # 3.6.x bevorzugt (lange erprobt), sonst die neueste 3.x
    VLCV=$(echo "$VERS" | grep '^3\.6\.' | tail -1)
    [ -z "$VLCV" ] && VLCV=$(echo "$VERS" | tail -1)
fi
if [ -n "$VLCV" ] && curl -fsSL --max-time 20 "$VLCBASE/$VLCV/libvlc-all-$VLCV.pom" -o /tmp/libvlc.pom 2>/dev/null; then
    KV=$(grep -A2 "<artifactId>kotlin-stdlib" /tmp/libvlc.pom | grep -o "<version>[^<]*" | sed 's/<version>//' | head -1)
    echo "libVLC $VLCV (Kotlin-Bibliothek ${KV:-keine})"
    case "$KV" in
        2.2*|2.3*|2.4*|3.*)
            # Neuere Kotlin-Bibliothek als unser Compiler: die eigene behalten
            sed -i "s|// VLC_PLAYER.*|implementation(\"org.videolan.android:libvlc-all:$VLCV\") { exclude(group = \"org.jetbrains.kotlin\") }|" "$OUT/app/build.gradle.kts" ;;
        *)
            sed -i "s|// VLC_PLAYER.*|implementation(\"org.videolan.android:libvlc-all:$VLCV\")|" "$OUT/app/build.gradle.kts" ;;
    esac
    cp VlcEngine.kt "$JAVA_DIR/VlcEngine.kt"
    echo "VLC $VLCV eingebunden"
else
    cp VlcStub.kt "$JAVA_DIR/VlcEngine.kt"
    echo "Build ohne VLC"
fi

# OpenVPN (eigene .ovpn-Datei, Verbinden/Trennen in der App).
# Die Bibliothek wird aus ihrem Quellcode mitgebaut. Klappt das nicht, baut der Workflow mit OPENVPN=0 ohne OpenVPN.
OVPN_REPO=https://github.com/pia-foss/mobile-android-openvpn-tunnel
OVPN_COMMIT=4235a8412fc2dc9ebff58f008a5f75e0ab38b9cd
if [ "${OPENVPN:-1}" != "0" ] && git clone -q "$OVPN_REPO" "$OUT/openvpn" 2>/dev/null \
   && (cd "$OUT/openvpn" && git checkout -q "$OVPN_COMMIT" && (git submodule update --init --depth 1 -q || git submodule update --init -q)); then
    rm -f "$OUT/openvpn/build.gradle"
    cp openvpn.build.gradle.kts "$OUT/openvpn/build.gradle.kts"
    # Neuere Gradle-Version: Paketname kommt aus build.gradle.kts, nicht mehr aus dem Manifest
    sed -i 's| package="de.blinkt.openvpn"||' "$OUT/openvpn/src/main/AndroidManifest.xml"
    # Die Bibliothek tauscht Einstellungen zwischen App und VPN-Dienst über einen Content Provider aus,
    # meldet ihn aber nicht selbst an (ohne ihn stürzt der VPN-Dienst nach „Konfiguration wird erstellt“ ab).
    # Eigener Name, damit es keinen Konflikt mit anderen Apps gibt, die dieselbe Bibliothek nutzen.
    sed -i 's|com.privateinternetaccess.multipreferences.MultiProvider|tv.imperum.app.ovpnprefs|' \
        "$OUT/openvpn/src/main/java/de/blinkt/openvpn/core/MultiProvider.java"
    sed -i 's|<application>|<application>\n        <provider android:name="de.blinkt.openvpn.core.MultiProvider" android:authorities="tv.imperum.app.ovpnprefs" android:exported="false" />|' \
        "$OUT/openvpn/src/main/AndroidManifest.xml"
    grep -q "tv.imperum.app.ovpnprefs" "$OUT/openvpn/src/main/java/de/blinkt/openvpn/core/MultiProvider.java" \
        && grep -q "core.MultiProvider" "$OUT/openvpn/src/main/AndroidManifest.xml" || { echo "OpenVPN: Provider nicht eingetragen"; exit 1; }
    # Netz-Erkennung robuster: Die Bibliothek wartet sonst endlos auf „kein Netz“ (NONETWORK),
    # wenn Android das aktive Netz nicht meldet (Fire TV / BlueStacks) oder die Prüfung vor der Netz-Abfrage kommt.
    python3 - "$OUT/openvpn/src/main/java/de/blinkt/openvpn/core" <<'EOF' || { echo "OpenVPN: Netz-Patch fehlgeschlagen"; exit 1; }
import sys, os
d = sys.argv[1]
def patch(name, old, new):
    p = os.path.join(d, name)
    s = open(p, encoding="utf-8").read()
    if old not in s:
        raise SystemExit("nicht gefunden in " + name)
    open(p, "w", encoding="utf-8").write(s.replace(old, new, 1))
patch("DeviceStateReceiver.java", "        return conn.getActiveNetworkInfo();",
"""        NetworkInfo active = conn.getActiveNetworkInfo();
        if (active != null && active.getState() == State.CONNECTED)
            return active;
        // Manche Geräte melden kein „aktives“ Netz, obwohl WLAN/LAN verbunden ist: alle Netze durchsehen
        try {
            for (android.net.Network n : conn.getAllNetworks()) {
                NetworkInfo info = conn.getNetworkInfo(n);
                if (info == null || info.getType() == ConnectivityManager.TYPE_VPN) continue;
                if (info.getState() == State.CONNECTED)
                    return info;
            }
        } catch (Exception ignored) {
        }
        return active;""")
# Kommt die Prüfung, bevor die Netz-Abfrage eingerichtet ist: nicht als „kein Netz“ werten
patch("OpenVpnManagementThread.java", """        if (mPauseCallback == null)
            return false;""", """        if (mPauseCallback == null)
            return true;""")
EOF
    echo 'include(":openvpn")' >> "$OUT/settings.gradle.kts"
    sed -i 's|// OPENVPN.*|implementation(project(":openvpn"))|' "$OUT/app/build.gradle.kts"
    cp OVpn.kt "$JAVA_DIR/OVpn.kt"
    sed -i 's|<uses-permission android:name="android.permission.INTERNET" />|<uses-permission android:name="android.permission.INTERNET" />\n    <uses-permission android:name="android.permission.FOREGROUND_SERVICE_SYSTEM_EXEMPTED" />|' "$OUT/app/src/main/AndroidManifest.xml"
    echo "OpenVPN-Bibliothek eingebunden"
else
    cp OVpnStub.kt "$JAVA_DIR/OVpn.kt"
    echo "Build ohne OpenVPN"
fi
cp App.kt "$JAVA_DIR/App.kt"

echo "Projekt liegt in $OUT"
