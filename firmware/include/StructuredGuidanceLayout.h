#pragma once
#include "ComboLayout.h"
#include "ArrowGeometry.h"
namespace moto {
// AIOT structured NAV, 320x170. The existing NAV/COMBO layouts are independent.
constexpr int structuredCardWidth=206;
constexpr int structuredNavWidth=240;
constexpr uint16_t structuredStripGround=0x0841; // PANEL RGB(10,10,13).
constexpr uint16_t structuredStripUnit=0x94b3;
constexpr ComboBox structuredManeuver{6,8,72,70};
constexpr ComboBox structuredRoad{0,86,structuredNavWidth,32};
constexpr ComboBox structuredLanes{4,128,structuredNavWidth-8,42};
constexpr int structuredDistanceLeft=structuredManeuver.right()+8;
constexpr ComboBox structuredDistance{structuredDistanceLeft,15,structuredNavWidth-8-structuredDistanceLeft,56};
constexpr ComboBox structuredCountdown{structuredNavWidth+4,80,320-structuredNavWidth-8,54};
constexpr ComboBox structuredLamp{structuredCountdown.centerX()-12,46,24,24};
constexpr int structuredCardSidebarWidth=320-structuredCardWidth;
constexpr ComboBox cardManeuverDistance{structuredCardWidth+3,6,structuredCardSidebarWidth-6,48};
constexpr int cardRoadTop=55;
constexpr int cardRoadLineSpacing=18;
constexpr ComboBox cardSidebarDivider{structuredCardWidth+8,94,structuredCardSidebarWidth-16,1};
constexpr uint16_t cardSidebarDividerInk=0x4208;
constexpr uint16_t cardRoadInk=0xEF7D;
constexpr ComboBox cardSignalLamp{structuredCardWidth+10,119,20,20};
constexpr ComboBox cardSignalCountdown{structuredCardWidth+36,105,structuredCardSidebarWidth-42,48};
enum LaneComponent : unsigned {
 laneStraight=1, laneLeft=2, laneRight=4, laneLeftUTurn=8, laneRightUTurn=16
};
// These are lane codes, independent of maneuver codes. Unknown/variable lanes
// have no direction mask and can never produce a recommended branch.
constexpr unsigned laneComponents(int code) {
 switch(code) {
  case 0:return laneStraight;
  case 1:return laneLeft;
  case 2:return laneStraight|laneLeft;
  case 3:return laneRight;
  case 4:return laneStraight|laneRight;
  case 5:return laneLeftUTurn;
  case 6:return laneLeft|laneRight;
  case 7:return laneStraight|laneLeft|laneRight;
  case 8:return laneRightUTurn;
  case 11:return laneLeft|laneLeftUTurn;
  default:return 0;
 }
}
constexpr unsigned recommendedLaneComponents(int back,int front) {
 const unsigned allowed=laneComponents(back),recommended=laneComponents(front);
 return (recommended&~allowed)==0?recommended:0;
}

// Each branch begins at one common junction. The renderer draws the stem once.
// These lane glyphs are separate from the full-size maneuver arrow geometry.
inline ArrowGlyph laneBranchGlyph(unsigned component,unsigned components) {
 ArrowGlyph glyph;
 glyph.hasHead=true;
 if(component==laneStraight) {
  glyph.lines={{{50,60},{50,28}}};
  glyph.head={{{50,6},{32,28},{68,28}}};
 } else if(component==laneLeft||component==laneRight) {
  const unsigned loop=component==laneLeft?laneLeftUTurn:laneRightUTurn;
  if(components&loop) {
   // Keep the turn exit below the U-turn head in a combined left/U-turn lane.
   glyph.lines={{{50,60},{42,68}},{{42,68},{25,68}}};
   glyph.head={{{5,68},{24,51},{24,85}}};
  } else {
   glyph.lines={{{50,60},{43,43}},{{43,43},{25,32}}};
   glyph.head={{{5,32},{24,13},{24,51}}};
  }
 } else {
  glyph.lines={{{50,60},{50,22}},{{50,22},{38,8}},{{38,8},{26,8}},
               {{26,8},{14,22}},{{14,22},{14,36}}};
  glyph.head={{{14,52},{2,33},{26,33}}};
 }
 if(component==laneRight||component==laneRightUTurn) {
  for(auto& line:glyph.lines) {line.a.x=100-line.a.x;line.b.x=100-line.b.x;}
  for(auto& point:glyph.head)point.x=100-point.x;
 }
 return glyph;
}
}
