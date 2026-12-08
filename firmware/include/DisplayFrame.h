#pragma once
#include "NavCore.h"
#include <cstdio>
#include <utility>
namespace moto {
// Presentation only: never changes UnifiedState, source age or local countdown rules.
struct DistanceLabel { std::string value, unit; };
inline DistanceLabel formatDistance(int meters) {
 if(meters<0)return {"--",""};
 if(meters<1000)return {std::to_string(meters),"m"};
 char value[24];std::snprintf(value,sizeof(value),"%.1f",meters/1000.0);return {value,"km"};
}
inline std::string formatDuration(int seconds) {
 if(seconds<0)return "--";
 if(seconds<3600)return std::to_string(seconds/60)+" min";
 return std::to_string(seconds/3600)+"h "+std::to_string((seconds%3600)/60)+"m";
}
template<class Measure> std::string fitUtf8Text(std::string value,int maxWidth,Measure measure) {
 if(value.empty())value="--";
 if(measure(value)<=maxWidth)return value;
 const std::string suffix="...";
 if(measure(suffix)>maxWidth)return "";
 while(!value.empty()&&measure(value+suffix)>maxWidth) {
  size_t last=value.size()-1;
  while(last>0&&(uint8_t(value[last])&0xc0)==0x80)--last;
  value.erase(last);
 }
 return value+suffix;
}
struct PaintedLight {
 std::string direction,color;int seconds;bool stale;
 bool operator==(const PaintedLight& b) const {return direction==b.direction&&color==b.color&&seconds==b.seconds&&stale==b.stale;}
};
using PaintedLane = Lane;
struct DisplayFrame {
 Page page;bool night,connected,demo;
 std::string turn,road,nextValue,nextUnit,remain,duration;
 std::vector<PaintedLight> lights;
 bool structured = false;
 std::vector<PaintedLane> lanes;
 bool operator==(const DisplayFrame& b) const {
  return page==b.page&&night==b.night&&connected==b.connected&&demo==b.demo&&turn==b.turn&&road==b.road&&
   nextValue==b.nextValue&&nextUnit==b.nextUnit&&remain==b.remain&&duration==b.duration&&lights==b.lights&&structured==b.structured&&lanes==b.lanes;
 }
};
inline DisplayFrame displayFrame(const UiMachine& ui,uint32_t now,bool connected,bool demo) {
 DisplayFrame f{};f.page=ui.page(now);f.night=ui.state().night;f.demo=demo;
 f.connected=f.page==Page::IDLE&&connected;const auto& s=ui.state();
 if(f.page==Page::NAV) {
  auto next=formatDistance(s.nav.next),remain=formatDistance(s.nav.remain);
  f.turn=s.nav.turn;f.road=s.nav.road;f.nextValue=next.value;f.nextUnit=next.unit;
  f.remain=remain.value+(remain.unit.empty()?"":" "+remain.unit);f.duration=formatDuration(s.nav.time);
  f.structured=s.structured;
  if(f.structured) {
   for(const auto& light:s.lights) if(ui.fresh(light,now)&&light.color!="unknown")
    f.lights.push_back({"unknown",light.color,ui.seconds(light,now),ui.stale(light,now)});
   if(uint64_t(s.laneAgeMs)+ui.snapshotAge(now)<30000) f.lanes=s.lanes;
  }
 } else if(f.page==Page::LIGHT||f.page==Page::COMBO) {
  for(const auto& l:s.lights)if(ui.fresh(l,now)&&l.color!="unknown")
   f.lights.push_back({l.direction=="route"?s.nav.turn:l.direction,l.color,ui.seconds(l,now),ui.stale(l,now)});
  if(f.lights.size()<=3)f.road=s.nav.road;
  if(f.page==Page::COMBO) {
   auto next=formatDistance(s.nav.next);f.turn=s.nav.turn;f.nextValue=next.value;f.nextUnit=next.unit;
   // COMBO shows the same trip footer as NAV for as long as the page is visible.
   // Both fields ride in the frame, so operator== turns a footer-only update into a
   // repaint instead of a silently stale line. No ETA: the wire snapshot has no such
   // field and the firmware must not derive one.
   auto remain=formatDistance(s.nav.remain);
   f.remain=remain.value+(remain.unit.empty()?"":" "+remain.unit);f.duration=formatDuration(s.nav.time);
  } else if(s.nav.next<0||s.nav.next>MANEUVER_NEAR_M) {
   // Far upcoming road is not the current traffic-light road; don't label it as such.
   f.road.clear();
  }
 }
 return f;
}
}
