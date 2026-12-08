#include "DisplayFrame.h"
#include "ThermalControl.h"
#include "DemoFixtures.h"
#include "ArrowGeometry.h"
#include <cassert>
#include <iostream>
#include <vector>
using namespace moto;
struct Pins {
 struct Event {int high;uint32_t wait;bool critical;};std::vector<Event> events;bool critical=false;
 void set(bool high) {events.push_back({high?1:0,0,critical});}
 void waitMicros(uint32_t us) {events.push_back({-1,us,critical});}
 void enter() {assert(!critical);critical=true;} void leave() {assert(critical);critical=false;}
};
static void waveformTest() {
 for(auto input:std::vector<std::pair<int,int>>{{16,1},{11,6},{6,11},{0,0}}) {
  Pins p;setAw9364Current(input.first,p);int rises=0;
  assert(!p.events.empty()&&p.events[0].high==0);
  assert(p.events[1].wait>=3000); // Datasheet shutdown maximum 2.5ms must be exceeded.
  for(auto e:p.events)if(e.high==1)rises++;
  assert(rises==input.second); // AW9364 table: 1/6/11 rises → 20/13.75/7.5mA.
  assert(!p.critical);
  if(input.first==0)for(auto e:p.events)assert(e.high!=1);
  else {
   assert(p.events[3].wait>20); // First HIGH is the startup ready period, not a dimming pulse.
   for(size_t i=4;i<p.events.size();i++) {
    assert(p.events[i].critical); // Commands cannot be stretched by interrupt preemption.
    if(p.events[i].wait)assert(p.events[i].wait>=1);
   }
   int last=-1;for(auto e:p.events)if(e.high>=0)last=e.high;assert(last==1);
   for(size_t i=2;i<p.events.size();i++)if(p.events[i].wait&&p.events[i-1].high==0)assert(p.events[i].wait>=1&&p.events[i].wait<=500);
  }
 }
 DebouncedPress key;assert(!key.update(false,0));assert(!key.update(true,10));assert(!key.update(false,20));
 assert(!key.update(true,30));assert(!key.update(true,60));assert(key.update(true,80));
 assert(!key.update(true,2000));assert(!key.update(false,2010));assert(!key.update(false,2060));
 assert(!key.update(true,2070));assert(key.update(true,2120));
 DebouncedPress wrap;assert(!wrap.update(true,UINT32_MAX-20));assert(wrap.update(true,30));
}
static void labelsTest() {
 auto d=formatDistance(1200);assert(d.value=="1.2"&&d.unit=="km");
 d=formatDistance(25);assert(d.value=="25"&&d.unit=="m");d=formatDistance(-1);assert(d.value=="--"&&d.unit.empty());
 assert(formatDuration(240)=="4 min");assert(formatDuration(4320)=="1h 12m");assert(formatDuration(-1)=="--");
 auto width=[](const std::string& s) {int w=0;for(unsigned char c:s)if((c&0xc0)!=0x80)w+=c<128?4:16;return w;};
 assert(fitUtf8Text("黄杨路",64,width)=="黄杨路");
 assert(fitUtf8Text("黄杨路南段",64,width)=="黄杨路...");
 assert(fitUtf8Text("学府大道延伸段",80,width)=="学府大道...");
 assert(fitUtf8Text("很长道路",8,width).empty());
 for(unsigned index=0;index<DEMO_SCENES;index++) {
  auto s=demoSnapshot(index,index+1);assert(s.seq==uint32_t(index+1));assert(s.session=="firmware-demo");
 }
 auto l=demoSnapshot(0,1),r=demoSnapshot(1,2),s=demoSnapshot(2,3);
 assert(l.nav.turn=="left"&&l.nav.next==25&&l.nav.road=="黄杨路");
 assert(r.nav.turn=="right"&&r.nav.next==350);assert(s.nav.turn=="straight"&&s.nav.next==1200);
 assert(demoSnapshot(4,5).lights[0].color=="red");assert(demoSnapshot(5,6).lights[0].color=="green");
 for(unsigned i:{19,20,23,24,25,26,27,28,31})assert(demoSnapshot(i,i+1).lights.empty());
 auto counter=demoSnapshot(31,32);assert(counter.nav.turn=="right"&&counter.nav.next==25&&counter.nav.road=="黄杨路");
 auto m=demoSnapshot(6,7);assert(m.lights.size()==3&&m.lights[0].direction=="left"&&m.lights[1].direction=="straight"&&m.lights[2].direction=="right");
 for(const char* turn:{"left","right","straight","slight_left","slight_right","sharp_left","sharp_right","uturn","keep_left","keep_right","roundabout","unknown"}) {
  bool found=false;for(unsigned i=0;i<DEMO_SCENES;i++){auto s=demoSnapshot(i,i+1);if(s.context==Context::NAV&&s.lights.empty()&&s.nav.turn==turn)found=true;}
  assert(found); // Each maneuver has a visible NAV fixture, including uturn outside LIGHT.
 }
}
static void maneuverTest() {
 for(const char* dir:{"left","right","straight","slight_left","slight_right","sharp_left","sharp_right","uturn","keep_left","keep_right","roundabout"}) {
  auto g=arrowGlyph(dir);assert(!g.unknown&&!g.lines.empty());
  auto bounded=[](IconPoint p){assert(p.x>=8&&p.x<=92&&p.y>=8&&p.y<=92);};
  for(auto l:g.lines){bounded(l.a);bounded(l.b);}if(g.hasHead)for(auto p:g.head)bounded(p);
 }
 for(auto pair:std::vector<std::pair<const char*,const char*>>{{"sharp_left","sharp_right"},{"keep_left","keep_right"}}) {
  auto l=arrowGlyph(pair.first),r=arrowGlyph(pair.second);assert(l.hasHead&&r.hasHead);
  assert(l.lines.size()==r.lines.size());
  for(size_t i=0;i<l.lines.size();i++){assert(l.lines[i].a.x+r.lines[i].a.x==100&&l.lines[i].a.y==r.lines[i].a.y);assert(l.lines[i].b.x+r.lines[i].b.x==100&&l.lines[i].b.y==r.lines[i].b.y);}
  for(size_t i=0;i<3;i++){assert(l.head[i].x+r.head[i].x==100&&l.head[i].y==r.head[i].y);}
 }
 assert(arrowGlyph("sharp_left").head[0].y>arrowGlyph("sharp_left").head[1].y);
 assert(arrowGlyph("keep_left").head[0].y<arrowGlyph("keep_left").head[1].y);
 assert(!arrowGlyph("roundabout").hasHead); // No invented exit number or direction.
 assert(arrowGlyph("unknown").unknown);
}
int main() {waveformTest();labelsTest();maneuverTest();std::cout<<"thermal waveform, debounce, labels, demo and maneuver checks passed\n";}
