#pragma once
#include "NavCore.h"
namespace moto {
constexpr unsigned DEMO_SCENES=32;
// Debug fixtures only. Production builds never call this function.
inline UnifiedState demoSnapshot(unsigned index,uint32_t seq) {
 UnifiedState s;s.session="firmware-demo";s.seq=seq;s.context=Context::NAV;
 s.nav.turn="left";s.nav.next=25;s.nav.road="黄杨路";s.nav.remain=1000;s.nav.time=240;
 switch(index%DEMO_SCENES) {
  case 1:s.nav.turn="right";s.nav.next=350;s.nav.road="学府大道";s.nav.remain=83000;s.nav.time=4320;break;
  case 2:s.nav.turn="straight";s.nav.next=1200;s.nav.road="世纪大道";s.nav.remain=12000;s.nav.time=780;break;
  case 3:s.nav.turn="left";s.nav.next=350;s.nav.road="西安市绕城高速公路北段";break;
  case 4:s.lights={{"route","red",32,0}};break;
  case 5:s.nav.road="学府大道";s.nav.turn="right";s.lights={{"route","green",16,0}};break;
  case 6:s.nav.road="世纪大道";s.lights={{"left","red",28,0},{"straight","green",16,0},{"right","red",9,0}};break;
  case 7:s.nav.road="西安市绕城高速公...";s.nav.turn="uturn";s.lights={{"uturn","red",20,0},{"unknown","green",-1,0}};break;
  case 8:s.lights={{"left","red",1000,0},{"straight","green",16,0},{"right","red",9,0},
                  {"uturn","red",12,0},{"route","green",-1,0},{"unknown","red",-1,0}};break;
  case 9:s.context=Context::IDLE;break;
  case 10:s.nav.turn="slight_left";break;
  case 11:s.nav.turn="slight_right";break;
  case 12:s.nav.turn="sharp_left";break;
  case 13:s.nav.turn="sharp_right";break;
  case 14:s.nav.turn="keep_left";break;
  case 15:s.nav.turn="keep_right";break;
  case 16:s.nav.turn="roundabout";break;
  case 17:s.nav.turn="unknown";break;
  case 18:s.nav.turn="uturn";break;
  case 19:s.nav.next=140;s.lights={{"straight","red",32,0}};break;
  case 20:s.nav.turn="right";s.nav.next=120;s.nav.road="学府大道";s.night=true;s.lights={{"straight","green",16,0}};break;
  case 21:s.nav.next=80;s.lights={{"left","red",32,0}};break;
  case 22:s.nav.next=80;break; // Right light + upcoming left: Android policy suppresses that light -> NAV.
  case 23:s.nav.turn="uturn";s.nav.next=150;s.nav.road="西安市绕城高速公...";s.lights={{"straight","red",999,0}};break;
  case 24:s.nav.turn="sharp_right";s.nav.next=180;s.nav.road="北路";s.lights={{"straight","green",8,0}};break;
  case 25:s.nav.next=200;s.lights={{"straight","red",0,0}};break;
  case 26:s.nav.turn="right";s.nav.next=140;s.lights={{"straight","red",-1,0}};break;
  case 27:s.nav.turn="right";s.nav.next=140;s.lights={{"straight","red",100,0}};break;
  case 28:s.nav.turn="right";s.nav.next=140;s.lights={{"straight","green",3600,0}};break;
  case 29:s.nav.next=800;s.lights={{"straight","red",32,0}};break;
  case 30:s.nav.turn="straight";s.nav.next=1200;s.nav.road="世纪大道";s.lights={{"straight","green",16,0}};break;
  case 31:s.nav.turn="right";s.nav.next=25;break; // Reported future straight green48 after two right turns -> NAV.
 }
 // Demo inputs mirror Auto V0.4.1 active-light selection, not the removed topology guess.
 if((index%DEMO_SCENES==19)||(index%DEMO_SCENES==20)||((index%DEMO_SCENES)>=23&&(index%DEMO_SCENES)<=28))s.lights.clear();
 return s;
}
}
