// Standalone desk-only backlight experiment. Excluded from production/nav demo.
#if MOTO_THERMAL
#include <Arduino.h>
#include "UiRenderer.h"
#include "ThermalControl.h"
using namespace moto;
static constexpr int BUTTON_PIN=14;
static unsigned stage=0;
static DebouncedPress button;
struct BacklightPins {
 portMUX_TYPE mux=portMUX_INITIALIZER_UNLOCKED;
 void set(bool high) {digitalWrite(TFT_BL,high?HIGH:LOW);}
 void waitMicros(uint32_t us) {if(us>=1000)delay(us/1000);else delayMicroseconds(us);}
 void enter() {portENTER_CRITICAL(&mux);}void leave() {portEXIT_CRITICAL(&mux);}
};
static BacklightPins backlight;
static void report() {
 const auto& s=backlightStage(stage);
 Serial.printf("THERMAL %s (%s) uptime=%lu ms; WiFi=OFF BLE=OFF\n",s.label,s.ratio,(unsigned long)millis());
}
static void applyStage() {
 const auto& s=backlightStage(stage);renderThermalDisplay(s.label,s.ratio);
 // Show the OFF label before the backlight becomes physically unreadable.
 if(s.sixteenths==0)delay(1500);
 setAw9364Current(s.sixteenths,backlight);report();
}
void setup() {
 Serial.begin(115200);pinMode(BUTTON_PIN,INPUT_PULLUP);beginDisplay();applyStage();
 // No WiFi, BLE, navigation, automatic cycling or thermal sensor in this build.
}
void loop() {
 if(button.update(digitalRead(BUTTON_PIN)==LOW,millis())) {stage=(stage+1)%4;applyStage();}
 static uint32_t lastReport=0;
 if(uint32_t(millis()-lastReport)>=30000){lastReport=millis();report();}
 delay(10);
}
#endif
