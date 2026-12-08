#pragma once
#include <cstdint>
#include <algorithm>
namespace moto {
struct BacklightStage { const char* label;const char* ratio;int sixteenths; };
inline const BacklightStage& backlightStage(unsigned index) {
 static const BacklightStage stages[]={{"BL 100%","16/16 current",16},{"BL 70%","11/16 = 68.75%",11},
  {"BL 40%","6/16 = 37.5%",6},{"BL OFF","0/16 current",0}};
 return stages[index%4];
}
// AW9364 is an edge-counted 16-step current driver, NOT continuous duty PWM.
// Reset before every setting; after the short command the pin stays HIGH or LOW.
template<class Pins> void setAw9364Current(int sixteenths,Pins& pins) {
 int level=std::clamp(sixteenths,0,16);
 pins.set(false);pins.waitMicros(5000); // >2.5ms maximum shutdown/reset time
 if(level==0)return;
 pins.set(true);pins.waitMicros(50); // >20us initial ready time
 pins.enter();
 for(int i=level;i<16;i++) {pins.set(false);pins.waitMicros(5);pins.set(true);pins.waitMicros(5);}
 pins.leave();
}
class DebouncedPress {
 public:
 bool update(bool pressed,uint32_t now) {
  if(pressed!=candidate_){candidate_=pressed;changedAt_=now;}
  if(candidate_!=stable_&&uint32_t(now-changedAt_)>=40) {stable_=candidate_;return stable_;}
  return false;
 }
 private:bool candidate_=false,stable_=false;uint32_t changedAt_=0;
};
}
