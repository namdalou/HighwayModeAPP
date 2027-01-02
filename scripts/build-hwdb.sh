#!/usr/bin/env bash
# PC で全国データを作る（osmium-tool・JDK 17・Python 3 が必要）
#   macOS:  brew install osmium-tool
#   Ubuntu: sudo apt install osmium-tool
# 使い方: scripts/build-hwdb.sh [出力ファイル]
set -euo pipefail
cd "$(dirname "$0")/.."
OUT=${1:-app/src/main/assets/hwdb/japan-highways.hwdb}
WORK=build/hwdb-work
mkdir -p "$WORK" "$(dirname "$OUT")"
if [ ! -f "$WORK/japan.osm.pbf" ]; then
  # 途中で切れたら続きから取り直し、遅すぎる・つながらないときは予備の配布元に切り替える
  python3 scripts/download_osm.py --out "$WORK/japan.osm.pbf" \
    https://download.geofabrik.de/asia/japan-latest.osm.pbf \
    https://download.openstreetmap.fr/extracts/asia/japan-latest.osm.pbf
fi
osmium tags-filter "$WORK/japan.osm.pbf" \
  w/highway=motorway,motorway_link,trunk,trunk_link \
  w/toll=yes w/motorroad=yes \
  nwr/highway=services,rest_area \
  n/highway=motorway_junction,speed_camera n/barrier=toll_booth \
  nwr/amenity=fuel,charging_station,restaurant,fast_food,food_court,cafe,toilets,shower,atm,bank,information \
  nwr/shop nwr/tourism=information,hotel,motel,guest_house nwr/leisure=dog_park \
  -o "$WORK/filtered.osm.pbf" --overwrite
osmium add-locations-to-ways "$WORK/filtered.osm.pbf" -o "$WORK/located.osm.gz" -f osm.gz,locations_on_ways=true --overwrite
# オービスがどの道路（一般道も）の上にあるかと、向きの情報（一般道のオービスを、横の高速道路に付けないため）
osmium tags-filter "$WORK/japan.osm.pbf" n/highway=speed_camera r/type=enforcement -o "$WORK/cams.osm.pbf" --overwrite
osmium getparents "$WORK/japan.osm.pbf" -I "$WORK/cams.osm.pbf" --add-self -o "$WORK/cameras.osm.gz" -f osm.gz --overwrite
case "$OUT" in /*) ;; *) OUT="$PWD/$OUT" ;; esac
./gradlew -q :datatool:installDist
datatool/build/install/datatool/bin/datatool osm --in "$WORK/located.osm.gz" --out "$OUT" \
  --orbis data/orbis.csv --orbis-osm data/orbis-osm.csv --camera-refs "$WORK/cameras.osm.gz"
echo "作成しました: $OUT"
