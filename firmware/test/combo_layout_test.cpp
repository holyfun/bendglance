#include "ComboLayout.h"
#include <cassert>
#include <iostream>
#include <string>
#include <vector>
using namespace moto;
namespace {
// Independent width model for this test only: 16px per non-ASCII code point, 8px per
// ASCII byte. It is deliberately NOT the renderer's font metric; the point is to
// check layout invariants against a second, simple measurement.
int modelWidth(const std::string& s) {
  int w = 0;
  for (const auto& unit : utf8Units(s)) w += (unit.size() == 1 && uint8_t(unit[0]) < 128) ? 8 : 16;
  return w;
}
bool validUtf8(const std::string& s) {
  for (size_t i = 0; i < s.size();) {
    const unsigned char c = uint8_t(s[i]);
    size_t n = c < 0x80 ? 1 : (c >> 5) == 0x6 ? 2 : (c >> 4) == 0xe ? 3 : (c >> 3) == 0x1e ? 4 : 0;
    if (!n || i + n > s.size()) return false;
    for (size_t k = 1; k < n; ++k) if ((uint8_t(s[i + k]) & 0xc0) != 0x80) return false;
    i += n;
  }
  return true;
}
bool endsWithEllipsis(const std::string& s) { return s.size() > 3 && s.substr(s.size() - 3) == "..."; }
// Properties every layout must satisfy. These catch the reported defect (a line wider
// than the band it was fitted to) without reusing the implementation as an oracle.
void checkInvariants(const std::string& input, const std::vector<std::string>& lines,
                     const std::vector<int>& widths) {
  assert(!lines.empty());
  assert(lines.size() <= widths.size());
  std::string joined;
  bool ellipsised = false;
  for (size_t i = 0; i < lines.size(); ++i) {
    assert(!lines[i].empty());
    assert(modelWidth(lines[i]) <= widths[i]);  // The actual regression: 159 into 151.
    assert(validUtf8(lines[i]));                // No half code point, no broken glyph source.
    std::string part = lines[i];
    if (i + 1 == lines.size() && endsWithEllipsis(part)) {
      part.erase(part.size() - 3);
      ellipsised = true;
    }
    joined += part;
  }
  assert(input.compare(0, joined.size(), joined) == 0);  // Consumed text is a prefix.
  if (!ellipsised) assert(joined == input);              // Nothing dropped silently.
  // Truncation must be necessary: one more code point could not have fitted.
  if (ellipsised) {
    const auto units = utf8Units(input);
    const size_t consumed = utf8Units(joined).size();
    assert(consumed < units.size());
    assert(modelWidth(joined + units[consumed] + "...") > widths[lines.size() - 1]);
  }
}
}
int main() {
  const std::vector<int> two = {97, 151};  // roadFirst / roadSecond source widths
  const std::vector<int> one = {151};      // roadSingle source width

  // Pure CJK: 12 glyphs are split 6+6, never 9+3.
  {
    const std::string text = "重庆市渝北区金开大道西段";
    auto lines = layoutUtf8Lines(text, two.data(), two.size(), modelWidth);
    assert(lines.size() == 2);
    assert(lines[0] == "重庆市渝北区" && lines[1] == "金开大道西段");
    checkInvariants(text, lines, two);
  }
  // Short labels stay on one line.
  for (const char* text : {"黄杨路", "嵩山南路", "沙坪坝站西路", "金开大道西段", "学府大道", "北路"}) {
    auto lines = layoutUtf8Lines(text, two.data(), two.size(), modelWidth);
    assert(lines.size() == 1 && lines[0] == text);
    checkInvariants(text, lines, two);
  }
  // The two reproductions from the review: a mixed ASCII/CJK label used to be cut by
  // a width the layout never checked (159px and 191px into a 151px band).
  for (const char* text : {"G5011沪渝高速重庆市渝北区金开大道西段",
                           "G5011S010101重庆市渝北区金开大道西段"}) {
    auto lines = layoutUtf8Lines(text, two.data(), two.size(), modelWidth);
    checkInvariants(text, lines, two);
    assert(lines.size() == 2);
    assert(endsWithEllipsis(lines.back()));
  }
  // ASCII only: the same band holds more of these.
  {
    const std::string text = "G5011S010101ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    auto lines = layoutUtf8Lines(text, two.data(), two.size(), modelWidth);
    checkInvariants(text, lines, two);
    assert(lines.size() == 2);
  }
  // Four-byte code points must never be split across lines or inside a line.
  {
    std::string text;
    for (int i = 0; i < 40; ++i) text += "\xF0\x9F\x98\x80";  // U+1F600
    auto lines = layoutUtf8Lines(text, two.data(), two.size(), modelWidth);
    checkInvariants(text, lines, two);
    for (size_t i = 0; i < lines.size(); ++i) {
      if (i + 1 == lines.size() && endsWithEllipsis(lines[i])) continue;
      assert(validUtf8(lines[i]) && lines[i].size() % 4 == 0);
    }
  }
  // One band with an over-wide label: truncated with an explicit ellipsis, never
  // returned whole (the old maxLines==1 early return did exactly that).
  {
    const std::string text = "重庆市渝北区金开大道西段";
    auto lines = layoutUtf8Lines(text, one.data(), one.size(), modelWidth);
    assert(lines.size() == 1);
    assert(modelWidth(lines[0]) <= one[0]);
    assert(endsWithEllipsis(lines[0]));
    checkInvariants(text, lines, one);
  }
  // Boundary widths: a band that fits exactly one glyph plus the ellipsis, and one
  // that cannot hold even that.
  {
    const std::string text = "黄杨路";
    int narrow[1] = {40};
    auto lines = layoutUtf8Lines(text, narrow, 1, modelWidth);
    assert(lines.size() == 1 && lines[0] == "黄...");
    int tooSmall[1] = {8};
    assert(layoutUtf8Lines(text, tooSmall, 1, modelWidth).empty());
    int exact[1] = {48};
    auto whole = layoutUtf8Lines(text, exact, 1, modelWidth);
    assert(whole.size() == 1 && whole[0] == text);  // Fits: no ellipsis added.
  }
  // Empty input and zero bands are well defined.
  {
    int widths[2] = {97, 151};
    assert(layoutUtf8Lines("", widths, 2, modelWidth).empty());
    assert(layoutUtf8Lines("黄杨路", nullptr, 0, modelWidth).empty());
  }
  // A label that ends exactly on the first band leaves the second unused.
  {
    const std::string text = "一二三四五六";  // 96px into a 97px band
    auto lines = layoutUtf8Lines(text, two.data(), two.size(), modelWidth);
    assert(lines.size() == 1 && lines[0] == text);
  }

  // Geometry: the fixed 320x170 layout must not let any region touch another.
  const auto& l = comboLayout;
  for (const auto& box : {l.arrow, l.distance, l.countdown, l.cue, l.dot,
                          l.roadSingle, l.roadFirst, l.roadSecond}) {
    assert(box.left >= 0 && box.top >= 0 && box.right() <= 320 && box.bottom() <= 170);
  }
  assert(!overlaps(l.arrow, l.distance) && !overlaps(l.arrow, l.roadFirst));
  assert(!overlaps(l.distance, l.countdown));   // Adjacent, never overlapping.
  assert(!overlaps(l.countdown, l.roadFirst));  // Seconds finish above the road.
  assert(!overlaps(l.cue, l.countdown) && !overlaps(l.cue, l.distance));
  assert(!overlaps(l.roadFirst, l.roadSecond));
  // The dot lives inside the lamp module, left of the digits.
  assert(l.dot.left >= l.countdown.left && l.dot.right() <= l.countdown.right());
  assert(l.dot.top >= l.countdown.top && l.dot.bottom() <= l.countdown.bottom());
  assert(l.dot.centerX() < l.countdown.centerX());
  // The cue sits inside the lamp column, above the seconds.
  assert(l.cue.left >= l.countdown.left && l.cue.right() <= l.countdown.right());
  assert(l.cue.bottom() <= l.countdown.top);
  // Footer: both road modes clear the divider and the footer text.
  assert(l.roadSingle.bottom() <= l.dividerY);
  assert(l.roadSecond.bottom() <= l.dividerStaggeredY);
  assert(l.dividerY < l.footerY && l.dividerStaggeredY < l.footerY);
  assert(l.footerY + 26 <= 170);                                          // Font4 footer box.
  assert(l.footerLeft == 10 && l.footerRight == 310 && l.footerY == 141);  // NAV position.
  // The maneuver keeps the exact NAV box; the distance keeps the NAV type size.
  assert(l.arrow.left == 10 && l.arrow.top == 7 && l.arrow.width == 94 && l.arrow.height == 84);
  assert(l.distance.left == 108 && l.distance.top == 17);
  // Bands used for fitting must match the pixel geometry (2x pinned 16px glyphs).
  assert(roadSourceWidth(l.roadSingle.width, 2) == 151);
  assert(roadSourceWidth(l.roadFirst.width, 2) == 97);
  assert(roadSourceWidth(l.roadSecond.width, 2) == 151);
  std::cout << "combo readability layout checks passed\n";
}
