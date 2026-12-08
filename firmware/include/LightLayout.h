#pragma once
#include <cstddef>
#include <string>
namespace moto {
struct LightCell { int left, width, center, row; };
struct ArrowDelta { int x, y; };
inline ArrowDelta arrowDelta(const std::string& direction, int scale) {
  if (direction == "slight_left") return {-scale, -scale};
  if (direction == "slight_right") return {scale, -scale};
  if (direction == "left") return {-scale, 0};
  if (direction == "right") return {scale, 0};
  return {0, -scale};
}
inline LightCell lightCell(size_t index, size_t count) {
  int columns = count > 3 ? 3 : (count == 0 ? 1 : int(count));
  int width = 320 / columns, left = int(index % columns) * width;
  return {left, width, left + width / 2, int(index / columns)};
}
// Renderer supplies actual font widths. The biggest readable candidate must fit its cell.
inline int countdownFont(int cellWidth, int width6, int width4, int width2, bool twoRows) {
  if (!twoRows && width6 <= cellWidth - 12) return 6;
  if (width4 <= cellWidth - (twoRows ? 36 : 12)) return 4;
  (void)width2; return 2;
}
}
