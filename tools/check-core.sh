#!/usr/bin/env bash
set -euo pipefail
task_root="$(cd "$(dirname "$0")/.." && pwd)"
task_tmp="$(mktemp -d)"
trap 'rm -rf "$task_tmp"' EXIT
task_cxx="${CXX:-c++}"
task_json="$task_root/firmware/.pio/libdeps/tdisplay/ArduinoJson/src"
if [[ ! -f "$task_json/ArduinoJson.h" ]]; then
  echo 'Run: pio pkg install -d firmware -e tdisplay (from project root)'
  exit 1
fi
"$task_cxx" -std=c++17 -Wall -Wextra -I "$task_root/firmware/include" \
  "$task_root/firmware/test/core_test.cpp" -o "$task_tmp/core-test"
"$task_tmp/core-test"
"$task_cxx" -std=c++17 -Wall -Wextra -I "$task_root/firmware/include" \
  "$task_root/firmware/test/combo_test.cpp" -o "$task_tmp/combo-test"
"$task_tmp/combo-test"
"$task_cxx" -std=c++17 -Wall -Wextra -I "$task_root/firmware/include" \
  "$task_root/firmware/test/layout_test.cpp" -o "$task_tmp/layout-test"
"$task_tmp/layout-test"
"$task_cxx" -std=c++17 -Wall -Wextra -I "$task_root/firmware/include" \
  "$task_root/firmware/test/combo_layout_test.cpp" -o "$task_tmp/combo-layout-test"
"$task_tmp/combo-layout-test"
"$task_cxx" -std=c++17 -Wall -Wextra -I "$task_root/firmware/include" -I "$task_json" \
  "$task_root/firmware/src/SnapshotParser.cpp" "$task_root/firmware/test/parser_test.cpp" -o "$task_tmp/parser-test"
"$task_tmp/parser-test" "$task_root/protocol/fixtures/scenarios.ndjson"
if [[ $# -gt 0 ]]; then "$task_tmp/parser-test" "$1"; fi

"$task_cxx" -std=c++17 -Wall -Wextra -I "$task_root/firmware/include" \
  "$task_root/firmware/test/visual_helpers_test.cpp" -o "$task_tmp/visual-test"
"$task_tmp/visual-test"
task_lib="$task_root/firmware/.pio/libdeps/tdisplay"
"${CC:-cc}" -I "$task_lib/U8g2_for_TFT_eSPI/src" -c "$task_lib/U8g2_for_TFT_eSPI/src/u8g2_fonts.c" -o "$task_tmp/fonts.o"
"$task_cxx" -std=c++17 -Wall -Wextra -include "$task_root/firmware/include/TftSetup.h" \
  -I "$task_root/firmware/test/host" -I "$task_root/firmware/include" -I "$task_lib/TFT_eSPI" -I "$task_lib/U8g2_for_TFT_eSPI/src" \
  "$task_root/firmware/src/UiRenderer.cpp" "$task_root/firmware/test/renderer_test.cpp" \
  "$task_lib/U8g2_for_TFT_eSPI/src/U8g2_for_TFT_eSPI.cpp" "$task_tmp/fonts.o" -o "$task_tmp/renderer-test"
"$task_tmp/renderer-test"

# AIOT-P1: optional source namespace, actual product renderer, and legacy NAV compatibility.
"$task_cxx" -std=c++17 -Wall -Wextra -DMOTO_E1=1 \
  -I "$task_root/firmware/include" -I "$task_json" \
  "$task_root/firmware/src/SnapshotParser.cpp" "$task_root/firmware/test/structured_parser_test.cpp" \
  -o "$task_tmp/structured-parser-test"
"$task_tmp/structured-parser-test"
"$task_cxx" -std=c++17 -Wall -Wextra -DMOTO_BITMAP=1 -DMOTO_E1=1 \
  -include "$task_root/firmware/include/TftSetup.h" \
  -I "$task_root/firmware/test/host" -I "$task_root/firmware/include" \
  -I "$task_lib/TFT_eSPI" -I "$task_lib/U8g2_for_TFT_eSPI/src" \
  "$task_root/firmware/test/structured_renderer_test.cpp" \
  "$task_lib/U8g2_for_TFT_eSPI/src/U8g2_for_TFT_eSPI.cpp" "$task_tmp/fonts.o" \
  -o "$task_tmp/structured-renderer-test"
"$task_tmp/structured-renderer-test"
