#pragma once
#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>
namespace moto {
// WB-TRIAL-06 COMBO readability. Fixed 320x170 LANDSCAPE; presentation only.
// Never changes UnifiedState, phase classification, freshness or countdown rules.
// Phase palette. Classification is unchanged; only the ink that expresses it differs,
// and it is shared with the tests so a colour can never drift from its assertion.
struct LampPalette {
  uint16_t red, green, orange;
};
// Day: vivid ink on white. Chroma is capped by the contrast a 48px glyph still needs
// (>=3:1, the large-text floor), so green is ~#00AA00 rather than the ~#007900 that
// reads as black at a glance, and red is full #FF0000 rather than ~#C50000.
constexpr LampPalette lampDay{0xF800, 0x0540, 0xDB80};    // (255,0,0) (0,170,0) (222,113,0)
// Night: on black these are already legible; green is dimmed so it does not glare.
constexpr LampPalette lampNight{0xF800, 0x0660, 0xFD20};  // (255,0,0) (0,206,0) (255,166,0)
struct ComboBox {
  int left, top, width, height;
  constexpr int right() const { return left + width; }
  constexpr int bottom() const { return top + height; }
  constexpr int centerX() const { return left + width / 2; }
  constexpr int centerY() const { return top + height / 2; }
};
struct ComboLayout {
  ComboBox arrow;               // maneuver visual / bitmap box, identical to NAV
  ComboBox distance;            // big next-distance band
  ComboBox countdown;           // coloured seconds (and the E1 green "通行")
  ComboBox cue;                 // Auto-only straight marker, above the seconds
  ComboBox dot;                 // phase dot, only when there are no valid seconds
  ComboBox roadSingle;          // one line at the NAV position
  ComboBox roadFirst;           // staggered line 1: right of the maneuver
  ComboBox roadSecond;          // staggered line 2: full width below the maneuver
  int lineHeight;               // one road line at 2x pinned CJK glyph height
  int dividerY;                 // NAV footer divider, single-line road
  int dividerStaggeredY;        // divider below a two-line road
  int footerY;                  // footer text top (NAV position)
  int footerLeft;               // trip remaining, left aligned
  int footerRight;              // trip remaining time, right aligned edge
};
// The footer is a product requirement for long COMBO dwell, not polish: COMBO keeps
// the same y=141 footer as NAV, so a two-line road has to sit above it.
constexpr ComboLayout comboLayout{
    {10, 7, 94, 84},
    {108, 17, 124, 48},
    {232, 17, 88, 48},
    {268, 0, 16, 16},
    {236, 37, 8, 8},
    {0, 94, 320, 36},
    {108, 66, 212, 36},
    {0, 102, 320, 36},
    36, 136, 139, 141, 10, 310};
inline bool overlaps(const ComboBox& a, const ComboBox& b) {
  return a.left < b.right() && b.left < a.right() && a.top < b.bottom() && b.top < a.bottom();
}
// Source-space width available to one road line for the pinned 16px GB2312 font at
// an integer scale. One extra source column is reserved by the bold overstrike.
constexpr int roadSourceWidth(int pixelWidth, int scale) { return ((pixelWidth - 16) / scale) - 1; }
inline std::vector<std::string> utf8Units(const std::string& value) {
  std::vector<std::string> units;
  for (size_t i = 0; i < value.size();) {
    size_t n = 1;
    while (i + n < value.size() && (uint8_t(value[i + n]) & 0xc0) == 0x80) ++n;
    units.push_back(value.substr(i, n));
    i += n;
  }
  return units;
}
// Fits one label into consecutive bands of different pixel widths.
// Every candidate line is measured against its OWN band, so a mixed ASCII/CJK label
// can never be cut by a width the layout did not check. Truncation only happens on
// the last band, only at code point boundaries, and always with an explicit "...".
// Returns fewer lines than bands when the label ends early; returns {} when not even
// one glyph fits the first usable band.
template <class Measure>
std::vector<std::string> layoutUtf8Lines(const std::string& value, const int* widths, size_t bandCount,
                                         Measure measure) {
  std::vector<std::string> out;
  if (value.empty() || !widths || bandCount == 0) return out;
  const auto units = utf8Units(value);
  const std::string suffix = "...";
  size_t at = 0;
  for (size_t band = 0; band < bandCount && at < units.size(); ++band) {
    const bool last = (band + 1 == bandCount);
    std::string line;
    size_t taken = 0;
    while (at + taken < units.size()) {
      std::string next = line + units[at + taken];
      if (measure(next) > widths[band]) break;
      line = next;
      ++taken;
    }
    if (taken == 0) break;  // Nothing fits this band: stop, never emit an over-wide line.
    if (last && at + taken < units.size()) {
      while (taken > 0 && measure(line + suffix) > widths[band]) {
        line.erase(line.size() - units[at + taken - 1].size());
        --taken;
      }
      if (taken == 0) break;
      line += suffix;
    }
    out.push_back(line);
    at += taken;
    if (!last && at >= units.size()) break;
  }
  return out;
}
}
