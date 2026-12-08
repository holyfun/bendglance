#pragma once
#include <array>
#include <initializer_list>
#include <string>
#include <vector>
namespace moto {
struct IconPoint { int x,y; };
struct IconLine { IconPoint a,b; };
struct ArrowGlyph {
 std::vector<IconLine> lines;std::array<IconPoint,3> head{};
 bool hasHead=false,unknown=false,arrive=false;
};

struct ManeuverOutline {
 std::initializer_list<IconPoint> points;
 bool mirrored=false;
};

// Filled silhouettes for the structured NAV arrow. The head and the approach
// share a single contour, so there are no stroke caps at the joins.
inline ManeuverOutline structuredManeuverOutline(const std::string& direction) {
 using Outline=std::initializer_list<IconPoint>;
 static constexpr Outline straight={
  {43,88},{43,37},{29,37},{50,11},{71,37},{57,37},{57,88}
 };
 static constexpr Outline right={
  {18,88},{18,47},{19,40},{22,34},{27,29},{33,26},{41,25},{67,25},
  {67,12},{91,31},{67,50},{67,37},{42,37},{37,38},{33,41},{31,47},{31,88}
 };
 static constexpr Outline slightRight={
  {20,88},{20,66},{21,58},{24,51},{29,45},{36,39},{62,21},{54,10},
  {87,10},{75,42},{69,31},{44,49},{39,54},{35,60},{33,67},{33,88}
 };
 // Keep a nearly vertical approach and a small sideways shift under the upright head.
 static constexpr Outline keepRight={
  {35,88},{35,70},{36,61},{39,52},{43,44},{45,37},{46,32},{33,32},
  {53,11},{73,32},{60,32},{59,39},{56,49},{52,58},{49,66},{49,88}
 };
 static constexpr Outline sharpRight={
  {18,88},{18,38},{20,29},{24,22},{30,17},{38,14},{46,15},{54,19},
  {61,26},{76,49},{86,42},{88,77},{55,64},{65,57},{50,34},{45,29},
  {39,27},{34,30},{31,37},{31,88}
 };
 static constexpr Outline uturn={
  {81,88},{81,42},{79,31},{73,22},{64,15},{54,12},{46,12},{36,15},
  {27,22},{21,31},{19,42},{19,58},{7,58},{25,86},{44,58},{32,58},
  {32,42},{34,35},{38,30},{44,27},{50,26},{56,27},{62,30},{66,35},{68,42},{68,88}
 };
 if(direction=="straight")return {straight};
 if(direction=="left"||direction=="right")return {right,direction=="left"};
 if(direction=="slight_left"||direction=="slight_right")return {slightRight,direction=="slight_left"};
 if(direction=="keep_left"||direction=="keep_right")return {keepRight,direction=="keep_left"};
 if(direction=="sharp_left"||direction=="sharp_right")return {sharpRight,direction=="sharp_left"};
 if(direction=="uturn"||direction=="uturn_right")return {uturn,direction=="uturn_right"};
 return {};
}

// Normalized 100x100 box. Head, shaft and stroke are scaled together by the renderer.
inline ArrowGlyph arrowGlyph(const std::string& direction) {
 ArrowGlyph g;
 if(direction=="left"||direction=="right") {
  // Shared NAV/LIGHT/COMBO geometry: rounded elbow, visible outgoing shaft,
  // and a broad triangular head. Right is an exact mirror of left.
  g.lines={{{72,88},{72,48}},{{72,48},{70,40}},{{70,40},{66,34}},
           {{66,34},{60,30}},{{60,30},{52,28}},{{52,28},{30,28}}};
  g.head={{{8,28},{30,8},{30,48}}};g.hasHead=true;
  if(direction=="right") {for(auto& line:g.lines){line.a.x=100-line.a.x;line.b.x=100-line.b.x;}for(auto& p:g.head)p.x=100-p.x;}
 } else if(direction=="straight") {
  g.lines={{{50,88},{50,38}}};g.head={{{50,10},{26,38},{74,38}}};g.hasHead=true;
 } else if(direction=="slight_left"||direction=="slight_right") {
  g.lines={{{70,88},{70,70}},{{70,70},{34,34}}};g.head={{{12,12},{45,18},{18,45}}};g.hasHead=true;
  if(direction=="slight_right") {for(auto& line:g.lines){line.a.x=100-line.a.x;line.b.x=100-line.b.x;}for(auto& p:g.head)p.x=100-p.x;}
 } else if(direction=="sharp_left"||direction=="sharp_right") {
  g.lines={{{72,88},{72,32}},{{72,32},{57,24}},{{57,24},{45,29}},{{45,29},{28,54}}};
  g.head={{{10,82},{16,47},{45,67}}};g.hasHead=true;
  if(direction=="sharp_right") {for(auto& line:g.lines){line.a.x=100-line.a.x;line.b.x=100-line.b.x;}for(auto& p:g.head)p.x=100-p.x;}
 } else if(direction=="keep_left"||direction=="keep_right") {
  g.lines={{{70,88},{70,70}},{{70,70},{35,40}},{{35,40},{35,32}}};
  g.head={{{35,10},{13,32},{57,32}}};g.hasHead=true;
  if(direction=="keep_right") {for(auto& line:g.lines){line.a.x=100-line.a.x;line.b.x=100-line.b.x;}for(auto& p:g.head)p.x=100-p.x;}
 } else if(direction=="roundabout"||direction=="roundabout_enter"||direction=="roundabout_exit") {
  // The arrows mark entering or leaving the ring without encoding an exit bearing.
  g.lines={{{50,71},{32,63}},{{32,63},{24,45}},{{24,45},{32,27}},
           {{32,27},{50,19}},{{50,19},{68,27}},{{68,27},{76,45}},{{76,45},{68,63}},{{68,63},{50,71}}};
  if(direction=="roundabout_exit") {
   g.lines.push_back({{50,19},{50,12}});
   g.head={{{50,2},{36,15},{64,15}}};
   g.hasHead=true;
  } else {
   g.lines.push_back({{50,90},{50,71}});
   if(direction=="roundabout_enter") {
    g.head={{{50,62},{35,79},{65,79}}};
    g.hasHead=true;
   }
  }
 } else if(direction=="waypoint") {
  g.lines={{{50,13},{75,38}},{{75,38},{50,63}},{{50,63},{25,38}},{{25,38},{50,13}},
           {{50,63},{50,87}}};
 } else if(direction=="service_area") {
  g.lines={{{29,85},{29,16}},{{29,16},{60,16}},{{60,16},{72,25}},{{72,25},{72,42}},
           {{72,42},{60,51}},{{60,51},{29,51}}};
 } else if(direction=="toll_gate") {
  g.lines={{{13,29},{87,29}},{{24,29},{24,81}},{{76,29},{76,81}},
           {{24,49},{76,49}},{{50,61},{50,81}}};
 } else if(direction=="tunnel") {
  // A portal and two road edges. No arrowhead or inferred turn.
  g.lines={{{14,80},{14,49}},{{14,49},{20,33}},{{20,33},{33,21}},{{33,21},{50,16}},
           {{50,16},{67,21}},{{67,21},{80,33}},{{80,33},{86,49}},{{86,49},{86,80}},
           {{44,59},{25,88}},{{56,59},{75,88}}};
 } else if(direction=="uturn"||direction=="uturn_right") {
  g.lines={{{73,88},{73,31}},{{73,31},{58,16}},{{58,16},{42,16}},{{42,16},{27,31}},{{27,31},{27,60}}};
  g.head={{{27,88},{8,60},{46,60}}};g.hasHead=true;
  if(direction=="uturn_right") {
   for(auto& line:g.lines){line.a.x=100-line.a.x;line.b.x=100-line.b.x;}
   for(auto& p:g.head)p.x=100-p.x;
  }
 } else if(direction=="follow") {
  g.lines={{{50,88},{50,76}},{{50,60},{50,39}}};
  g.head={{{50,10},{26,38},{74,38}}};g.hasHead=true;
 } else if(direction=="route_exit") {
  // A ring with an open right side and an arrow leaving through the opening.
  g.lines={{{64,31},{43,16}},{{43,16},{22,31}},{{22,31},{14,50}},
           {{14,50},{22,69}},{{22,69},{43,84}},{{43,84},{64,69}},
           {{38,50},{84,50}}};
  g.head={{{94,50},{70,38},{70,62}}};g.hasHead=true;
 } else if(direction=="arrive")g.arrive=true;
 else g.unknown=true;
 return g;
}
}
