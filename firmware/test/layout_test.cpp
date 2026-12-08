#include "LightLayout.h"
#include <cassert>
#include <iostream>
using namespace moto;
int main() {
  assert(arrowDelta("slight_left", 25).y == -25);
  assert(arrowDelta("slight_right", 25).y == -25);
  assert(arrowDelta("left", 25).y == 0);
  auto third = lightCell(2, 3);
  assert(third.left == 212 && third.center == 265);
  assert(countdownFont(third.width, 108, 64, 32, false) == 4);
  assert(countdownFont(third.width, 81, 48, 24, false) == 6);
  assert(countdownFont(320, 108, 64, 32, false) == 6);
  assert(countdownFont(106, 108, 64, 32, true) == 4);
  assert(lightCell(5, 6).row == 1);
  std::cout << "countdown layout checks passed\n";
}
