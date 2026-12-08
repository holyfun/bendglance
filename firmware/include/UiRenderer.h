#pragma once
#include "NavCore.h"
namespace moto {
#if MOTO_BITMAP
struct VisualBitmap;
void setVisualAsset(const VisualBitmap* asset);
void setVisualCard(const VisualBitmap* asset);
#endif
void beginDisplay();
void renderThermalDisplay(const std::string& label, const std::string& ratio);
void renderDisplay(const UiMachine& ui, uint32_t now, bool connected, bool demo);
}
