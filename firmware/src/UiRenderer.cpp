#include "UiRenderer.h"
#include "LightLayout.h"
#include "ArrowGeometry.h"
#include "ComboLayout.h"
#include "DisplayFrame.h"
#include "StructuredGuidanceLayout.h"
#if MOTO_BITMAP
#include "VisualAssetView.h"
#endif
#include <Arduino.h>
#include <TFT_eSPI.h>
#include <U8g2_for_TFT_eSPI.h>
#include <algorithm>
#include <cmath>
namespace moto {
static TFT_eSPI tft;
static TFT_eSprite canvas(&tft),roadCanvas(&tft);
static U8g2_for_TFT_eSPI chinese;
static uint16_t bg,ink,muted;
static constexpr int ROAD_PADDING=2;
static constexpr int COMPACT_ROAD_NUMERATOR=3;
static constexpr int COMPACT_ROAD_DENOMINATOR=2;
// Coloured countdown palette lives in ComboLayout.h: phase classification is unchanged,
// only the ink that expresses it is theme-specific (vivid on white, dimmed on black).
// One COMBO road, already fitted to the bands it will be drawn in.
struct ComboRoad{std::vector<std::string> lines;bool staggered=false;};
static int roadGlyphHeight=0,roadBaseline=0;
static bool painted=false;
static DisplayFrame previous;
static bool previousCompactRoad=false;
#if MOTO_BITMAP
static const VisualBitmap* visualBitmap=nullptr;
static const VisualBitmap* visualCard=nullptr;
static uint64_t previousAssetKey=0;
void setVisualAsset(const VisualBitmap* a){visualBitmap=a;}
void setVisualCard(const VisualBitmap* a){visualCard=a;}
static void bitmap(const VisualBitmap& a){
 #ifdef ARDUINO
 auto started=micros();
#endif
 int edge=80,left=17,top=9;
 for(int y=0;y<edge;y++)for(int x=0;x<edge;x++){
  unsigned v=visualAssetPixel(a,x*a.width/edge,y*a.height/edge);
  if(v)canvas.drawPixel(left+x,top+y,v==1?ink:v==2?muted:TFT_ORANGE);
 }
#ifdef ARDUINO
 Serial.printf("ASSET blit_us=%lu id=%u\n",(unsigned long)(micros()-started),a.id);
#endif
}
// The large guidance card is a 206x170, full-panel-height asset. Until now every
// asset went through bitmap() above, which is the 80x80 manoeuvre slot, so a
// committed card was drawn as a thumbnail where the turn arrow belongs. Blit it
// 1:1 at the origin instead, and take the colours from the asset's own 4-entry
// palette: DEFINE_V2 carries it and the receiver already stores it, but the icon
// path ignores it and re-maps indices to ink/muted/orange. That re-map is right
// for a single-colour manoeuvre glyph and wrong for a card (asphalt #232328 would
// land on grey, grass #78C57B on the theme background).
static void cardBlit(const VisualBitmap& a){
 #ifdef ARDUINO
 auto started=micros();
 #endif
 // An all-zero palette means the DEFINE did not carry one; fall back to the icon
 // roles rather than painting the whole card black.
 const bool usePal=a.indexed&&(a.palette[0]|a.palette[1]|a.palette[2]|a.palette[3])!=0;
 for(int y=0;y<a.height&&y<170;y++){
  int x=0;
  while(x<a.width&&x<320){
   unsigned v=visualAssetPixel(a,x,y)&3;
   int run=1;
   while(x+run<a.width&&x+run<320&&(visualAssetPixel(a,x+run,y)&3)==v)run++;
   canvas.fillRect(x,y,run,1,usePal?a.palette[v]:(v==1?ink:v==2?muted:v==3?TFT_ORANGE:bg));
   x+=run;
  }
 }
 #ifdef ARDUINO
 Serial.printf("ASSET card_us=%lu id=%u %ux%u pal=%04x,%04x,%04x,%04x\n",
   (unsigned long)(micros()-started),a.id,a.width,a.height,
   a.palette[0],a.palette[1],a.palette[2],a.palette[3]);
 #endif
}
#endif
static void text(const std::string& value,int x,int y,int font,uint16_t color) {
 canvas.setTextSize(1);canvas.setTextColor(color,bg);canvas.drawString(value.c_str(),x,y,font);
}
// Draws one already-fitted road line. Separated from fitting so the COMBO page can
// hand over its own wrapped lines without a second glyph path.
static void roadRun(const std::string& clipped,int top,int scale,bool bold,int regionLeft,int regionWidth,
                    uint16_t color,int scaleDenominator=1) {
 roadCanvas.fillSprite(bg);chinese.setForegroundColor(color);chinese.setBackgroundColor(bg);
 chinese.drawUTF8(0,roadBaseline,clipped.c_str());
 if(bold)chinese.drawUTF8(1,roadBaseline,clipped.c_str());
 auto scaled=[&](int coordinate){return coordinate*scale/scaleDenominator;};
 int width=std::min((regionWidth-16)*scaleDenominator/scale,int(chinese.getUTF8Width(clipped.c_str()))+(bold?1:0));
 int left=regionLeft+(regionWidth-scaled(width))/2;
 for(int y=0;y<roadGlyphHeight;y++)for(int x=0;x<width;x++) {
  auto pixel=roadCanvas.readPixel(x,y+ROAD_PADDING);
  if(pixel!=bg)canvas.fillRect(left+scaled(x),top+scaled(y),scaled(x+1)-scaled(x),scaled(y+1)-scaled(y),pixel);
 }
}
static void roadRun(const std::string& clipped,int top,int scale,bool bold,int regionLeft,int regionWidth) {
 roadRun(clipped,top,scale,bold,regionLeft,regionWidth,ink);
}
static void road(const std::string& value,int top,int scale,bool bold,int regionLeft=0,int regionWidth=320) {
 // Same pinned 16px GB2312 glyphs; integer 2x makes normal NAV roads 32px.
 // No smaller font for normal names. Overlong labels are UTF-8 clipped with dots.
 int sourceWidth=((regionWidth-16)/scale)-(bold?1:0);
 roadRun(fitUtf8Text(value,sourceWidth,[](const std::string& s){return chinese.getUTF8Width(s.c_str());}),
   top,scale,bold,regionLeft,regionWidth);
}
static void road(const std::string& value,int top,int scale,bool bold,int regionLeft,int regionWidth,uint16_t color) {
 int sourceWidth=((regionWidth-16)/scale)-(bold?1:0);
 roadRun(fitUtf8Text(value,sourceWidth,[](const std::string& s){return chinese.getUTF8Width(s.c_str());}),
   top,scale,bold,regionLeft,regionWidth,color);
}
// Distance keeps the NAV type size while it fits, then falls back explicitly instead
// of pushing glyphs into the lamp module. The band is sized so the protocol maximum
// (100000000 m -> "100000.0 km") still fits at Font2.
static int distanceFont(const std::string& value,const std::string& unit,int width) {
 const int gap=unit.empty()?0:8,unitWidth=canvas.textWidth(unit.c_str(),4);
 for(int font:{6,4,2})if(canvas.textWidth(value.c_str(),font)+gap+unitWidth<=width)return font;
 return 2;
}
// Shared by NAV and COMBO: the COMBO band is only narrower, the type size is not.
static void distance(const std::string& value,const std::string& unit,const ComboBox& box) {
 int gap=unit.empty()?0:8,unitWidth=canvas.textWidth(unit.c_str(),4);
 int font=distanceFont(value,unit,box.width);
 int numberWidth=canvas.textWidth(value.c_str(),font),left=box.left+(box.width-numberWidth-gap-unitWidth)/2;
 int top=box.top+(48-canvas.fontHeight(font))/2;
 text(value,left,top,font,ink);
 text(unit,left+numberWidth+gap,top+canvas.fontHeight(font)-canvas.fontHeight(4),4,ink);
}
// Trip footer. NAV and COMBO share one implementation so the COMBO dwell view can
// never drift from the NAV position, type size or missing-value rules.
static void footer(const DisplayFrame& f) {
#if MOTO_E1
 if(f.remain!="--")
#endif
 text(f.remain,comboLayout.footerLeft,comboLayout.footerY,canvas.textWidth(f.remain.c_str(),4)<=145?4:2,muted);
 int durationFont=canvas.textWidth(f.duration.c_str(),4)<=145?4:2;
#if MOTO_E1
 if(f.duration!="--")
#endif
 text(f.duration,comboLayout.footerRight-canvas.textWidth(f.duration.c_str(),durationFont),comboLayout.footerY,
   durationFont,muted);
}
// Lays the COMBO road out against the real font: one line at the NAV position when it
// fits, otherwise two staggered lines that stay above the footer. Each band is
// measured on its own, so a mixed ASCII/CJK name can never be cut by a width the
// layout did not check.
static ComboRoad comboRoad(const std::string& road) {
 // Same empty-label fallback as the NAV page in this build: E1 shows the CJK shell
 // status, the Auto product keeps the historical "--".
#if MOTO_E1
 auto text=road.empty()?"导航中":road;
#else
 auto text=road.empty()?"--":road;
#endif
 auto measure=[](const std::string& s){return chinese.getUTF8Width(s.c_str());};
 int single=roadSourceWidth(comboLayout.roadSingle.width,2);
 if(measure(text)<=single)return {{text},false};
 int widths[2]={roadSourceWidth(comboLayout.roadFirst.width,2),
                roadSourceWidth(comboLayout.roadSecond.width,2)};
 auto lines=layoutUtf8Lines(text,widths,2,measure);
 if(lines.empty())return {{fitUtf8Text(text,single,measure)},false};  // Degenerate: stay on one line.
 return {lines,true};
}
static void arrow(const std::string& direction,int left,int top,int width,int height,uint16_t color) {
 auto glyph=arrowGlyph(direction);
 auto x=[&](int u){return left+u*(width-1)/100;};auto y=[&](int v){return top+v*(height-1)/100;};
 if(glyph.unknown) {
  int size=height>=64?2:1;canvas.setTextSize(size);canvas.setTextColor(muted,bg);
  canvas.drawCentreString("?",left+width/2,top+(height-canvas.fontHeight(4))/2,4);canvas.setTextSize(1);return;
 }
 if(glyph.arrive) {
  canvas.drawWideLine(x(24),y(15),x(24),y(90),std::max(3,std::min(width,height)/10),color,bg);
  canvas.fillRect(x(24),y(15),x(80)-x(24),y(43)-y(15),color);return;
 }
 float stroke=std::max(3.0f,std::min(width,height)*0.12f);
 for(const auto& line:glyph.lines)canvas.drawWideLine(x(line.a.x),y(line.a.y),x(line.b.x),y(line.b.y),stroke,color,bg);
 if(glyph.hasHead)canvas.fillTriangle(x(glyph.head[0].x),y(glyph.head[0].y),x(glyph.head[1].x),y(glyph.head[1].y),x(glyph.head[2].x),y(glyph.head[2].y),color);
}
static void arrow(const std::string& direction,int left,int top,int width,int height) {
 arrow(direction,left,top,width,height,ink);
}
static void structuredArrow(const std::string& direction) {
 const auto& box=structuredManeuver;
 const auto outline=structuredManeuverOutline(direction);
 if(outline.points.size()==0) {
  arrow(direction,box.left,box.top,box.width,box.height);
  return;
 }
 std::vector<float> intersections;
 intersections.reserve(outline.points.size());
 for(int row=0;row<box.height;row++) {
  intersections.clear();
  const float y=(row+0.5f)*100/box.height;
  auto previous=*(outline.points.end()-1);
  for(const auto& point:outline.points) {
   // Count a shared vertex once by using a half-open interval.
   if((previous.y>y)!=(point.y>y)) {
    const float x=previous.x+(point.x-previous.x)*(y-previous.y)/(point.y-previous.y);
    intersections.push_back(x);
   }
   previous=point;
  }
  std::sort(intersections.begin(),intersections.end());
  for(size_t i=0;i+1<intersections.size();i+=2) {
   const int start=std::ceil(intersections[i]*box.width/100-0.5f);
   const int end=std::ceil(intersections[i+1]*box.width/100-0.5f);
   const int width=end-start;
   if(width>0) {
    // Mirror the finished pixel run so both sides retain exactly the same weight.
    const int left=outline.mirrored?box.right()-end:box.left+start;
    canvas.drawFastHLine(left,box.top+row,width,ink);
   }
  }
 }
}
// Fit both number and unit before drawing, including maximum protocol distances.
static void structuredValue(const std::string& value,const std::string& unit,const ComboBox& box,
 uint16_t valueColor,uint16_t unitColor,uint16_t ground) {
 int numberFont=2,unitFont=2,gap=unit.empty()?0:5;
 for(int font:{6,4,2}) {
  int candidateUnit=font==6?4:2;
  if(canvas.textWidth(value.c_str(),font)+gap+canvas.textWidth(unit.c_str(),candidateUnit)<=box.width) {
   numberFont=font;unitFont=candidateUnit;break;
  }
 }
 int numberWidth=canvas.textWidth(value.c_str(),numberFont);
 int unitWidth=canvas.textWidth(unit.c_str(),unitFont);
 int left=box.left+(box.width-numberWidth-gap-unitWidth)/2;
 int top=box.top+(box.height-canvas.fontHeight(numberFont))/2;
 canvas.setTextColor(valueColor,ground);
 canvas.drawString(value.c_str(),left,top,numberFont);
 canvas.setTextColor(unitColor,ground);
 canvas.drawString(unit.c_str(),left+numberWidth+gap,
   top+canvas.fontHeight(numberFont)-canvas.fontHeight(unitFont),unitFont);
}
static void structuredLaneComponent(unsigned component,unsigned components,const ComboBox& box,uint16_t color) {
 auto glyph=laneBranchGlyph(component,components);
 auto x=[&](int u){return box.left+u*(box.width-1)/100;};
 auto y=[&](int v){return box.top+v*(box.height-1)/100;};
 float stroke=std::max(2.0f,std::min(box.width,box.height)*0.09f);
 for(const auto& line:glyph.lines)
  canvas.drawWideLine(x(line.a.x),y(line.a.y),x(line.b.x),y(line.b.y),stroke,color,bg);
 canvas.fillTriangle(x(glyph.head[0].x),y(glyph.head[0].y),x(glyph.head[1].x),y(glyph.head[1].y),
   x(glyph.head[2].x),y(glyph.head[2].y),color);
}
static void structuredLaneBand(const DisplayFrame& f) {
 const size_t count=std::min(size_t(8),f.lanes.size());
 for(size_t i=0;i<count;i++) {
  const auto& lane=f.lanes[i];
  int left=structuredLanes.left+int(i)*structuredLanes.width/int(count);
  int right=structuredLanes.left+int(i+1)*structuredLanes.width/int(count);
  int width=std::min(36,right-left-2);
  ComboBox box{left+(right-left-width)/2,134,width,32};
  unsigned components=laneComponents(lane.back);
  if(!components) {
   canvas.setTextColor(muted,bg);
   canvas.drawCentreString(lane.back==23?"VAR":"?",(left+right)/2,142,lane.back==23?1:4);
   continue;
  }
  unsigned recommended=recommendedLaneComponents(lane.back,lane.front);
  for(unsigned component:{laneStraight,laneLeft,laneRight,laneLeftUTurn,laneRightUTurn})
   if((components&component)&&!(recommended&component))
    structuredLaneComponent(component,components,box,muted);
  // Selected branches are painted once, after unselected strokes near the junction.
  for(unsigned component:{laneStraight,laneLeft,laneRight,laneLeftUTurn,laneRightUTurn})
   if(recommended&component)structuredLaneComponent(component,components,box,TFT_ORANGE);
  const int center=box.left+50*(box.width-1)/100;
  const int junction=box.top+60*(box.height-1)/100;
  const int bottom=box.top+94*(box.height-1)/100;
  canvas.drawWideLine(center,junction,center,bottom,
    std::max(2.0f,std::min(box.width,box.height)*0.09f),recommended?TFT_ORANGE:muted,bg);
  if(recommended) {
   const int markerWidth=std::min(24,right-left-6);
   canvas.fillRect((left+right-markerWidth)/2,structuredLanes.bottom()-4,markerWidth,3,TFT_ORANGE);
  }
 }
}
static bool structuredSignal(const DisplayFrame& f,const ComboBox& lampBox,const ComboBox& countdown) {
 if(f.lights.empty())return false;
 const auto& light=f.lights.front();
 if(light.stale)return false;
 if(light.color!="red"&&light.color!="yellow"&&light.color!="green")return false;
 const auto& lamp=f.night?lampNight:lampDay;
 const uint16_t activeColor=light.color=="red"?lamp.red:light.color=="yellow"?lamp.orange:lamp.green;
 canvas.fillCircle(lampBox.centerX(),lampBox.centerY(),lampBox.width/2,activeColor);
 if(light.seconds>=0)structuredValue(std::to_string(light.seconds),"s",countdown,
   TFT_WHITE,structuredStripUnit,structuredStripGround);
 return true;
}
#if MOTO_BITMAP
static std::vector<std::string> cardRoadLines(const std::string& name) {
 if(name.empty()||name=="--")return {};
 const int width=roadSourceWidth(structuredCardSidebarWidth,1);
 auto measure=[](const std::string& text){return chinese.getUTF8Width(text.c_str());};
 if(measure(name)<=width)return {name};
 const auto split=name.find(' ');
 if(split!=std::string::npos) {
  const auto second=name.find_first_not_of(' ',split);
  if(second!=std::string::npos) {
   auto firstLine=name.substr(0,split),secondLine=name.substr(second);
   if(!firstLine.empty()&&measure(firstLine)<=width&&measure(secondLine)<=width)
    return {std::move(firstLine),std::move(secondLine)};
  }
 }
 const int widths[]={width,width};
 return layoutUtf8Lines(name,widths,2,measure);
}
static void structuredCardSidebar(const DisplayFrame& f) {
 canvas.fillRect(structuredCardWidth,0,structuredCardSidebarWidth,170,structuredStripGround);
 const bool signalVisible=structuredSignal(f,cardSignalLamp,cardSignalCountdown);
 const bool distanceVisible=!f.nextValue.empty()&&f.nextValue!="--";
 if(distanceVisible)structuredValue(f.nextValue,f.nextUnit,cardManeuverDistance,TFT_WHITE,structuredStripUnit,structuredStripGround);
 const auto lines=cardRoadLines(f.road);
 if(!lines.empty()) {
  const int roadCenter=distanceVisible?(cardRoadTop+cardSidebarDivider.top)/2:cardSidebarDivider.top/2;
  const int roadHeight=roadGlyphHeight+(int(lines.size())-1)*cardRoadLineSpacing;
  int top=roadCenter-roadHeight/2;
  for(const auto& line:lines) {
   roadRun(line,top,1,true,structuredCardWidth,structuredCardSidebarWidth,cardRoadInk);
   top+=cardRoadLineSpacing;
  }
 }
 if(signalVisible&&(distanceVisible||!lines.empty()))
  canvas.drawFastHLine(cardSidebarDivider.left,cardSidebarDivider.top,cardSidebarDivider.width,cardSidebarDividerInk);
}
#endif
static void structuredNav(const DisplayFrame& f,bool compactRoad) {
 structuredArrow(f.turn);
 structuredValue(f.nextValue,f.nextUnit,structuredDistance,ink,muted,bg);
 const int scale=compactRoad?COMPACT_ROAD_NUMERATOR:2;
 const int denominator=compactRoad?COMPACT_ROAD_DENOMINATOR:1;
 const int top=structuredRoad.top+(compactRoad?(structuredRoad.height-roadGlyphHeight*scale/denominator)/2:0);
 roadRun(f.road,top,scale,true,structuredRoad.left,structuredRoad.width,ink,denominator);
 if(!f.lanes.empty())structuredLaneBand(f);
 else {
  canvas.drawFastHLine(8,136,structuredNavWidth-16,muted);
  int remainFont=canvas.textWidth(f.remain.c_str(),4)<=92?4:2;
  int durationFont=canvas.textWidth(f.duration.c_str(),4)<=92?4:2;
  if(f.remain!="--")text(f.remain,8,141,remainFont,muted);
  if(f.duration!="--")text(f.duration,structuredNavWidth-8-canvas.textWidth(f.duration.c_str(),durationFont),141,durationFont,muted);
 }
 canvas.fillRect(structuredNavWidth,0,320-structuredNavWidth,170,structuredStripGround);
 structuredSignal(f,structuredLamp,structuredCountdown);
}
void beginDisplay() {
 pinMode(15,OUTPUT);digitalWrite(15,HIGH); // Existing panel power gate; unchanged.
 tft.init();tft.setRotation(1);tft.fillScreen(TFT_BLACK);
 pinMode(TFT_BL,OUTPUT);digitalWrite(TFT_BL,HIGH); // Production/demo retain full-on DC.
 canvas.setColorDepth(16);canvas.createSprite(320,170);
 roadCanvas.setColorDepth(16);
 chinese.begin(roadCanvas);chinese.setFont(u8g2_font_wqy16_t_gb2312);chinese.setFontMode(1);
 // getFontAscent() is Latin capital-A ascent (11), not the CJK extent (14).
 // Use the entire font bounding box, pad both edges, then remove that padding
 // while copying. Both scales retain their existing page top/horizontal origin.
 const auto& metrics=chinese.u8g2.font_info;
 roadGlyphHeight=metrics.max_char_height;
 roadBaseline=roadGlyphHeight+metrics.y_offset+ROAD_PADDING;
 roadCanvas.createSprite(304,roadGlyphHeight+ROAD_PADDING*2);painted=false;
}
void renderDisplay(const UiMachine& ui,uint32_t now,bool connected,bool demo) {
 auto f=displayFrame(ui,now,connected,demo);
#if MOTO_BITMAP
 const bool cardUp=visualCard&&!visualCard->bytes.empty()&&connected&&f.page==Page::NAV;
#else
 constexpr bool cardUp=false;
#endif
 auto measureRoad=[](const std::string& name){return chinese.getUTF8Width(name.c_str());};
 bool compactRoad=false;
 if(f.page==Page::NAV&&f.structured&&!cardUp) {
  if(f.road.empty())f.road="导航中";
  compactRoad=measureRoad(f.road)>roadSourceWidth(structuredRoad.width,2);
  // Measure the full name before clipping so the static, smaller line can keep its suffix.
  if(compactRoad) {
   const int compactWidth=(structuredRoad.width-16)*COMPACT_ROAD_DENOMINATOR/COMPACT_ROAD_NUMERATOR-1;
   f.road=fitUtf8Text(f.road,compactWidth,measureRoad);
  }
 } else if((f.page==Page::NAV||f.page==Page::LIGHT)&&!cardUp&&!f.road.empty()) {
  f.road=fitUtf8Text(f.road,f.page==Page::NAV?151:304,measureRoad);
 }
 // Lay the COMBO road out before the cache comparison and keep only what is painted.
 // A road that changes beyond the visible ellipsis then compares equal and does not
 // trigger a repaint whose result would be pixel-identical anyway.
 ComboRoad comboRoadLines;
 if(f.page==Page::COMBO) {
  comboRoadLines=comboRoad(f.road);
  std::string visible;
  for(const auto& line:comboRoadLines.lines)visible+=line;
  f.road=visible.empty()?std::string("--"):visible;
 }
 // Re-evaluate existing timeout/countdown rules at the existing 100ms cadence,
 // but only paint/push when displayed values, phase, theme or validity change.
 const bool sameFrame=painted&&f==previous&&compactRoad==previousCompactRoad;
 #if MOTO_BITMAP
 uint64_t assetKey=0;
 bool neutralCombo=false;
#if MOTO_E1
 neutralCombo=f.page==Page::COMBO&&f.lights.size()==1&&f.lights.front().direction=="unknown";
#endif
 // A leased 206x170 card replaces left-side NAV content at native size.
 // The right-hand strip keeps the road, distance and independent signal visible.
 bool overlay=!(f.page==Page::NAV&&f.structured)&&!cardUp&&visualOverlayEligible(f.page,connected,visualBitmap,neutralCombo);
 if(cardUp)assetKey=(uint64_t(1)<<63)|(uint64_t(visualCard->session)<<16)|visualCard->id;
 else if(overlay)assetKey=(uint64_t(visualBitmap->session)<<16)|visualBitmap->id;
 if(sameFrame&&assetKey==previousAssetKey)return;
#else
 if(sameFrame)return;
#endif
 bg=f.night?TFT_BLACK:TFT_WHITE;ink=f.night?TFT_WHITE:TFT_BLACK;muted=TFT_DARKGREY;
 canvas.fillSprite(bg);
#if MOTO_BITMAP
 if(cardUp){cardBlit(*visualCard);if(f.structured)structuredCardSidebar(f);}else
#endif
 if(f.page==Page::BOOT)text("MOTO NAV",20,45,4,ink);
 else if(f.page==Page::IDLE) {
  text("MOTO NAV",20,36,4,ink);text(f.connected?"Waiting for navigation":"Waiting for K40 BLE",20,88,2,muted);
 } else if(f.page==Page::NAV&&f.structured) {
  structuredNav(f,compactRoad);
 } else if(f.page==Page::NAV) {
#if MOTO_BITMAP
  if(overlay)bitmap(*visualBitmap);else
#endif
  arrow(f.turn,10,7,94,84);
  distance(f.nextValue,f.nextUnit,ComboBox{112,17,200,48});
#if MOTO_E1
  road(f.road.empty()?"导航中":f.road,94,2,true);
#else
  road(f.road,94,2,true);
#endif
  canvas.drawFastHLine(8,comboLayout.dividerY,304,muted);
  footer(f);
 } else if(f.page==Page::COMBO) {
  // WB-TRIAL-06 revision: NAV shell + coloured countdown + persistent trip footer.
  // One code path for the Auto single-light case and the E1 unknown-direction
  // candidate; only the phase palette and the small cue differ between them.
  const auto& light=f.lights.front();
#if MOTO_E1
  const bool neutral=light.direction=="unknown";
  const bool pass=neutral&&light.color=="green"&&light.seconds<0;
#else
  const bool neutral=false;
  const bool pass=false;
#endif
  const LampPalette& lamp=f.night?lampNight:lampDay;
  // Phase classification is unchanged: an E1 candidate only ever proves RED or GREEN.
  uint16_t phase=light.color=="red"?lamp.red:light.color=="yellow"?lamp.orange:lamp.green;
#if MOTO_E1
  if(neutral&&light.color!="red")phase=lamp.green;
#endif
#if MOTO_BITMAP
  if(overlay)bitmap(*visualBitmap);else
#endif
  arrow(f.turn,comboLayout.arrow.left,comboLayout.arrow.top,comboLayout.arrow.width,comboLayout.arrow.height);
  distance(f.nextValue,f.nextUnit,comboLayout.distance);
  // Road lines were fitted above: one line keeps the NAV position, two lines stagger
  // above the footer. No line is ever drawn wider than the band it was fitted to.
  for(size_t i=0;i<comboRoadLines.lines.size();i++) {
   const ComboBox& box=!comboRoadLines.staggered?comboLayout.roadSingle:
     (i==0?comboLayout.roadFirst:comboLayout.roadSecond);
   roadRun(comboRoadLines.lines[i],box.top,2,true,box.left,box.width);
  }
  canvas.drawFastHLine(8,comboRoadLines.staggered?comboLayout.dividerStaggeredY:comboLayout.dividerY,304,muted);
  footer(f);
  // Auto only, and only when the lamp direction is a proven straight: a marker far
  // smaller than the maneuver, sitting above the seconds. It claims the lamp's own
  // direction, never a control relation with the upcoming turn. An E1 unknown
  // candidate has no direction and therefore shows nothing.
  if(!neutral&&light.direction=="straight")
   arrow("straight",comboLayout.cue.left,comboLayout.cue.top,comboLayout.cue.width,comboLayout.cue.height);
  // Seconds carry the phase through colour: no solid phase block, no label.
  if(pass)
   road("通行",comboLayout.countdown.top+(comboLayout.countdown.height-2*roadGlyphHeight)/2,2,true,
     comboLayout.countdown.left,comboLayout.countdown.width,phase);
  else {
   auto count=light.seconds<0?std::string("--"):std::to_string(light.seconds);
   // Three digits stay Font6 (81 <= 84); four fall back to Font4 rather than overflow.
   int font=canvas.textWidth(count.c_str(),6)<=comboLayout.countdown.width-4?6:4;
   // A phase dot only supplements a missing number; it never sits beside real digits.
   if(light.seconds<0&&light.color=="red")
    canvas.fillCircle(comboLayout.dot.centerX(),comboLayout.dot.centerY(),comboLayout.dot.width/2,lamp.red);
   canvas.setTextColor(phase,bg);
   canvas.drawCentreString(count.c_str(),comboLayout.countdown.centerX(),
     comboLayout.countdown.top+(comboLayout.countdown.height-canvas.fontHeight(font))/2,font);
  }
  if(light.stale)text("STALE",14,4,1,muted);
 } else if(f.page==Page::LIGHT) {
  bool twoRows=f.lights.size()>3;
  for(size_t i=0;i<f.lights.size();i++) {
   const auto& light=f.lights[i];auto cell=lightCell(i,f.lights.size());int x=cell.center,rowTop=cell.row*85;
   int iconSize=twoRows?32:f.lights.size()==1?58:42;
   arrow(light.direction,x-iconSize/2,rowTop+7,iconSize,twoRows?32:f.lights.size()==1?50:42);
   uint16_t color=light.color=="red"?TFT_RED:light.color=="yellow"?TFT_ORANGE:TFT_GREEN;
   auto count=light.seconds<0?std::string("--"):std::to_string(light.seconds);
   int font=countdownFont(cell.width,canvas.textWidth(count.c_str(),6),canvas.textWidth(count.c_str(),4),canvas.textWidth(count.c_str(),2),twoRows);
   canvas.fillCircle(twoRows?cell.left+16:x,twoRows?rowTop+58:f.lights.size()==1?74:65,twoRows?6:10,color);
   canvas.setTextColor(ink,bg);canvas.drawCentreString(count.c_str(),twoRows?cell.left+(cell.width+26)/2:x,
      twoRows?rowTop+45:f.lights.size()==1?91:82,font);
   if(light.stale)text("STALE",x-18,twoRows?rowTop+75:2,1,muted);
  }
  if(!twoRows&&!f.road.empty())road(f.road,148,1,false);
 }
 // The COMBO lamp module owns the top-right corner, so the debug marker moves left.
 if(demo) {
  if(f.page==Page::COMBO)text("DEMO",2,0,1,TFT_MAGENTA);
  else text("DEMO",278,2,1,TFT_MAGENTA);
 }
 #if MOTO_BITMAP && defined(ARDUINO)
 auto pushStarted=micros();
#endif
 canvas.pushSprite(0,0);previous=std::move(f);previousCompactRoad=compactRoad;painted=true;
#if MOTO_BITMAP && defined(ARDUINO)
 if(visualBitmap)Serial.printf("ASSET push_us=%lu\n",(unsigned long)(micros()-pushStarted));
#endif
#if MOTO_BITMAP
 previousAssetKey=assetKey;
#endif
}
void renderThermalDisplay(const std::string& label,const std::string& ratio) {
 bg=TFT_WHITE;ink=TFT_BLACK;muted=TFT_DARKGREY;canvas.fillSprite(bg);
 canvas.setTextSize(2);canvas.setTextColor(ink,bg);canvas.drawCentreString(label.c_str(),160,15,4);canvas.setTextSize(1);
 text(ratio,20,79,2,ink);text("GPIO14: next stage",20,105,2,muted);
 text(label=="BL OFF"?"Dark in 1.5s / see serial":"Hold each stage 10-15 min",20,133,2,muted);
 canvas.pushSprite(0,0);painted=false;
}
}
