#pragma once
#include <cstdint>
#include <string>
#include <vector>
#include "DisplayPolicy.h"
namespace moto {
enum class Context { IDLE, NAV, CRUISE };
enum class Page { BOOT, IDLE, NAV, LIGHT, ALERT, COMBO };
struct Navigation {
  std::string turn = "unknown", road;
  int next = -1, speed = -1, limit = -1, remain = -1, time = -1;
};
struct Light { std::string direction, color; int seconds = -1; uint32_t ageMs = 0; };
struct Lane {
  int back = -1, front = -1, optimal = -1;
  bool operator==(const Lane& b) const { return back == b.back && front == b.front && optimal == b.optimal; }
};
struct UnifiedState {
  std::string session;
  uint32_t seq = 0;
  Context context = Context::IDLE;
  Navigation nav;
  std::vector<Light> lights;
  bool night = false;
  bool structured = false;
  std::vector<Lane> lanes;
  uint32_t laneAgeMs = 0;
};
class IngressGate {
 public:
  bool allows() const { return !blocked_; }
  void block() { blocked_ = true; }
  void reset() { blocked_ = false; }
 private:
  bool blocked_ = false;
};
class LineFramer {
 public:
  explicit LineFramer(size_t limit = 4096) : limit_(limit) {}
  template<class Callback> void feed(const std::string& chunk, Callback callback) {
    for (char c : chunk) {
      if (c == '\n') {
        if (!dropping_ && !bytes_.empty()) {
          if (bytes_.back() == '\r') bytes_.pop_back();
          if (!bytes_.empty()) callback(bytes_);
        }
        reset();
      } else if (!dropping_) {
        if (bytes_.size() >= limit_) { bytes_.clear(); dropping_ = true; }
        else bytes_.push_back(c);
      }
    }
  }
  void reset() { bytes_.clear(); dropping_ = false; }
 private:
  size_t limit_; std::string bytes_; bool dropping_ = false;
};
class UiMachine {
 public:
  static constexpr uint32_t LIGHT_STALE_MS = 3000, LIGHT_EXPIRE_MS = 5000;
  static constexpr uint32_t SNAPSHOT_EXPIRE_MS = 6000;
  void bootFinished() { boot_ = false; }
  bool accept(const UnifiedState& next, uint32_t now) {
    if (valid_ && next.session == state_.session && next.seq <= state_.seq) return false;
#if MOTO_E1
    updateMobileCountdown(next,now);
#endif
    state_ = next; receivedAt_ = now; valid_ = true; return true;
  }
  void disconnected() { valid_ = false; state_ = UnifiedState{};
#if MOTO_E1
    mobileCountdown_=false;
#endif
  }
  Page page(uint32_t now) const {
    if (boot_) return Page::BOOT;
    if (!valid_ || uint32_t(now - receivedAt_) >= SNAPSHOT_EXPIRE_MS) return Page::IDLE;
    if (state_.structured && state_.context == Context::NAV) return Page::NAV;
    if (state_.context != Context::IDLE) {
      size_t activeCount=0;const Light* single=nullptr;
      for (const auto& light : state_.lights)
        if (light.color != "unknown" && fresh(light, now)
#if MOTO_E1
            && !(light.direction=="unknown" && stale(light,now))
#endif
            ) {++activeCount;single=&light;}
      if(activeCount) {
#if MOTO_E1
        // Direction unknown is a Mobile visual candidate, never a lamp-to-turn association.
        if(state_.context==Context::NAV && activeCount==1 && single->direction=="unknown")return Page::COMBO;
#endif
        if(state_.context==Context::NAV&&comboForSingleLight(state_.nav.turn,state_.nav.next,single->direction,activeCount))return Page::COMBO;
        return Page::LIGHT;
      }
    }
    return state_.context == Context::NAV ? Page::NAV : Page::IDLE;
  }
  int seconds(const Light& light, uint32_t now) const {
    if (light.seconds < 0 || !fresh(light, now)) return -1;
#if MOTO_E1
    if(mobileCountdown_&&state_.context==Context::NAV&&light.direction=="unknown") {
      const auto remaining=int32_t(mobileDeadline_-now);
      return remaining<0?-1:int((uint32_t(remaining)+999)/1000);
    }
#endif
    const auto elapsed = uint32_t(now - receivedAt_) / 1000;
    // Do not predict a new signal phase when countdown reaches zero.
    return elapsed > uint32_t(light.seconds) ? -1 : light.seconds - int(elapsed);
  }
  bool fresh(const Light& light, uint32_t now) const {
    return uint64_t(light.ageMs) + uint32_t(now - receivedAt_) < LIGHT_EXPIRE_MS;
  }
  bool stale(const Light& light, uint32_t now) const {
    return uint64_t(light.ageMs) + uint32_t(now - receivedAt_) >= LIGHT_STALE_MS;
  }
  const UnifiedState& state() const { return state_; }
  uint32_t snapshotAge(uint32_t now) const { return uint32_t(now - receivedAt_); }
 private:
#if MOTO_E1
  void updateMobileCountdown(const UnifiedState& next,uint32_t now) {
    const bool candidate=!next.structured&&next.context==Context::NAV&&next.lights.size()==1&&
        next.lights[0].direction=="unknown"&&next.lights[0].seconds>=0&&
        (next.lights[0].color=="red"||next.lights[0].color=="green")&&next.lights[0].ageMs<LIGHT_STALE_MS;
    if(!candidate){mobileCountdown_=false;return;}
    const auto& light=next.lights[0];
    const auto remaining=int32_t(mobileDeadline_-now);
    const int predicted=remaining<0?-1:int((uint32_t(remaining)+999)/1000);
    const bool same=mobileCountdown_&&valid_&&next.session==state_.session&&state_.context==Context::NAV&&
        state_.lights.size()==1&&state_.lights[0].direction=="unknown"&&state_.lights[0].color==light.color&&
        !stale(state_.lights[0],now);
    // Mobile的新鲜同相位包只续租；量化/小延迟不能重置倒数产生49→50→49。
    // CLEAR、未知秒数、相位/session变化或明确校准仍立即建立/撤销独立基准。
    if(!same||predicted<0||light.seconds-predicted>1||predicted-light.seconds>1)
        mobileDeadline_=now+uint32_t(light.seconds)*1000;
    mobileCountdown_=true;
  }
  uint32_t mobileDeadline_=0;bool mobileCountdown_=false;
#endif
  UnifiedState state_; bool boot_ = true, valid_ = false; uint32_t receivedAt_ = 0;
};
}
