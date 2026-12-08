#pragma once
#include "NavCore.h"
#include "VisualAsset.h"
namespace moto {
inline bool visualOverlayEligible(Page page,bool connected,const VisualBitmap* a,bool neutralCombo=false){return
 (page==Page::NAV || (page==Page::COMBO&&neutralCombo))&&connected&&a&&!a->bytes.empty();}
inline unsigned visualAssetPixel(const VisualBitmap& a,int x,int y){size_t i=size_t(y)*a.width+x;return (a.bytes[i/4]>>(6-2*(i%4)))&3;}
}
