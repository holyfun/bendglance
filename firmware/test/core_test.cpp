#include "NavCore.h"
#include <cassert>
#include <iostream>
#include <vector>
using namespace moto;
int main() {
  IngressGate gate;
  assert(gate.allows()); gate.block();
  assert(!gate.allows()); // overflow recovery must reject trailing fragments until reconnect
  gate.reset(); assert(gate.allows());
  std::vector<std::string> frames;
  LineFramer framer(32);
  auto collect = [&](const std::string& f) { frames.push_back(f); };
  framer.feed("{\"road\":\"", collect);
  framer.feed("x\"}\n{}\n", collect);
  assert(frames.size() == 2 && frames[0] == "{\"road\":\"x\"}");
  framer.feed(std::string(40, 'x') + "\n{}\n", collect);
  assert(frames.size() == 3 && frames.back() == "{}");
  framer.feed("partial", collect); framer.reset(); framer.feed("{}\n", collect);
  assert(frames.back() == "{}");
  UiMachine ui;
  assert(ui.page(0) == Page::BOOT);
  ui.bootFinished(); assert(ui.page(1) == Page::IDLE);
  UnifiedState s; s.session = "phone-a"; s.seq = 1; s.context = Context::NAV;
  assert(ui.accept(s, 1000)); assert(ui.page(1001) == Page::NAV);
  s.seq = 2; s.lights = {{"left", "red", -1, 0}, {"straight", "green", 4, 0}};
  assert(ui.accept(s, 1000)); assert(ui.page(1000) == Page::LIGHT);
  assert(ui.seconds(s.lights[0], 1000) == -1);
  assert(ui.seconds(s.lights[1], 3000) == 2);
  assert(ui.seconds(s.lights[1], 6000) == -1);
  assert(ui.page(6000) == Page::NAV);
  s.seq = 3; s.lights = {{"route", "red", 29, 3000}};
  assert(ui.accept(s, 4000)); assert(ui.stale(s.lights[0], 4000));
  assert(ui.seconds(s.lights[0], 5000) == 28);
  assert(ui.page(6000) == Page::NAV); // keepalive never freshens source
  assert(!ui.accept(s, 6001)); // duplicate sequence
  s.seq = 2; assert(!ui.accept(s, 6002));
  s.session = "phone-b"; s.seq = 0; s.lights.clear();
  assert(ui.accept(s, 7000)); // process restart
  assert(ui.page(13000) == Page::IDLE); // transport watchdog
  ui.disconnected(); assert(ui.page(7001) == Page::IDLE);
  assert(ui.accept(s, 8000)); // same phone reconnect resets sequence gate
  UiMachine wrap; wrap.bootFinished(); s.seq = 1; s.lights = {{"route","red",3,0}};
  assert(wrap.accept(s, UINT32_MAX - 500));
  assert(wrap.seconds(s.lights[0], 499) == 2); // millis wrap
  std::cout << "core behavior checks passed\n";
}
