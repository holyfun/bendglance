#include "DisplayFrame.h"
#include <cassert>
#include <iostream>
using namespace moto;
static UnifiedState sample(const char* turn,int next,const char* dir) {
 UnifiedState s;s.session="combo-test";s.seq=1;s.context=Context::NAV;s.nav.turn=turn;s.nav.next=next;
 s.nav.road="黄杨路";s.lights={{dir,"red",32,0}};return s;
}
int main() {
 UiMachine ui;ui.bootFinished();
 auto s=sample("left",140,"straight");assert(ui.accept(s,1000));assert(ui.page(1000)==Page::COMBO);
 auto f=displayFrame(ui,1000,true,false);assert(f.lights.size()==1&&f.turn=="left"&&f.nextValue=="140"&&f.nextUnit=="m"&&f.road=="黄杨路");
 // COMBO now carries the NAV trip footer: same formatter, same missing-value path.
 assert(f.remain=="--"&&f.duration=="--");
 s.nav.remain=8300;s.nav.time=960;s.seq++;assert(ui.accept(s,1050));
 auto withFooter=displayFrame(ui,1050,true,false);
 assert(withFooter.remain=="8.3 km"&&withFooter.duration=="16 min");
 assert(!(withFooter==f)); // A footer-only change is a visible frame change.
 s.nav.remain=8400;s.seq++;assert(ui.accept(s,1060));
 assert(!(displayFrame(ui,1060,true,false)==withFooter)); // ... and it keeps tracking.
 s.nav.remain=-1;s.nav.time=-1;
 s.seq++;s.lights[0].color="green";s.lights[0].seconds=16;assert(ui.accept(s,1100));assert(ui.page(1100)==Page::COMBO);
 assert(ui.seconds(s.lights[0],2100)==15);assert(ui.stale(s.lights[0],4100));assert(ui.page(4100)==Page::COMBO);
 assert(ui.page(6100)==Page::NAV);assert(ui.page(7100)==Page::IDLE); // Existing 3/5/6s local behavior.
 for(const char* turn:{"left","right","uturn","slight_left","slight_right","sharp_left","sharp_right","keep_left","keep_right","roundabout"}) {
  s=sample(turn,200,"straight");s.seq=1;UiMachine edge;edge.bootFinished();assert(edge.accept(s,0));assert(edge.page(0)==Page::COMBO);
  s.seq++;s.nav.next=201;assert(edge.accept(s,0));assert(edge.page(0)==Page::LIGHT);
 }
 for(auto s:{sample("left",80,"left"),sample("straight",800,"straight"),sample("left",800,"straight"),sample("unknown",140,"straight")}) {
  UiMachine u;u.bootFinished();assert(u.accept(s,0));assert(u.page(0)==Page::LIGHT); // Renderer trusts Android's relevance selection.
 }
 s=sample("left",140,"straight");s.lights.push_back({"left","green",16,0});UiMachine multi;multi.bootFinished();assert(multi.accept(s,0));assert(multi.page(0)==Page::LIGHT);
 s=sample("left",140,"straight");s.lights.clear();UiMachine no;no.bootFinished();assert(no.accept(s,0));assert(no.page(0)==Page::NAV);
 for(int next:{800,-1}) {
  s=sample("straight",next,"straight");UiMachine u;u.bootFinished();assert(u.accept(s,0));
  assert(displayFrame(u,0,true,false).road.empty()); // A far/unknown upcoming road is not a proven light location.
 }
 std::cout<<"combo page/normalized geometry intent/boundary/freshness checks passed\n";
}
