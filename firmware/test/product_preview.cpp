// Render shareable product screenshots with the real H569 drawing code.
// All input fields and the junction illustration below are synthetic.
#include "UiRenderer.h"
#include "VisualAsset.h"
#include <TFT_eSPI.h>
#include <filesystem>

using namespace moto;

static VisualBitmap exampleJunction() {
  VisualBitmap card;
  card.type = ASSET_LARGE_GUIDANCE;
  card.session = 1;
  card.id = 1;
  card.width = 206;
  card.height = 170;
  card.indexed = true;
  card.palette[0] = 0x2105;
  card.palette[1] = 0x7bef;
  card.palette[2] = 0xf7bf;
  card.palette[3] = 0x57e0;
  TFT_eSPI map;
  map.fillScreen(0);
  map.drawWideLine(104, 173, 86, 77, 66, 1, 0);
  map.drawWideLine(86, 77, 86, -4, 66, 1, 0);
  map.drawWideLine(86, 77, 164, 57, 54, 1, 0);
  map.drawWideLine(164, 57, 214, 25, 54, 1, 0);
  for (int y = 3; y < 68; y += 14) map.drawFastVLine(85, y, 7, 2);
  map.drawWideLine(104, 171, 96, 112, 15, 3, 1);
  map.drawWideLine(96, 112, 95, 87, 15, 3, 1);
  map.drawWideLine(95, 87, 115, 72, 15, 3, 1);
  map.drawWideLine(115, 72, 167, 56, 15, 3, 1);
  map.fillTriangle(159, 43, 170, 69, 189, 48, 3);
  card.bytes.assign((card.width * card.height + 3) / 4, 0);
  for (int y = 0; y < card.height; ++y) {
    for (int x = 0; x < card.width; ++x) {
      const int index = y * card.width + x;
      card.bytes[index / 4] |= map.readPixel(x, y) << (6 - 2 * (index % 4));
    }
  }
  return card;
}

int main(int argc, char** argv) {
  if (argc != 2) return 2;
  const std::filesystem::path output(argv[1]);
  std::filesystem::create_directories(output);
  UnifiedState s;
  s.session = "synthetic-preview";
  s.seq = 1;
  s.context = Context::NAV;
  s.structured = true;
  s.nav.turn = "right";
  s.nav.road = "示例大道";
  s.nav.next = 240;
  s.nav.remain = 4200;
  s.nav.time = 540;
  s.lanes = {{0,255,255}, {0,255,255}, {4,3,255}, {3,3,255}};
  s.lights = {{"unknown", "red", 28, 0}};
  UiMachine ui;
  ui.bootFinished();
  if (!ui.accept(s, 1000)) return 1;
  beginDisplay();
  renderDisplay(ui, 1000, true, false);
  host::save((output / "h569-navigation.ppm").string());
  auto card = exampleJunction();
  setVisualCard(&card);
  renderDisplay(ui, 1000, true, false);
  host::save((output / "h569-junction-card.ppm").string());
  setVisualCard(nullptr);
}
