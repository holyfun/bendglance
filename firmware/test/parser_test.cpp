#include "SnapshotParser.h"
#include <cassert>
#include <fstream>
#include <iostream>
using namespace moto;
int main(int argc, char** argv) {
  UnifiedState s; std::string error;
  const std::string basic = R"({"v":1,"session":"demo","seq":1,"ctx":"nav","nav":{"turn":"right","next":350,"road":"学府大道","spd":62,"lim":80,"remain":83000,"time":4320},"lights":[{"dir":"route","color":"red","sec":null,"ageMs":0}],"theme":"day","alerts":[]})";
  assert(parseSnapshot(basic, s, error));
  assert(s.nav.road == "学府大道" && s.lights[0].seconds == -1);
  for(const char* turn:{"sharp_left","sharp_right","keep_left","keep_right","roundabout"}) {
    auto json=basic;auto pos=json.find("\"right\"");json.replace(pos,7,std::string("\"")+turn+"\"");
    assert(parseSnapshot(json,s,error));assert(s.nav.turn==turn);
  }
  assert(!parseSnapshot("{", s, error));
  assert(!parseSnapshot(R"({"v":2,"session":"a","seq":1,"ctx":"nav","lights":[],"theme":"day"})", s, error));
  assert(!parseSnapshot(R"({"v":1,"session":"a","seq":1,"ctx":"nav","lights":[{"dir":"route","color":"red","sec":9}],"theme":"day"})", s, error));
  assert(!parseSnapshot(R"({"v":1,"session":"a","seq":-1,"ctx":"idle","lights":[],"theme":"day"})", s, error));
  if (argc > 1) {
    std::ifstream input(argv[1]); std::string line; int count = 0;
    UiMachine ui;ui.bootFinished();
    while (std::getline(input, line)) {
      assert(parseSnapshot(line, s, error)); ++count;
      if(s.session=="gate-synthetic") {
        assert(ui.accept(s,uint32_t(count)*100));
        assert(ui.page(uint32_t(count)*100)==(s.seq==2||s.seq==3?Page::LIGHT:Page::NAV));
      }
      if(s.session=="mobile-m1-interop"||s.session=="mobile-m1-new-session") {
        assert(ui.accept(s,uint32_t(count)*100));
        assert(ui.page(uint32_t(count)*100)==(s.context==Context::IDLE?Page::IDLE:Page::NAV));
        assert(s.lights.empty());
        if(s.seq>=13||s.session=="mobile-m1-new-session") {
          if(s.context==Context::NAV)assert(s.nav.turn=="unknown");
          if(s.seq==16||s.session=="mobile-m1-new-session")assert(s.nav.next==-1);
        }
      }
      if(s.session=="combo-synthetic"||s.session=="combo-new-session") {
        const Page expected[]={Page::LIGHT,Page::COMBO,Page::LIGHT,Page::NAV,Page::LIGHT,Page::NAV,Page::NAV,
          Page::COMBO,Page::COMBO,Page::NAV,Page::NAV,Page::COMBO,Page::LIGHT,Page::LIGHT,Page::NAV};
        assert(ui.accept(s,uint32_t(count)*100));
        assert(ui.page(uint32_t(count)*100)==(s.seq<=15?expected[s.seq-1]:Page::COMBO));
      }
      if(s.session=="policy-v041-synthetic"||s.session=="policy-v041-new-session") {
        const Page expected[]={Page::LIGHT,Page::NAV,Page::LIGHT,Page::NAV,Page::LIGHT,Page::NAV,Page::NAV,
          Page::NAV,Page::NAV,Page::NAV,Page::NAV,Page::NAV,Page::LIGHT,Page::LIGHT,Page::NAV};
        assert(ui.accept(s,uint32_t(count)*100));
        assert(ui.page(uint32_t(count)*100)==(s.seq<=15?expected[s.seq-1]:Page::NAV));
      }
      if(s.session=="reported-future-light-regression") {
        assert(ui.accept(s,uint32_t(count)*100));
        assert(ui.page(uint32_t(count)*100)==(s.seq<=3?Page::NAV:Page::LIGHT));
      }
    }
    assert(count >= 4);
  }
  std::cout << "parser and fixture checks passed\n";
}
