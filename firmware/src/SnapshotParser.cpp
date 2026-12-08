#include "SnapshotParser.h"
#include <ArduinoJson.h>
#include <cstring>
namespace moto {
static bool oneOf(const char* value, std::initializer_list<const char*> options) {
  if (!value) return false;
  for (auto option : options) if (strcmp(value, option) == 0) return true;
  return false;
}
static bool optionalInt(JsonVariantConst value, int& out, int max = 100000000) {
  out = -1;
  if (value.isNull()) return true;
  if (!value.is<int>()) return false;
  int n = value.as<int>();
  if (n < 0 || n > max) return false;
  out = n; return true;
}
bool parseSnapshot(const std::string& json, UnifiedState& out, std::string& error) {
  error.clear();
  if (json.size() > 4096) { error = "frame too large"; return false; }
  JsonDocument doc;
  auto result = deserializeJson(doc, json);
  if (result) { error = result.c_str(); return false; }
  auto root = doc.as<JsonObjectConst>();
  auto fail = [&](const char* why) { error = why; return false; };
  if (root.isNull() || !root["v"].is<int>() || root["v"].as<int>() != 1)
    return fail("unsupported version");
  const char* session = root["session"].as<const char*>();
  const char* context = root["ctx"].as<const char*>();
  const char* theme = root["theme"].as<const char*>();
  if (!session || strlen(session) == 0 || strlen(session) > 64) return fail("invalid session");
  if (!root["seq"].is<uint32_t>()) return fail("invalid seq");
  if (!oneOf(context, {"idle", "nav", "cruise"})) return fail("invalid context");
  if (!oneOf(theme, {"day", "night"})) return fail("invalid theme");
  if (!root["lights"].is<JsonArrayConst>()) return fail("lights must be array");
  const bool structured = !root["guide"].isNull();
  if (structured && !root["guide"].is<JsonObjectConst>()) return fail("invalid structured guidance");
  if (structured && strcmp(context, "cruise") == 0) return fail("invalid structured context");
  auto guide = root["guide"].as<JsonObjectConst>();
  if (structured && (!oneOf(guide["source"].as<const char*>(), {"amap_link"}) ||
      !guide["lights"].is<JsonArrayConst>() || root["lights"].size() != 0))
    return fail("invalid structured source/lights");
  // The optional source namespace lets older firmware keep basic NAV without interpreting
  // these neutral structured lamps as legacy Mobile visual/Auto signals.
  auto lights = structured ? guide["lights"].as<JsonArrayConst>() : root["lights"].as<JsonArrayConst>();
  if (lights.size() > (structured ? 1U : 6U)) return fail("too many lights");
  UnifiedState next;
  next.session = session; next.seq = root["seq"].as<uint32_t>();
  next.context = strcmp(context, "nav") == 0 ? Context::NAV :
    strcmp(context, "cruise") == 0 ? Context::CRUISE : Context::IDLE;
  next.night = strcmp(theme, "night") == 0;
  if (!root["nav"].isNull()) {
    if (!root["nav"].is<JsonObjectConst>()) return fail("invalid nav");
    auto nav = root["nav"].as<JsonObjectConst>();
    const char* turn = nav["turn"] | "unknown";
    if (!oneOf(turn, {"unknown","left","right","straight","uturn","slight_left","slight_right","arrive",
                      "sharp_left","sharp_right","keep_left","keep_right","roundabout"}))
      return fail("invalid turn");
    next.nav.turn = turn;
    // Each glyph is allowed only with its matching base turn.
    if (structured && next.context == Context::NAV) {
      const char* iconHint = nav["iconHint"].as<const char*>();
      if ((strcmp(turn, "unknown") == 0 && oneOf(iconHint,
              {"waypoint", "service_area", "toll_gate", "tunnel", "uturn_right", "route_exit"})) ||
          (strcmp(turn, "roundabout") == 0 && oneOf(iconHint, {"roundabout_enter", "roundabout_exit"})) ||
          (strcmp(turn, "straight") == 0 && oneOf(iconHint, {"follow"}))) {
        next.nav.turn = iconHint;
      }
    }
    if (!nav["road"].isNull()) {
      if (!nav["road"].is<const char*>()) return fail("invalid road");
      next.nav.road = nav["road"].as<const char*>();
      if (next.nav.road.size() > 384) return fail("road too long");
    }
    if (!optionalInt(nav["next"], next.nav.next) || !optionalInt(nav["spd"], next.nav.speed, 400) ||
        !optionalInt(nav["lim"], next.nav.limit, 400) || !optionalInt(nav["remain"], next.nav.remain) ||
        !optionalInt(nav["time"], next.nav.time, 604800)) return fail("invalid navigation number");
  }
  for (auto entry : lights) {
    if (!entry.is<JsonObjectConst>()) return fail("invalid light");
    const char* dir = entry["dir"].as<const char*>();
    const char* color = entry["color"].as<const char*>();
    if (!oneOf(dir, {"route","left","straight","right","uturn","unknown"}) ||
        !oneOf(color, {"red","yellow","green","unknown"})) return fail("invalid light enum");
    if (!entry["ageMs"].is<uint32_t>()) return fail("missing source age");
    Light light; light.direction = dir; light.color = color;
    light.ageMs = entry["ageMs"].as<uint32_t>();
    if (!optionalInt(entry["sec"], light.seconds, 3600)) return fail("invalid seconds");
    next.lights.push_back(light);
  }
  if (structured) {
    next.structured = true;
    if (!guide["lanes"].isNull()) {
      if (!guide["lanes"].is<JsonObjectConst>()) return fail("invalid lanes");
      auto lane = guide["lanes"].as<JsonObjectConst>();
      if (!lane["count"].is<int>()) return fail("invalid lane count");
      int count = lane["count"].as<int>();
      if (count < 1 || count > 8 || !lane["ageMs"].is<uint32_t>()) return fail("invalid lane age/count");
      for (const char* key : {"back", "front", "optimal"}) {
        auto codes = lane[key];
        if (codes.isNull() && strcmp(key,"back") != 0) continue;
        if (!codes.is<JsonArrayConst>() || int(codes.size()) != count) return fail("lane length mismatch");
        for (auto code : codes.as<JsonArrayConst>())
          if (!code.is<int>() || code.as<int>() < 0 || code.as<int>() > 255) return fail("invalid lane code");
      }
      next.laneAgeMs = lane["ageMs"].as<uint32_t>();
      for (int i=0; i<count; ++i) {
        Lane value;
        value.back=lane["back"][i].as<int>();
        if (!lane["front"].isNull()) value.front=lane["front"][i].as<int>();
        if (!lane["optimal"].isNull()) value.optimal=lane["optimal"][i].as<int>();
        next.lanes.push_back(value);
      }
    }
  }
  out = next; return true;
}
}
