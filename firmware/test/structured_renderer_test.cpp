// Build this translation unit instead of also compiling UiRenderer.cpp. Only the
// presentation input is supplied here; rasterization uses the real renderer/fonts.
#include "DisplayFrame.h"
#include "UiRenderer.h"
#include <TFT_eSPI.h>
#include <cassert>
#include <cstdlib>
#include <iostream>
namespace moto {
static DisplayFrame inputFrame;
static bool useMachine=false;
static DisplayFrame rendererInput(const UiMachine& machine,uint32_t now,bool connected,bool demo) {
 return useMachine?displayFrame(machine,now,connected,demo):inputFrame;
}
}
#define displayFrame rendererInput
#include "../src/UiRenderer.cpp"
#undef displayFrame
using namespace moto;
static UiMachine ui;
static DisplayFrame frame(bool night=false) {
 DisplayFrame f{};f.page=Page::NAV;f.structured=true;f.night=night;
 f.turn="left";f.road="黄杨路";f.nextValue="118";f.nextUnit="m";
 f.remain="1.0 km";f.duration="4 min";
 f.lanes={{11,1,255},{23,255,255},{23,255,255},{3,255,255}};
 f.lights={{"unknown","red",28,false}};return f;
}
static void paint(DisplayFrame f) {inputFrame=std::move(f);renderDisplay(ui,1000,true,false);}
static unsigned pixels(int left,int top,int width,int height,uint16_t color) {
 unsigned n=0;for(int y=top;y<top+height;y++)for(int x=left;x<left+width;x++)n+=host::screen[y*320+x]==color;return n;
}
static bool label(const std::string& value,int left=0,int top=0) {
 for(const auto& d:host::draws)if(d.kind=="text"&&d.text==value&&d.x1>=left&&d.y1>=top)return true;
 return false;
}
static bool countdownLabel(const std::string& value) {
 return label(value,structuredCountdown.left,structuredCountdown.top);
}
static uint16_t signalLampPixel(const ComboBox& lamp=structuredLamp) {
 return host::screen[lamp.centerY()*320+lamp.centerX()];
}
static void recommendationBranchesDrawOnceTest() {
 for(bool night:{false,true}) {
  auto f=frame(night);
  f.turn="slight_right";f.nextValue="302";f.road="新南路 星光大道";
  f.lanes={{0,255,255},{0,255,255},{4,3,255},{3,3,255}};
  beginDisplay();paint(f);
  if(const char* dir=std::getenv("MOTO_STRUCTURED_PREVIEW_DIR"))
   host::save(std::string(dir)+(night?"/recommended-night.ppm":"/recommended-day.ppm"));
  unsigned heads=0;
  for(const auto& d:host::draws)if(d.kind=="triangle"&&d.y1>=128)heads++;
  // One head per permitted branch: 1 + 1 + 2 + 1.
  assert(heads==5);
  const int laneWidth=structuredLanes.width/4;
  const int thirdLane=structuredLanes.left+2*laneWidth;
  const int thirdStem=thirdLane+(laneWidth-36)/2+17;
  assert(host::screen[160*320+thirdStem]==TFT_ORANGE); // One shared recommended stem.
  assert(host::screen[139*320+thirdStem]==TFT_DARKGREY); // Straight branch stays unselected.
  assert(pixels(structuredLanes.left,166,2*laneWidth,3,TFT_ORANGE)==0);
  assert(pixels(thirdLane,166,laneWidth,3,TFT_ORANGE)==24*3);
  assert(pixels(thirdLane+laneWidth,166,laneWidth,3,TFT_ORANGE)==24*3);
 }
}
static void structuredRoadKeepsReadableSuffixes() {
 for(bool night:{false,true}) {
  auto f=frame(night);beginDisplay();
  f.road="新南路 星光大";paint(f);auto shortened=host::screen;
  f.road="新南路 星光大道";paint(f);auto full=host::screen;
  assert(full!=shortened); // The visible suffix identifies the road.
  const auto roadInk=night?TFT_WHITE:TFT_BLACK;
  assert(pixels(154,structuredRoad.top,40,structuredRoad.height,roadInk)>60);
  for(int y=0;y<170;y++)for(int x=0;x<320;x++) {
   if(x<structuredNavWidth&&y>=structuredRoad.top&&y<structuredRoad.bottom())continue;
   assert(full[y*320+x]==shortened[y*320+x]);
  }
  f.road="重庆市渝北区金开大道南段延长线";paint(f);
  auto truncated=host::screen;auto pushes=host::pushes;
  f.road+="辅路";paint(f);
  assert(host::screen==truncated&&host::pushes==pushes);
 }
}
static void distanceBelongsToManeuverTest() {
 beginDisplay();paint(frame());
 bool distance=false,countdown=false;
 for(const auto& d:host::draws)if(d.kind=="text") {
  if(d.text=="118") {distance=true;assert(d.x1>=0&&d.x2<=structuredNavWidth);}
  if(d.text=="28") {countdown=true;assert(d.x1>=structuredNavWidth);}
 }
 assert(distance&&countdown);
}
static void commonKilometerDistancesStayProminent() {
 for(bool night:{false,true}) {
  auto f=frame(night);
  f.turn="straight";f.road="示例大道";f.lights.clear();
  f.lanes={{0,0,255},{0,0,255},{255,255,255}};
  beginDisplay();
  for(int meters:{999,1000,13000,99900}) {
   const auto distance=formatDistance(meters);
   f.nextValue=distance.value;f.nextUnit=distance.unit;paint(f);
   if(meters==13000 && !night) {
    if(const char* dir=std::getenv("MOTO_STRUCTURED_PREVIEW_DIR"))
     host::save(std::string(dir)+"/kilometer-distance.ppm");
   }
   const auto number=std::find_if(host::draws.begin(),host::draws.end(),[&](const auto& draw) {
    return draw.kind=="text"&&draw.text==distance.value;
   });
   const auto unit=std::find_if(host::draws.begin(),host::draws.end(),[&](const auto& draw) {
    return draw.kind=="text"&&draw.text==distance.unit;
   });
   assert(number!=host::draws.end()&&number->font==6);
   assert(unit!=host::draws.end()&&number->x1>=structuredManeuver.right()&&
     number->x2<=unit->x1&&unit->x2<=structuredNavWidth&&number->y2<=structuredRoad.top);
  }
 }
}
static void structuredSignalDrawsOnlyTheCurrentPhase() {
 beginDisplay();
 for(bool night:{false,true}) {
  auto f=frame(night);
  const auto& lamp=night?lampNight:lampDay;
  for(const auto& phase:{std::pair{"red",lamp.red},std::pair{"yellow",lamp.orange},std::pair{"green",lamp.green}}) {
   f.lights[0].color=phase.first;paint(f);
   assert(std::count_if(host::draws.begin(),host::draws.end(),
     [](const auto& draw){return draw.kind=="circle";})==1);
   assert(pixels(240,0,80,170,phase.second)>300);
   assert(label("28",240)&&label("s",240));
  }
 }
}
static void recommendedStraightRemainsContinuousTest() {
 for(bool night:{false,true})for(int count:{4,8}) {
  auto f=frame(night);f.lanes.assign(count,{7,0,255});
  beginDisplay();paint(f);
  if(const char* dir=std::getenv("MOTO_STRUCTURED_PREVIEW_DIR"))
   host::save(std::string(dir)+"/straight-"+std::to_string(count)+(night?"-night.ppm":"-day.ppm"));
  for(int index=0;index<count;index++) {
   const int left=structuredLanes.left+index*structuredLanes.width/count;
   const int right=structuredLanes.left+(index+1)*structuredLanes.width/count;
   const int width=std::min(36,right-left-2);
   const int center=left+(right-left-width)/2+50*(width-1)/100;
   for(int y=143;y<=163;y++)assert(host::screen[y*320+center]==TFT_ORANGE);
   assert(host::screen[167*320+center]==TFT_ORANGE);
   assert(host::screen[167*320+left]!=(TFT_ORANGE));
  }
 }
}
static void geometryAndThemeTest() {
 for(bool night:{false,true}) {
  beginDisplay();paint(frame(night));
  assert(host::screen[239]==(night?TFT_BLACK:TFT_WHITE));
  assert(host::screen[240]==structuredStripGround);
  assert(label("118")&&countdownLabel("28"));
  assert(label("VAR",0,128));
  assert(pixels(0,0,206,80,night?TFT_WHITE:TFT_BLACK)>200);
  assert(pixels(0,86,206,32,night?TFT_WHITE:TFT_BLACK)>400);
  assert(pixels(structuredCountdown.left,structuredCountdown.top,structuredCountdown.width,structuredCountdown.height,TFT_WHITE)>100);
  assert(signalLampPixel()==(night?lampNight.red:lampDay.red));
  assert(pixels(0,128,structuredNavWidth,42,TFT_ORANGE)>0);
  for(const auto& d:host::draws)if(d.kind=="text") {
   assert(d.x1>=0&&d.x2<=320&&d.y1>=0&&d.y2<=170);
  }
  if(const char* dir=std::getenv("MOTO_STRUCTURED_PREVIEW_DIR"))
   host::save(std::string(dir)+(night?"/structured-night.ppm":"/structured-day.ppm"));
 }
}
static void repaintTest() {
 auto f=frame();beginDisplay();paint(f);auto first=host::screen;auto pushes=host::pushes;
 paint(f);assert(host::pushes==pushes);
 f.lanes[0].front=5;paint(f);assert(host::pushes==++pushes&&host::screen!=first);
 auto uturn=host::screen;
 f.lanes[0].front=255;f.lanes[0].optimal=1;paint(f);
 assert(host::pushes==++pushes&&host::screen!=uturn);
 assert(pixels(0,128,structuredNavWidth,42,TFT_ORANGE)==0); // optimal is never a front fallback.
 f.lanes.clear();paint(f);assert(host::pushes==++pushes);
 assert(label("1.0 km",0,128)&&label("4 min",0,128));assert(!label("VAR",0,128));
 auto noLanes=host::screen;beginDisplay();paint(f);assert(host::screen==noLanes);
 f.lights[0].color="green";paint(f);assert(signalLampPixel()==lampDay.green);
 auto phase=host::screen;f.lights[0].seconds=27;paint(f);assert(host::screen!=phase&&countdownLabel("27"));
 f.lights[0].seconds=-1;paint(f);assert(!countdownLabel("--"));
 assert(pixels(structuredCountdown.left,structuredCountdown.top,structuredCountdown.width,structuredCountdown.height,TFT_WHITE)==0); // Colour only, no fabricated zero.
 auto dotOnly=host::screen;auto phasePushes=host::pushes;
 f.lights[0].color="yellow";paint(f);
 assert(host::pushes==phasePushes+1&&host::screen!=dotOnly);
 assert(signalLampPixel()==lampDay.orange);
 assert(pixels(structuredCountdown.left,structuredCountdown.top,structuredCountdown.width,structuredCountdown.height,TFT_WHITE)==0);
 paint(f);assert(host::pushes==phasePushes+1);
 f.lights[0].color="unknown";f.lights[0].seconds=0;paint(f);
 assert(pixels(240,0,80,170,TFT_WHITE)==0);assert(!countdownLabel("0"));
 f.lights.clear();paint(f);assert(pixels(240,0,80,170,lampDay.green)==0);
 f.structured=false;f.lanes.clear();paint(f);auto normal=host::screen;
 beginDisplay();paint(f);assert(host::screen==normal);assert(host::screen[206]==TFT_WHITE);
 assert(label("118",112)&&label("1.0 km",0,141));
 f.page=Page::IDLE;paint(f);assert(label("MOTO NAV"));assert(!label("VAR",0,128));
}
static void laneCodesTest() {
 auto f=frame();f.lights.clear();
 for(int code:{0,1,2,3,4,5,6,7,8,11,23,-1,9,255}) {
  f.lanes={{code,255,1}};beginDisplay();paint(f);
  assert(pixels(0,128,structuredNavWidth,42,TFT_ORANGE)==0);
  if(code==23)assert(label("VAR",0,128));
  else if(code==-1||code==9||code==255)assert(label("?",0,128));
  else {assert(!label("?",0,128));assert(pixels(0,128,structuredNavWidth,42,TFT_DARKGREY)>0);}
 }
 f.lanes={{11,3,1}};paint(f);assert(pixels(0,128,structuredNavWidth,42,TFT_ORANGE)==0);
 f.lanes={{23,0,1}};paint(f);assert(pixels(0,128,structuredNavWidth,42,TFT_ORANGE)==0);
 for(unsigned count=1;count<=8;count++) {
  f.lanes.assign(count,{7,0,255});paint(f);
  assert(pixels(0,128,structuredNavWidth,42,TFT_ORANGE)>0);
  unsigned heads=0;for(const auto& d:host::draws)if(d.kind=="triangle"&&d.y1>=128) {
   heads++;assert(std::min({d.x1,d.x2,d.x3})>=0&&std::max({d.x1,d.x2,d.x3})<structuredNavWidth);
   assert(std::max({d.y1,d.y2,d.y3})<170);
  }
  assert(heads>=count*3);
 }
}
static void directionSemanticsTest() {
 const unsigned expected[]={laneStraight,laneLeft,laneStraight|laneLeft,laneRight,
   laneStraight|laneRight,laneLeftUTurn,laneLeft|laneRight,
   laneStraight|laneLeft|laneRight,laneRightUTurn};
 for(int code=0;code<=8;code++)assert(laneComponents(code)==expected[code]);
 assert(laneComponents(11)==(laneLeft|laneLeftUTurn));
 assert(laneComponents(23)==0&&laneComponents(255)==0&&laneComponents(-1)==0);
 assert(recommendedLaneComponents(11,1)==laneLeft);
 assert(recommendedLaneComponents(11,5)==laneLeftUTurn);
 assert(recommendedLaneComponents(11,255)==0);
 assert(recommendedLaneComponents(11,3)==0);
 assert(recommendedLaneComponents(7,23)==0);
 auto f=frame();f.lanes={{11,1,255}};paint(f);
 const int arrowLeft=structuredLanes.centerX()-18;
 assert(host::screen[155*320+arrowLeft+3]==TFT_ORANGE); // Left arrowhead below the U-turn.
 assert(host::screen[136*320+arrowLeft+11]==TFT_DARKGREY); // U-turn remains unselected.
}
static void extremeValuesTest() {
 for(bool night:{false,true})for(int seconds:{-1,0,9,99,999,3600}) {
  auto f=frame(night);f.nextValue="100000.0";f.nextUnit="km";
  f.road="重庆市渝北区金开大道南段延长线";
  f.lights[0].seconds=seconds;paint(f);
  assert(label("100000.0"));
  for(const auto& d:host::draws)if(d.kind=="text") {
   assert(d.x1>=0&&d.x2<=320&&d.y1>=0&&d.y2<=170);
   if(d.x1>=structuredNavWidth)assert(d.x1>=244&&d.x2<=316);
  }
 }
}
static void machineEntryTest() {
 UiMachine machine;machine.bootFinished();UnifiedState s;
 s.session="structured-renderer";s.seq=1;s.context=Context::NAV;s.structured=true;
 s.nav.turn="left";s.nav.road="黄杨路";s.nav.next=118;s.nav.remain=1000;s.nav.time=240;
 s.lanes={{11,1,255},{23,255,255},{23,255,255},{3,255,255}};
 s.laneAgeMs=29000;s.lights={{"unknown","red",28,0}};
 assert(machine.accept(s,1000));useMachine=true;beginDisplay();
 renderDisplay(machine,1000,true,false);assert(countdownLabel("28")&&label("VAR",0,128));
 auto pushes=host::pushes;renderDisplay(machine,1100,true,false);assert(host::pushes==pushes);
 renderDisplay(machine,2000,true,false);assert(countdownLabel("27")&&!label("VAR",0,128));
 assert(label("1.0 km",0,128));
 renderDisplay(machine,4000,true,false);
 assert(pixels(240,0,80,170,structuredStripGround)==80*170);
 assert(label("118"));
 renderDisplay(machine,6000,true,false);assert(pixels(240,0,80,170,lampDay.red)==0);
 renderDisplay(machine,7000,true,false);assert(label("MOTO NAV"));
 useMachine=false;
}
#if MOTO_BITMAP
static void structuredAssetPriorityTest() {
 auto f=frame();beginDisplay();paint(f);auto expected=host::screen;
 VisualBitmap asset;asset.session=1;asset.id=1;asset.width=asset.height=8;asset.bytes.assign(16,0x55);
 setVisualAsset(&asset);paint(f);assert(host::screen==expected);
 setVisualAsset(nullptr);
}
static VisualBitmap fullSizeCard() {
 VisualBitmap card;card.session=9;card.id=7;card.width=206;card.height=170;
 card.type=ASSET_LARGE_GUIDANCE;card.indexed=true;
 card.palette[0]=0x7E2F;card.palette[1]=0xF7BF;card.palette[2]=0x2105;card.palette[3]=0xFE80;
 card.bytes.assign((206*170+3)/4,0xAA); // All asphalt, including the last pixel.
 card.bytes[0]=0x1B; // Four roles at x=0..3 detect scaling or icon recolouring.
 return card;
}
static void structuredCardNativeSizeAndRestoreTest() {
 for(bool night:{false,true}) {
  auto f=frame(night);beginDisplay();paint(f);auto navigation=host::screen;
  auto card=fullSizeCard();setVisualCard(&card);paint(f);
  for(int x=0;x<4;x++)assert(host::screen[x]==card.palette[x]);
  assert(host::screen[169*320+205]==0x2105);
  assert(label("118",structuredCardWidth)&&!label("VAR"));
  assert(!label("118",structuredCardWidth,cardSidebarDivider.top)); // Distance occupies the upper section.
  auto pushes=host::pushes;paint(f);assert(host::pushes==pushes);
  card.id++;card.bytes[0]=0xFF;paint(f);
  assert(host::pushes==pushes+1&&host::screen[0]==0xFE80);
  setVisualCard(nullptr);paint(f);assert(host::screen==navigation);
 }
}
static void structuredCardSignalUpdatesTest() {
 for(bool night:{false,true}) {
  auto f=frame(night);auto card=fullSizeCard();setVisualCard(&card);beginDisplay();paint(f);
  const auto& lamp=night?lampNight:lampDay;
  assert(signalLampPixel(cardSignalLamp)==lamp.red&&label("28",cardSignalCountdown.left,cardSignalCountdown.top));
  assert(pixels(cardSidebarDivider.left,cardSidebarDivider.top,cardSidebarDivider.width,1,cardSidebarDividerInk)==cardSidebarDivider.width);
  f.lights[0].color="green";f.lights[0].seconds=27;paint(f);
  assert(signalLampPixel(cardSignalLamp)==lamp.green&&label("27",cardSignalCountdown.left,cardSignalCountdown.top));
  assert(!label("28")&&host::screen[169*320+205]==0x2105);
  f.lights[0].stale=true;paint(f);
  assert(pixels(206,cardSidebarDivider.top,114,170-cardSidebarDivider.top,structuredStripGround)==114*(170-cardSidebarDivider.top));
  assert(label("118",structuredCardWidth));
  assert(host::screen[169*320+205]==0x2105);
  f.lights[0].stale=false;
  f.lights[0].seconds=-1;paint(f);
  assert(pixels(cardSignalCountdown.left,cardSignalCountdown.top,cardSignalCountdown.width,cardSignalCountdown.height,TFT_WHITE)==0);
  f.lights[0].color="yellow";paint(f);assert(signalLampPixel(cardSignalLamp)==lamp.orange);
  f.lights[0].color="unknown";f.lights[0].seconds=0;paint(f);
  assert(pixels(206,cardSidebarDivider.top,114,170-cardSidebarDivider.top,structuredStripGround)==114*(170-cardSidebarDivider.top));
  f.lights.clear();paint(f);
  assert(pixels(206,cardSidebarDivider.top,114,170-cardSidebarDivider.top,structuredStripGround)==114*(170-cardSidebarDivider.top));
  assert(host::screen[169*320+205]==0x2105);
  setVisualCard(nullptr);
 }
}
static void structuredCardDistanceSurvivesWithoutTrafficLight() {
 auto f=frame();
 auto card=fullSizeCard();
 f.lights.clear();
 setVisualCard(&card);beginDisplay();paint(f);
 assert(label("118",206)&&label("m",206));
 assert(pixels(206,cardSidebarDivider.top,114,170-cardSidebarDivider.top,structuredStripGround)==114*(170-cardSidebarDivider.top));
 const auto first=host::screen;
 f.road="新南路 星光大道";paint(f);
 assert((cardRoadLines(f.road)==std::vector<std::string>{"新南路","星光大道"}));
 assert(host::screen!=first&&label("118",206)); // The sidebar uses current road text.
 f.nextValue="97";paint(f);
 assert(label("97",206)&&!label("118",206));
 for(int y=0;y<170;y++)for(int x=0;x<206;x++)assert(host::screen[y*320+x]==first[y*320+x]);
 f.nextValue="--";f.nextUnit.clear();paint(f);
 assert(!label("97",206)&&pixels(206,0,114,cardSidebarDivider.top,structuredStripGround)<114*cardSidebarDivider.top);
 f.road.clear();paint(f);
 assert(pixels(206,0,114,170,structuredStripGround)==114*170);
 setVisualCard(nullptr);
}
static void cardSidebarKeepsCommonNumbersLarge() {
 for(bool night:{false,true}) {
  auto f=frame(night);
  auto card=fullSizeCard();
  f.nextValue="240";
  f.road="新南路 星光大道";
  setVisualCard(&card);beginDisplay();paint(f);
  for(const char* value:{"240","28"}) {
   const auto number=std::find_if(host::draws.begin(),host::draws.end(),[&](const auto& draw) {
    return draw.kind=="text"&&draw.text==value&&draw.x1>=structuredCardWidth;
   });
   assert(number!=host::draws.end()&&number->font==6);
  }
  f.nextValue="100000.0";f.nextUnit="km";
  f.road="重庆市渝北区金开大道南段延长线";
  f.lights[0].seconds=3600;paint(f);
  assert(label("100000.0",structuredCardWidth)&&label("km",structuredCardWidth));
  assert(label("3600",structuredCardWidth)&&label("s",structuredCardWidth));
  for(const auto& draw:host::draws)if(draw.kind=="text"&&draw.x1>=structuredCardWidth) {
   assert(draw.x2<=320&&draw.y1>=0&&draw.y2<=170);
   assert(draw.y2<=cardSidebarDivider.top||draw.y1>cardSidebarDivider.top);
  }
  setVisualCard(nullptr);
 }
}
static void structuredCardExitAndDisconnectTest() {
 auto f=frame();auto card=fullSizeCard();setVisualCard(&card);beginDisplay();paint(f);
 assert(host::screen[0]==0x7E2F);
 f.page=Page::IDLE;paint(f);assert(label("MOTO NAV")&&host::screen[0]!=0x7E2F);
 f=frame();paint(f);assert(host::screen[0]==0x7E2F);
 inputFrame=f;renderDisplay(ui,1000,false,false);assert(host::screen[0]!=0x7E2F);
 card.bytes.clear();paint(f);assert(label("118")&&label("VAR"));
 setVisualCard(nullptr);
}
#endif
static void basicNavCompatibilityTest() {
 auto f=frame();f.structured=false;f.lanes.clear();f.lights.clear();beginDisplay();paint(f);auto basic=host::screen;
 f.lanes={{11,1,255},{23,255,255}};f.lights={{"unknown","red",28,false}};paint(f);
 assert(host::screen==basic);
}
static void structuredTurnsHaveFlatStemsAndMirroredOutlines() {
 for(bool night:{false,true}) {
  auto f=frame(night);beginDisplay();
  const auto& box=structuredManeuver;
  const uint16_t color=night?TFT_WHITE:TFT_BLACK;
  for(const auto& pair:{std::pair{"left","right"},std::pair{"slight_left","slight_right"},
                       std::pair{"keep_left","keep_right"},std::pair{"sharp_left","sharp_right"},
                       std::pair{"uturn","uturn_right"}}) {
   f.turn=pair.first;paint(f);const auto left=host::screen;
   f.turn=pair.second;paint(f);
   int last=box.bottom()-1;
   while(last>=box.top&&pixels(box.left,last,box.width,1,color)==0)--last;
   assert(last>box.top+box.height/2);
   const unsigned stem=pixels(box.left,last,box.width,1,color);
   assert(stem>=8&&pixels(box.left,last-1,box.width,1,color)==stem);
   if(f.turn=="keep_right") {
    int first=box.top;
    while(pixels(box.left,first,box.width,1,color)==0)++first;
    const auto twiceRowCenter=[&](int y) {
     int left=box.left,right=box.right()-1;
     while(host::screen[y*320+left]!=color)++left;
     while(host::screen[y*320+right]!=color)--right;
     return left+right;
    };
    const int twiceOffset=twiceRowCenter(first)-twiceRowCenter(last);
    assert(twiceOffset>=8&&twiceOffset<=20);
   }
   for(int y=box.top;y<box.bottom();y++)for(int x=0;x<box.width;x++)
    assert(left[y*320+box.left+x]==host::screen[y*320+box.right()-1-x]);
  }
 }
}
static void structuredManeuversAreDistinctWithoutLosingDistance() {
 auto f=frame();
 beginDisplay();
 std::vector<decltype(host::screen)> rendered;
 for(const char* turn:{"arrive","waypoint","service_area","toll_gate","tunnel","roundabout",
                       "roundabout_enter","roundabout_exit","uturn","uturn_right","straight","follow","route_exit"}) {
  f.turn=turn;
  paint(f);
  assert(!label("?")&&label("118")&&countdownLabel("28"));
  assert(pixels(6,8,72,70,TFT_BLACK)>100);
  assert(std::find(rendered.begin(),rendered.end(),host::screen)==rendered.end());
  if(f.turn=="route_exit") {
   const auto inkAt=[](int x,int y) {
    const int px=structuredManeuver.left+x*(structuredManeuver.width-1)/100;
    const int py=structuredManeuver.top+y*(structuredManeuver.height-1)/100;
    return host::screen[py*320+px]==TFT_BLACK;
   };
   assert(inkAt(8,50)&&inkAt(40,18)&&inkAt(40,82)); // Ring to the left of the opening.
   assert(!inkAt(64,39)&&!inkAt(64,61));           // Clear space above and below the shaft.
   assert(inkAt(40,50)&&inkAt(86,50));             // Arrow reaches past the ring.
  }
  rendered.push_back(host::screen);
 }
 f.turn="unknown";paint(f);
 assert(label("?")&&label("118")&&host::screen!=rendered.back());
}
int main() {
 structuredSignalDrawsOnlyTheCurrentPhase();
 structuredTurnsHaveFlatStemsAndMirroredOutlines();
 structuredManeuversAreDistinctWithoutLosingDistance();
 structuredRoadKeepsReadableSuffixes();
 recommendedStraightRemainsContinuousTest();
 recommendationBranchesDrawOnceTest();distanceBelongsToManeuverTest();
 commonKilometerDistancesStayProminent();
 geometryAndThemeTest();repaintTest();laneCodesTest();directionSemanticsTest();
 extremeValuesTest();machineEntryTest();basicNavCompatibilityTest();
#if MOTO_BITMAP
 structuredAssetPriorityTest();
 structuredCardDistanceSurvivesWithoutTrafficLight();
 cardSidebarKeepsCommonNumbersLarge();
 structuredCardNativeSizeAndRestoreTest();
 structuredCardSignalUpdatesTest();
 structuredCardExitAndDisconnectTest();
#endif
 std::cout<<"structured renderer geometry/theme/lane/repaint/exit/basic NAV checks passed\n";
}
