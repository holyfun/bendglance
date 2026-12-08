#include <Arduino.h>
#include <NimBLEDevice.h>
#include "SnapshotParser.h"
#include "UiRenderer.h"
#if MOTO_BITMAP
#include "VisualAsset.h"
#endif
#if MOTO_DEMO
#include "DemoFixtures.h"
#endif
#include "freertos/queue.h"
#include "freertos/semphr.h"
using namespace moto;
static const char* SERVICE_UUID = "6e400001-b5a3-f393-e0a9-e50e24dcca9e";
static const char* RX_UUID = "6e400002-b5a3-f393-e0a9-e50e24dcca9e";
static const char* TX_UUID = "6e400003-b5a3-f393-e0a9-e50e24dcca9e";
struct Chunk { size_t size; char bytes[512]; };
static QueueHandle_t chunks;
static SemaphoreHandle_t rxLock;
static bool connected = false, resetPending = false, overflow = false;
static IngressGate ingress;
static UiMachine ui;
static LineFramer bleFramer, serialFramer;
static NimBLECharacteristic* tx;
#if MOTO_BITMAP
static QueueHandle_t assetChunks;
static VisualAssetReceiver assets;
static bool assetOverflow=false;
class AssetCallbacks:public NimBLECharacteristicCallbacks {
 void onWrite(NimBLECharacteristic* c) override {
  auto value=c->getValue();xSemaphoreTake(rxLock,portMAX_DELAY);
  if(connected){Chunk p{};p.size=value.size();if(value.size()>sizeof(p.bytes)||assetOverflow)assetOverflow=true;
   else {memcpy(p.bytes,value.data(),value.size());if(xQueueSend(assetChunks,&p,0)!=pdTRUE)assetOverflow=true;}}
  xSemaphoreGive(rxLock);
 }
};
#endif
static void frame(const std::string& bytes) {
  UnifiedState next; std::string error;
  if (!parseSnapshot(bytes, next, error)) { Serial.printf("JSON rejected: %s\n", error.c_str()); return; }
  if (!ui.accept(next, millis())) { Serial.println("Duplicate/old seq ignored"); return; }
  Serial.printf("Snapshot accepted seq=%lu lights=%u\n", (unsigned long)next.seq, unsigned(next.lights.size()));
}
class RxCallbacks : public NimBLECharacteristicCallbacks {
  void onWrite(NimBLECharacteristic* characteristic) override {
    auto value = characteristic->getValue();
    xSemaphoreTake(rxLock, portMAX_DELAY);
    if (connected && ingress.allows()) {
      if (value.size() > 512) overflow = true;
      else {
        Chunk chunk{}; chunk.size = value.size(); memcpy(chunk.bytes, value.data(), value.size());
        if (xQueueSend(chunks, &chunk, 0) != pdTRUE) overflow = true;
      }
      if (overflow) ingress.block();
    }
    xSemaphoreGive(rxLock);
  }
};
class ServerCallbacks : public NimBLEServerCallbacks {
  void onConnect(NimBLEServer*) override {
    xSemaphoreTake(rxLock, portMAX_DELAY); connected = true; resetPending = true;
    ingress.reset(); overflow = false;
    xQueueReset(chunks); xSemaphoreGive(rxLock);
  }
  void onDisconnect(NimBLEServer*) override {
    xSemaphoreTake(rxLock, portMAX_DELAY); connected = false; resetPending = true;
    ingress.block(); overflow = false;
    xQueueReset(chunks); xSemaphoreGive(rxLock);
    NimBLEDevice::startAdvertising();
  }
};
#if MOTO_DEMO
static void demo(uint32_t now) {
  static uint32_t last = 0, seq = 0;
  if (now - last < 1000) return; last = now;
  auto s = demoSnapshot((now / 4000) % DEMO_SCENES, ++seq);
  // New snapshots update the fake source; local countdown rules are untouched.
  for (auto& l : s.lights) if (l.seconds >= 0) l.seconds -= int((now % 4000) / 1000);
  ui.accept(s, now);
}
#endif
void setup() {
  Serial.begin(115200); chunks = xQueueCreate(24, sizeof(Chunk)); rxLock = xSemaphoreCreateMutex();
#if MOTO_BITMAP
  assetChunks=xQueueCreate(24,sizeof(Chunk));
#endif
  beginDisplay(); renderDisplay(ui, millis(), false, MOTO_DEMO);
  NimBLEDevice::init("MotoNav-S3"); NimBLEDevice::setMTU(247);
  auto* server = NimBLEDevice::createServer(); server->setCallbacks(new ServerCallbacks());
  auto* service = server->createService(SERVICE_UUID);
  auto* rx = service->createCharacteristic(RX_UUID, NIMBLE_PROPERTY::WRITE);
  rx->setCallbacks(new RxCallbacks());
  tx = service->createCharacteristic(TX_UUID, NIMBLE_PROPERTY::NOTIFY); // reserved diagnostics
#if MOTO_BITMAP
  auto* assetRx=service->createCharacteristic("6e400004-b5a3-f393-e0a9-e50e24dcca9e",NIMBLE_PROPERTY::WRITE);
  assetRx->setCallbacks(new AssetCallbacks());
#endif
  service->start(); auto* advertising = NimBLEDevice::getAdvertising();
  advertising->addServiceUUID(SERVICE_UUID); advertising->setScanResponse(true); advertising->start();
  delay(500); ui.bootFinished(); Serial.println("MotoNav ready; UTF-8 JSON + LF on BLE RX or serial");
}
void loop() {
  bool live, over;
  xSemaphoreTake(rxLock, portMAX_DELAY);
  live = connected; over = overflow;
  if (resetPending || over) {
    bleFramer.reset(); serialFramer.reset(); ui.disconnected(); resetPending = false; overflow = false;
    if (over) xQueueReset(chunks);
#if MOTO_BITMAP
    assets.reset();xQueueReset(assetChunks);assetOverflow=false;
#endif
  }
  xSemaphoreGive(rxLock);
  if (over) {
    Serial.println("RX overflow; forcing reconnect for frame resync");
    auto* server = NimBLEDevice::getServer();
    for (auto handle : server->getPeerDevices()) server->disconnect(handle);
    // Ingress remains blocked until onConnect. No tail fragments enter the reset framer.
  }
  Chunk chunk;
  while (xQueueReceive(chunks, &chunk, 0) == pdTRUE) bleFramer.feed(std::string(chunk.bytes, chunk.size), frame);
#if MOTO_BITMAP
  xSemaphoreTake(rxLock,portMAX_DELAY);bool assetOver=assetOverflow;assetOverflow=false;xSemaphoreGive(rxLock);
  if(assetOver){assets.reset();xQueueReset(assetChunks);Serial.println("ASSET overflow; visual invalidated, NAV continues");}
  // Bounded work keeps NAV and the renderer schedulable; GATT writes are paced by one Android slot.
  int budget=8;
  auto navSession=ui.state().session;
  uint32_t navCrc=assetCrc(reinterpret_cast<const uint8_t*>(navSession.data()),navSession.size());
  assets.nav(navCrc,ui.state().context==Context::NAV);
  uint16_t assetMtu=23;auto peers=NimBLEDevice::getServer()->getPeerDevices();if(!peers.empty())assetMtu=NimBLEDevice::getServer()->getPeerMTU(peers.front());
  // The negotiated MTU is the only trustworthy source for "MTU247 confirmed";
  // a host that can write 233 B per frame has proven nothing about it.
  static uint16_t reportedMtu=0;if(assetMtu!=reportedMtu){reportedMtu=assetMtu;Serial.printf("ASSET MTU=%u\n",(unsigned)assetMtu);}
  while(budget--&&xQueueReceive(assetChunks,&chunk,0)==pdTRUE){
   uint32_t start=micros();auto ack=assets.feed(std::vector<uint8_t>(chunk.bytes,chunk.bytes+chunk.size),millis(),navCrc,ui.state().seq,ui.state().context==Context::NAV,assetMtu);
   if(!ack.empty()){tx->setValue(ack.data(),ack.size());tx->notify();Serial.printf("ASSET ACK status=%u active=%u process_us=%lu heap=%lu psram=%lu\n",ack[10],ack[11],(unsigned long)(micros()-start),(unsigned long)ESP.getFreeHeap(),(unsigned long)ESP.getFreePsram());}
  }
   // The card used to come through setVisualAsset() too, because current() only
   // ever returns the maneuver slot. That did get it drawn -- but as a 80x80
   // thumbnail in the turn-arrow slot, since both assets shared one entry point.
   // The two slots have their own now and the card renders at its native size.
   setVisualCard(assets.currentLarge(millis()));
   setVisualAsset(assets.current(millis()));
#endif
  while (Serial.available()) { char c = char(Serial.read()); serialFramer.feed(std::string(1,c), frame); }
#if MOTO_DEMO
  if (!live) demo(millis());
#endif
  static uint32_t rendered = 0;
  if (millis() - rendered >= 100) { rendered = millis(); renderDisplay(ui, rendered, live, MOTO_DEMO && !live); }
  delay(5);
}
