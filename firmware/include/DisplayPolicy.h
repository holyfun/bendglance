#pragma once
#include <string>
#include <cstddef>
namespace moto {
// Normalized display hint only. Never a distance to the traffic light. Android counterpart: DisplayPolicy.
constexpr int MANEUVER_NEAR_M=200;
inline bool upcomingNonStraight(const std::string& turn) {
 return turn=="left"||turn=="right"||turn=="uturn"||turn=="slight_left"||turn=="slight_right"||
        turn=="sharp_left"||turn=="sharp_right"||turn=="keep_left"||turn=="keep_right"||turn=="roundabout";
}
inline bool comboForSingleLight(const std::string& turn,int next,const std::string& direction,size_t activeCount) {
 return activeCount==1&&direction=="straight"&&upcomingNonStraight(turn)&&next>=0&&next<=MANEUVER_NEAR_M;
}
}
