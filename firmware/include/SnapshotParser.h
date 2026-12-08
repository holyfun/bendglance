#pragma once
#include "NavCore.h"
namespace moto {
bool parseSnapshot(const std::string& json, UnifiedState& out, std::string& error);
}
