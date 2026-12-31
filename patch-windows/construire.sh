#!/usr/bin/env bash
# Compile Patch pour Windows dans build/ : les protocoles et le pont viennent tels
# quels de l'app Android, les classes propres au bureau de src/.
set -euo pipefail
cd "$(dirname "$0")"
A=../patch-app/app/src/main
OUT=build
rm -rf "$OUT"; mkdir -p "$OUT/lib" "$OUT/classes" "$OUT/app"
curl -sfL -o "$OUT/lib/json.jar"  https://repo1.maven.org/maven2/org/json/json/20240303/json-20240303.jar
curl -sfL -o "$OUT/lib/kxml2.jar" https://repo1.maven.org/maven2/net/sf/kxml/kxml2/2.3.0/kxml2-2.3.0.jar
PARTAGES="ArtNet Sacn Scanner Emetteur Rdm Rdmnet EtcAcn Broker Llrp Mdns NdiFlux SpeedHq PageWeb Eos Biblio Gdtf Mvr Regie"
SRC=$(find src -name '*.java')
for c in $PARTAGES; do SRC="$SRC $A/java/fr/regie/patch/$c.java"; done
CP="$OUT/lib/json.jar:$OUT/lib/kxml2.jar"
[ "${OS:-}" = "Windows_NT" ] && CP="$OUT/lib/json.jar;$OUT/lib/kxml2.jar"
javac -encoding UTF-8 --release 17 -nowarn -cp "$CP" -d "$OUT/classes" $SRC
printf 'Main-Class: fr.regie.patch.Bureau\nClass-Path: json.jar kxml2.jar\n' > "$OUT/manifest.txt"
jar cfm "$OUT/app/patch.jar" "$OUT/manifest.txt" -C "$OUT/classes" .
cp "$OUT"/lib/*.jar "$OUT/app/"
cp -r "$A/assets/www" "$OUT/app/www"
cp www/* "$OUT/app/www/"
# Numéro lu par Q visualiser pour proposer la mise à jour (0 = fabriqué à la main)
printf '{"version":%s,"date":"%s"}\n' "${PATCH_VERSION:-0}" "$(date -u +%Y-%m-%dT%H:%M:%SZ)" > "$OUT/app/version.json"
echo "build/app prêt"
