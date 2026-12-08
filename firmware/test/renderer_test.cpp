#include "UiRenderer.h"
#include "DisplayFrame.h"
#include "ArrowGeometry.h"
#include "ComboLayout.h"
#include <TFT_eSPI.h>
#include <U8g2_for_TFT_eSPI.h>
#include <cassert>
#include <iostream>
#include <cstdlib>
using namespace moto;
static UnifiedState state() {
 UnifiedState s;s.session="render-test";s.seq=1;s.context=Context::NAV;
 s.nav.turn="left";s.nav.next=25;s.nav.road="黄杨路";s.nav.speed=0;s.nav.limit=80;s.nav.remain=1000;s.nav.time=240;return s;
}
static void roundedLeftRightTest() {
 auto left=arrowGlyph("left"),right=arrowGlyph("right");
 assert(left.hasHead&&right.hasHead&&left.lines.size()==right.lines.size());
 // AMap-like turn: a vertical approach, a gradual elbow and a horizontal
 // outgoing shaft, rather than a single abrupt right-angle joint.
 assert(left.lines.size()>=4);
 assert(left.lines.front().a.x==left.lines.front().b.x);
 assert(left.lines.back().a.y==left.lines.back().b.y);
 for(size_t i=0;i<left.lines.size();i++) {
  const auto &l=left.lines[i],&r=right.lines[i];
  assert(l.a.x+r.a.x==100&&l.b.x+r.b.x==100);
  assert(l.a.y==r.a.y&&l.b.y==r.b.y);
  if(i==0)continue;
  const auto &p=left.lines[i-1];
  assert(p.b.x==l.a.x&&p.b.y==l.a.y);
  double ax=p.b.x-p.a.x,ay=p.b.y-p.a.y,bx=l.b.x-l.a.x,by=l.b.y-l.a.y;
  double cosine=(ax*bx+ay*by)/(std::hypot(ax,ay)*std::hypot(bx,by));
  assert(cosine>=std::sqrt(0.5)); // No joint bends by more than 45 degrees.
 }
 for(size_t i=0;i<3;i++) {
  assert(left.head[i].x+right.head[i].x==100&&left.head[i].y==right.head[i].y);
 }
 assert(left.head[0].x<std::min(left.head[1].x,left.head[2].x));
 assert(right.head[0].x>std::max(right.head[1].x,right.head[2].x));
 assert(left.lines.back().b.x==left.head[1].x);
 assert(std::abs(left.lines.back().a.x-left.lines.back().b.x)>=left.head[1].x-left.head[0].x);
 for(bool night:{false,true})for(const char* direction:{"left","right"}) {
  UiMachine ui;ui.bootFinished();auto s=state();s.night=night;s.nav.turn=direction;
  assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
  auto color=night?TFT_WHITE:TFT_BLACK;
  unsigned ink=0;
  for(int y=7;y<91;y++)for(int x=10;x<104;x++)ink+=host::screen[y*320+x]==color;
  assert(ink>500);
  if(const char* dir=std::getenv("MOTO_ARROW_PREVIEW_DIR"))
   host::save(std::string(dir)+"/nav-"+direction+(night?"-night.ppm":"-day.ppm"));
 }
}
static void navTest() {
 UiMachine ui;ui.bootFinished();auto s=state();assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
 bool large=false;
 for(const auto& d:host::draws)if(d.kind=="text") {
  assert(d.text.find("SPD")==std::string::npos&&d.text.find("LIMIT")==std::string::npos);
  if(d.text.find("25")!=std::string::npos)large=(d.y2-d.y1>=48);
 }
 int first=170,last=-1;
 for(int y=94;y<134;y++)for(int x=8;x<312;x++)if(host::screen[y*320+x]==TFT_BLACK){first=std::min(first,y);last=std::max(last,y);}
 assert(last-first+1>=26); // CJK road strokes occupy a genuinely larger row, not just a larger label box.
 assert(large); // Small default Font4 cannot satisfy the riding-size main distance.
 if(const char* p=std::getenv("MOTO_NAV_PREVIEW"))host::save(p);
}
static void lightTest() {
 UiMachine ui;ui.bootFinished();auto s=state();s.lights={{"left","red",28,0},{"straight","green",16,0},{"right","red",9,0}};
 assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
 std::vector<host::Draw> triangles,lines,circles;
 for(const auto& d:host::draws) {if(d.kind=="triangle")triangles.push_back(d);if(d.kind=="line")lines.push_back(d);if(d.kind=="circle")circles.push_back(d);}
 assert(triangles.size()==3&&circles.size()==3);
 assert(triangles[0].x1<std::min(triangles[0].x2,triangles[0].x3));
 assert(triangles[1].y1<std::min(triangles[1].y2,triangles[1].y3));
 assert(triangles[2].x1>std::max(triangles[2].x2,triangles[2].x3));
 // The turn head must leave a real horizontal shaft (old 12px head on 10px arm fails).
 const auto& t=triangles[0];
 float head=std::abs(t.x1-(t.x2+t.x3)/2.0f),shaft=0;
 for(const auto& l:lines)if(l.x1<106&&l.y1==l.y2)shaft=std::max(shaft,float(std::abs(l.x1-l.x2)));
 assert(head<=shaft);
 // No arrow/head intersects the phase lamp, even in a three-light layout.
 for(size_t i=0;i<3;i++)assert(std::max({triangles[i].y1,triangles[i].y2,triangles[i].y3})<circles[i].y1-circles[i].x2);
 if(const char* p=std::getenv("MOTO_LIGHT_PREVIEW"))host::save(p);
}
static void cacheTest() {
 UiMachine ui;ui.bootFinished();auto s=state();assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);unsigned count=host::pushes;
 renderDisplay(ui,1100,true,false);assert(host::pushes==count); // No repaint of identical presentation.
 s.seq++;s.nav.speed=62;s.nav.limit=60;assert(ui.accept(s,1200));renderDisplay(ui,1200,true,false);assert(host::pushes==count);
 s.seq++;s.nav.next=24;assert(ui.accept(s,1300));renderDisplay(ui,1300,true,false);assert(host::pushes==count+1);
 renderDisplay(ui,7300,true,false);assert(host::pushes==count+2); // Existing six-second watchdog is still visible.
 s.seq++;s.lights={{"route","red",10,0}};assert(ui.accept(s,8000));renderDisplay(ui,8000,true,false);count=host::pushes;
 renderDisplay(ui,8999,true,false);assert(host::pushes==count);
 renderDisplay(ui,9000,true,false);assert(host::pushes==count+1); // Countdown second boundary.
 renderDisplay(ui,11000,true,false);count=host::pushes;
 renderDisplay(ui,11100,true,false);assert(host::pushes==count); // Stale indicator not repeated at 10Hz.
 renderDisplay(ui,13000,true,false);assert(host::pushes==count+1); // Existing five-second light expiry → NAV.
}
static void roadWeightTest() {
 UiMachine ui;ui.bootFinished();auto s=state();ui.accept(s,1000);renderDisplay(ui,1000,true,false);
 auto largePixels=host::screen;unsigned largeInk=0,smallInk=0;
 for(int y=94;y<134;y++)for(int x=8;x<312;x++)largeInk+=host::screen[y*320+x]==TFT_BLACK;
 s.seq++;s.lights={{"route","red",20,0}};ui.accept(s,1000);renderDisplay(ui,1000,true,false);
 for(int y=148;y<170;y++)for(int x=8;x<312;x++)smallInk+=host::screen[y*320+x]==TFT_BLACK;
 TFT_eSPI sink;U8g2_for_TFT_eSPI metrics;metrics.begin(sink);metrics.setFont(u8g2_font_wqy16_t_gb2312);
 int width=metrics.getUTF8Width(s.nav.road.c_str()),smallLeft=(320-width)/2,largeLeft=(320-(width+1)*2)/2;
 for(int y=0;y<20;y++)for(int x=0;x<width;x++)if(host::screen[(148+y)*320+smallLeft+x]==TFT_BLACK) {
  assert(largePixels[(94+y*2)*320+largeLeft+x*2]==TFT_BLACK); // Bold overstrike must not erase original strokes.
 }
 assert(smallInk>0&&largeInk>smallInk*4); // 2x scaling alone is not increased stroke weight.
}
// Reference is rendered far from every edge; it never uses production ascent/origin.
// Comparing two clipped page paths was insufficient to catch missing CJK top rows.
static void completeRoadGlyphTest(bool navigation) {
 for(const char* word:{"黄杨路","学府大道","世纪大道","西安市绕城高速公..."})for(bool night:{false,true}) {
  uint16_t ink=night?TFT_WHITE:TFT_BLACK,bg=night?TFT_BLACK:TFT_WHITE;
  TFT_eSPI sink;TFT_eSprite reference(&sink);reference.createSprite(304,64);reference.fillSprite(bg);
  U8g2_for_TFT_eSPI font;font.begin(reference);font.setFont(u8g2_font_wqy16_t_gb2312);font.setFontMode(1);font.setForegroundColor(ink);
  font.drawUTF8(0,32,word);if(navigation)font.drawUTF8(1,32,word);
  int first=64,last=-1,width=font.getUTF8Width(word)+(navigation?1:0),fullInk=0;
  for(int y=0;y<64;y++)for(int x=0;x<width;x++)if(reference.readPixel(x,y)==ink){first=std::min(first,y);last=std::max(last,y);fullInk++;}
  assert(first>0&&last<63&&last-first+1==16); // Fixtures contain the full 16-row CJK outlines.
  UiMachine ui;ui.bootFinished();auto s=state();s.nav.road=word;s.night=night;
  if(!navigation)s.lights={{"route","red",32,0}};
  assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
  int scale=navigation?2:1,top=navigation?94:148,left=(320-width*scale)/2,actualInk=0;
  for(int y=0;y<18;y++)for(int x=0;x<width;x++)for(int sy=0;sy<scale;sy++)for(int sx=0;sx<scale;sx++) {
   auto actual=host::screen[(top+y*scale+sy)*320+left+x*scale+sx];
   auto expected=reference.readPixel(x,first+y);
   assert(actual==expected); // Includes every top row, descender and ellipsis pixel.
   actualInk+=actual==ink;
  }
  assert(actualInk==fullInk*scale*scale);
 }
}
static void directionsAndCellsTest() {
 UiMachine ui;ui.bootFinished();auto s=state();s.lights={{"left","red",12,0}};
 assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);auto expected=host::screen;
 s.seq++;s.lights[0].direction="route";assert(ui.accept(s,1100));renderDisplay(ui,1100,true,false);assert(host::screen==expected);
 s.seq++;s.lights[0].direction="uturn";assert(ui.accept(s,1200));renderDisplay(ui,1200,true,false);
 bool down=false;for(const auto& d:host::draws)if(d.kind=="triangle")down=d.y1>std::max(d.y2,d.y3);assert(down);
 s.seq++;s.lights[0].direction="unknown";assert(ui.accept(s,1300));renderDisplay(ui,1300,true,false);
 bool question=false;for(const auto& d:host::draws){assert(d.kind!="triangle");if(d.kind=="text"&&d.text=="?")question=true;}assert(question);
 for(bool night:{false,true})for(unsigned count=1;count<=6;count++) {
  s.seq++;s.night=night;s.lights.clear();const char* dirs[]={"left","straight","right","uturn","route","unknown"};
  for(unsigned i=0;i<count;i++)s.lights.push_back({dirs[i],i==1?"green":"red",i==4?-1:3600,0});
  assert(ui.accept(s,2000));renderDisplay(ui,2000,true,false);
  unsigned circles=0;
  for(const auto& d:host::draws) {
   if(d.kind=="circle") {assert(d.x1-d.x2>=0&&d.x1+d.x2<320&&d.y1-d.x2>=0&&d.y1+d.x2<170);
    assert(host::screen[d.y1*320+d.x1]==(circles==1?TFT_GREEN:TFT_RED));circles++;}
   if(d.kind=="triangle") {assert(std::min({d.x1,d.x2,d.x3})>=0&&std::max({d.x1,d.x2,d.x3})<320);assert(std::min({d.y1,d.y2,d.y3})>=0&&std::max({d.y1,d.y2,d.y3})<170);}
   if(d.kind=="text")assert(d.x1>=0&&d.x2<=320&&d.y1>=0&&d.y2<=170);
  }
  assert(circles==count);
 }
}
static void maneuverLayoutTest() {
 std::vector<std::vector<uint16_t>> renders;
 UiMachine ui;ui.bootFinished();auto s=state();
 for(const char* dir:{"left","right","straight","slight_left","slight_right","sharp_left","sharp_right","uturn","keep_left","keep_right","roundabout","unknown"}) {
  s.seq++;s.nav.turn=dir;assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
  if(!renders.empty())for(int y=0;y<170;y++)for(int x=0;x<320;x++)if(y>=94||x>=112)
    assert(host::screen[y*320+x]==renders[0][y*320+x]); // Existing distance, CJK and footer positions/ink unchanged.
  for(const auto& d:host::draws)if(d.kind=="triangle") {
   assert(std::min({d.x1,d.x2,d.x3})>=10&&std::max({d.x1,d.x2,d.x3})<104);
   assert(std::min({d.y1,d.y2,d.y3})>=7&&std::max({d.y1,d.y2,d.y3})<91);
  } else if(d.kind=="line") { // Wide stroke also fits within the existing NAV icon box.
   assert(std::min(d.x1,d.x2)-6>=10&&std::max(d.x1,d.x2)+6<104);
   assert(std::min(d.y1,d.y2)-6>=7&&std::max(d.y1,d.y2)+6<91);
  }
  for(const auto& previous:renders)assert(previous!=host::screen); // All requested symbols are visually distinct.
  renders.push_back(host::screen);
 }
}
static void mobileUnknownCompatibilityTest() {
 for(bool night:{false,true})for(const char* prior:{"left","right","straight"})for(int next:{25,350,1200,-1}) {
  UiMachine ui;ui.bootFinished();auto s=state();s.night=night;s.nav.turn=prior;
  assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);auto old=host::screen;
  s.seq++;s.nav.turn="unknown";s.nav.next=next;s.nav.road="学府大道";
  assert(ui.accept(s,1100));assert(ui.page(1100)==Page::NAV);renderDisplay(ui,1100,true,false);
  assert(host::screen!=old);bool question=false;
  for(const auto& d:host::draws) {
   assert(d.kind!="triangle"&&d.kind!="line");
   if(d.kind=="text") {question|=d.text=="?";assert(d.x1>=0&&d.x2<=320&&d.y1>=0&&d.y2<=170);}
  }
  assert(question);auto unknown=host::screen;auto pushes=host::pushes;
  s.seq++;assert(ui.accept(s,1200));renderDisplay(ui,1200,true,false);
  assert(host::pushes==pushes&&host::screen==unknown);
  s.seq++;s.nav.next=next==25?26:25;s.nav.road="黄杨路";
  assert(ui.accept(s,1300));renderDisplay(ui,1300,true,false);assert(host::screen!=unknown);
  // New publisher session clears any previous direction and retains unknown NAV.
  s.session="mobile-new";s.seq=1;s.nav.next=next;s.nav.road="学府大道";
  assert(ui.accept(s,1400));renderDisplay(ui,1400,true,false);assert(host::screen==unknown);
  s.seq++;s.context=Context::IDLE;assert(ui.accept(s,1500));renderDisplay(ui,1500,true,false);assert(ui.page(1500)==Page::IDLE);
  s.seq++;s.context=Context::NAV;assert(ui.accept(s,1600));renderDisplay(ui,1600,true,false);assert(host::screen==unknown);
 }
}
static int chineseWidth(const std::string& s) {
 TFT_eSPI sink;U8g2_for_TFT_eSPI metrics;metrics.begin(sink);
 metrics.setFont(u8g2_font_wqy16_t_gb2312);metrics.setFontMode(1);
 return metrics.getUTF8Width(s.c_str());
}
// One road line rendered by the real pinned font, compared pixel for pixel with what
// the COMBO page painted. Translation invariant: the ink block is located on both
// sides, so mixed ASCII/CJK baselines are compared correctly, while the block size,
// the centring and every 2x2 pixel still have to match exactly.
static void expectRoadLine(const std::string& text,int top,int left,int bandWidth,bool night,bool bold=true) {
 uint16_t ink=night?TFT_WHITE:TFT_BLACK,bg=night?TFT_BLACK:TFT_WHITE;
 TFT_eSPI sink;TFT_eSprite reference(&sink);reference.createSprite(304,64);reference.fillSprite(bg);
 U8g2_for_TFT_eSPI font;font.begin(reference);font.setFont(u8g2_font_wqy16_t_gb2312);
 font.setFontMode(1);font.setForegroundColor(ink);
 font.drawUTF8(0,32,text.c_str());if(bold)font.drawUTF8(1,32,text.c_str());
 int rx0=304,rx1=-1,ry0=64,ry1=-1;
 for(int y=0;y<64;y++)for(int x=0;x<304;x++)if(reference.readPixel(x,y)==ink) {
  rx0=std::min(rx0,x);rx1=std::max(rx1,x);ry0=std::min(ry0,y);ry1=std::max(ry1,y);}
 assert(rx1>=rx0&&ry1>=ry0);
 const int rw=rx1-rx0+1,rh=ry1-ry0+1;
 // Advance width including the bold overstrike is what the renderer centres on.
 const int advance=font.getUTF8Width(text.c_str())+(bold?1:0);
 assert(advance*2<=bandWidth);  // The fitted line must fit the band it was laid out for.
 int sx0=320,sx1=-1,sy0=170,sy1=-1;
 for(int y=top;y<top+18*2&&y<170;y++)for(int x=left;x<left+bandWidth;x++)
  if(host::screen[y*320+x]==ink) {
   sx0=std::min(sx0,x);sx1=std::max(sx1,x);sy0=std::min(sy0,y);sy1=std::max(sy1,y);}
 assert(sx1>=sx0);
 assert(sx1-sx0+1==rw*2);   // Same ink width: no glyph clipped, none spilled.
 assert(sy1-sy0+1==rh*2);
 assert(std::abs(sx0-(left+(bandWidth-advance*2)/2+rx0*2))<=1);  // Centred in its own band.
 for(int y=0;y<rh;y++)for(int x=0;x<rw;x++)for(int dy=0;dy<2;dy++)for(int dx=0;dx<2;dx++)
  assert(host::screen[(sy0+y*2+dy)*320+sx0+x*2+dx]==reference.readPixel(rx0+x,ry0+y));
}
// Mirrors the renderer's road policy so the test can reproduce the exact bands.
static int comboRoadBands(const std::string& text,int* lefts,int* widths,int* tops,
                          std::vector<std::string>& out) {
 const auto& l=comboLayout;
 if(chineseWidth(text)<=roadSourceWidth(l.roadSingle.width,2)) {
  lefts[0]=l.roadSingle.left;widths[0]=l.roadSingle.width;tops[0]=l.roadSingle.top;
  out={text};return 1;
 }
 int fit[2]={roadSourceWidth(l.roadFirst.width,2),roadSourceWidth(l.roadSecond.width,2)};
 out=layoutUtf8Lines(text,fit,2,[](const std::string& s){return chineseWidth(s);});
 lefts[0]=l.roadFirst.left;widths[0]=l.roadFirst.width;tops[0]=l.roadFirst.top;
 lefts[1]=l.roadSecond.left;widths[1]=l.roadSecond.width;tops[1]=l.roadSecond.top;
 return int(out.size());
}
static void comboRendererTest() {
 const auto& l=comboLayout;
 // Read from the shipped palette, so a colour change cannot silently pass this test.
 constexpr uint16_t DAY_RED=lampDay.red,DAY_GREEN=lampDay.green,DAY_ORANGE=lampDay.orange;
 constexpr uint16_t NIGHT_RED=lampNight.red,NIGHT_GREEN=lampNight.green,NIGHT_ORANGE=lampNight.orange;
 struct Phase { const char* color; int seconds; uint16_t day; uint16_t night; bool dot; int font; };
 const Phase phases[]={
  {"red",18,DAY_RED,NIGHT_RED,false,6},
  {"red",-1,DAY_RED,NIGHT_RED,true,6},       // No seconds: dot + "--", never a made-up 0.
  {"red",108,DAY_RED,NIGHT_RED,false,6},     // Three digits still fit the 88px box.
  {"red",1000,DAY_RED,NIGHT_RED,false,4},    // Four digits take the documented fallback.
  {"green",9,DAY_GREEN,NIGHT_GREEN,false,6},
  {"green",-1,DAY_GREEN,NIGHT_GREEN,false,6},// Auto keeps "--"; colour carries the phase.
  {"yellow",7,DAY_ORANGE,NIGHT_ORANGE,false,6},
  {"yellow",-1,DAY_ORANGE,NIGHT_ORANGE,false,6},
 };
 for(bool night:{false,true})for(const auto& p:phases) {
  UiMachine ui;ui.bootFinished();auto s=state();s.night=night;s.nav.next=120;
  s.lights={{"straight",p.color,p.seconds,0}}; // Auto path: straight lamp, close turn.
  assert(ui.accept(s,1000));assert(ui.page(1000)==Page::COMBO);renderDisplay(ui,1000,true,false);
  const uint16_t phase=night?p.night:p.day;
  const std::string count=p.seconds<0?"--":std::to_string(p.seconds);
  bool digits=false;int digitFont=0;unsigned triangles=0,circles=0;
  int phaseInk=0,phaseInBox=0;
  for(int y=0;y<170;y++)for(int x=0;x<320;x++) {
   if(host::screen[y*320+x]==phase) {
    phaseInk++;
    if(x>=l.countdown.left&&x<l.countdown.right()&&y>=l.countdown.top&&y<l.countdown.bottom())phaseInBox++;
   }
  }
  for(const auto& d:host::draws) {
   if(d.kind=="circle") {
    circles++;
    // Only the no-seconds dot, at its documented place and size.
    assert(p.dot&&d.x1==l.dot.centerX()&&d.y1==l.dot.centerY()&&d.x2==l.dot.width/2);
   }
   if(d.kind=="triangle") {
    triangles++;
    assert(std::min({d.x1,d.x2,d.x3})>=0&&std::max({d.x1,d.x2,d.x3})<320);
   }
   if(d.kind=="text") {
    assert(d.x1>=0&&d.x2<=320&&d.y1>=0&&d.y2<=170);
    if(d.text==count){digits=true;digitFont=d.font;
     assert(d.x1>=l.countdown.left&&d.x2<=l.countdown.right());}
   }
  }
  assert(digits);
  assert(digitFont==p.font);                 // 3 digits stay Font6, 4 fall back to Font4.
  for(const auto& d:host::draws)if(d.kind=="text"&&d.text==count)
   assert(d.y2-d.y1>=(digitFont==6?48:26));
  assert(circles==(p.dot?1u:0u));            // Dot only when the seconds are missing.
  assert(triangles==2);                      // Maneuver + the Auto straight cue.
  assert(phaseInk>(p.seconds<0?40:200));     // Seconds really use the phase colour.
  assert(phaseInk<1200);               // No solid block: the old one was 2992px2.
  assert(phaseInBox==phaseInk);              // Phase colour never leaves the lamp box.
 }
 // Auto-only straight cue: small, inside its own box, above the seconds, and always
 // smaller than the maneuver.
 {
  UiMachine ui;ui.bootFinished();auto s=state();s.lights={{"straight","red",18,0}};
  assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
  unsigned cueHeads=0,maneuverHeads=0;
  for(const auto& d:host::draws)if(d.kind=="triangle") {
   const int h=std::max({d.y1,d.y2,d.y3})-std::min({d.y1,d.y2,d.y3});
   if(d.x1>=l.cue.left&&d.x2<=l.cue.right()&&d.y1>=l.cue.top&&d.y3<=l.cue.bottom()+1&&h<=l.cue.height)cueHeads++;
   else maneuverHeads++;
  }
  assert(cueHeads==1&&maneuverHeads==1);
 }
 // Trip footer: present on COMBO and pixel-identical to the NAV footer.
 {
  UiMachine ui;ui.bootFinished();auto s=state();
  assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);auto nav=host::screen;
  s.seq++;s.lights={{"straight","red",18,0}};assert(ui.accept(s,1100));renderDisplay(ui,1100,true,false);
  for(int y=l.footerY-1;y<170;y++)for(int x=0;x<320;x++)
   assert(host::screen[y*320+x]==nav[y*320+x]);
  int ink=0;for(int y=l.footerY;y<170;y++)for(int x=0;x<320;x++)ink+=host::screen[y*320+x]==TFT_DARKGREY;
  assert(ink>50);
 }
 // Single-line road keeps the NAV position; a long road staggers above the footer.
 for(const char* word:{"黄杨路","嵩山南路","沙坪坝站西路","金开大道西段","重庆市渝北区金开大道西段"}) {
  for(bool night:{false,true}) {
   UiMachine ui;ui.bootFinished();auto s=state();s.night=night;s.nav.next=120;s.nav.road=word;
   s.lights={{"straight","red",32,0}};assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
   std::vector<std::string> lines;int lefts[2]={0,0},widths[2]={0,0},tops[2]={0,0};
   const int count=comboRoadBands(word,lefts,widths,tops,lines);
   assert(count>=1&&count<=2);
   std::string joined;for(const auto& line:lines)joined+=line;
   assert(joined==word); // 12 CJK glyphs fit in two bands, nothing dropped.
   for(int i=0;i<count;i++)expectRoadLine(lines[i],tops[i],lefts[i],widths[i],night);
  }
 }
 // The two reviewed mixed-script reproductions stay inside their own bands.
 for(const char* word:{"G5011沪渝高速重庆市渝北区金开大道西段",
                       "G5011S010101重庆市渝北区金开大道西段"}) {
  UiMachine ui;ui.bootFinished();auto s=state();s.nav.next=120;s.nav.road=word;
  s.lights={{"straight","red",18,0}};assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);
  std::vector<std::string> lines;int lefts[2]={0,0},widths[2]={0,0},tops[2]={0,0};
  const int count=comboRoadBands(word,lefts,widths,tops,lines);
  assert(count==2);
  for(int i=0;i<count;i++) {
   assert(chineseWidth(lines[i])<=widths[i]); // The regression: 159/191 into 151.
   expectRoadLine(lines[i],tops[i],lefts[i],widths[i],false);
  }
  assert(lines[1].size()>3&&lines[1].substr(lines[1].size()-3)=="...");
 }
 // Cache: only visible changes repaint.
 UiMachine ui;ui.bootFinished();auto s=state();s.nav.next=140;s.lights={{"straight","red",32,0}};
 assert(ui.accept(s,1000));renderDisplay(ui,1000,true,false);auto pushes=host::pushes;
 renderDisplay(ui,1100,true,false);assert(host::pushes==pushes);
 // Footer-only update must repaint: the COMBO footer is a live NAV field.
 s.seq++;s.nav.remain=3000;s.nav.time=500;assert(ui.accept(s,1200));renderDisplay(ui,1200,true,false);
 assert(host::pushes==pushes+1);
 s.seq++;s.lights[0].color="green";assert(ui.accept(s,1300));renderDisplay(ui,1300,true,false);
 assert(host::pushes==pushes+2&&ui.page(1300)==Page::COMBO);
 s.seq++;s.lights[0].seconds=31;assert(ui.accept(s,1400));renderDisplay(ui,1400,true,false);
 assert(host::pushes==pushes+3);
 // A change that only touches the ellipsised tail renders identically and must not push.
 {
  UiMachine tail;tail.bootFinished();auto t=state();t.nav.next=140;t.nav.road="重庆市渝北区金开大道西段延长线甲";
  t.lights={{"straight","red",32,0}};assert(tail.accept(t,1000));renderDisplay(tail,1000,true,false);
  auto first=host::screen;auto before=host::pushes;
  t.seq++;t.nav.road="重庆市渝北区金开大道西段延长线乙";assert(tail.accept(t,1100));
  renderDisplay(tail,1100,true,false);
  assert(host::pushes==before&&host::screen==first);
  // A change inside the visible prefix must still repaint.
  t.seq++;t.nav.road="重庆市渝北区金开大道南段延长线甲";assert(tail.accept(t,1200));
  renderDisplay(tail,1200,true,false);
  assert(host::pushes==before+1&&host::screen!=first);
 }
}
int main(int argc,char** argv) {
 beginDisplay();std::string group=argc>1?argv[1]:"all";
 if(group=="amap"||group=="all")roundedLeftRightTest();
 if(group=="nav"||group=="all")navTest();
 if(group=="light"||group=="all")lightTest();
 if(group=="cache"||group=="all")cacheTest();
 if(group=="directions"||group=="all")directionsAndCellsTest();
 if(group=="maneuvers"||group=="all")maneuverLayoutTest();
 if(group=="combo"||group=="all")comboRendererTest();
 if(group=="mobile"||group=="all")mobileUnknownCompatibilityTest();
 if(group=="road"||group=="all")roadWeightTest();
 if(group=="cjk-nav"||group=="all")completeRoadGlyphTest(true);
 if(group=="cjk-light"||group=="all")completeRoadGlyphTest(false);
 std::cout<<"renderer "<<group<<" checks passed\n";
}
