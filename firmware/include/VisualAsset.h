#pragma once
#include <algorithm>
#include <cstdint>
#include <cstring>
#include <vector>
namespace moto {
inline uint32_t assetCrc(const uint8_t* b,size_t n){uint32_t c=~0u;for(size_t i=0;i<n;i++){c^=b[i];for(int j=0;j<8;j++)c=(c>>1)^(0xedb88320u&uint32_t(-int(c&1)));}return ~c;}

// Wire status. 1 is ASSET_COMMITTED: only after END has validated the whole
// transfer, never as an acknowledgement of DEFINE.
enum : uint8_t {ASSET_COMMITTED=1,ASSET_RENEWED=2,ASSET_CRC_FAILED=10,CHUNK_SET_INVALID=11,
                DEFINE_INVALID=12,MTU_TOO_SMALL=13,ASSET_UNSUPPORTED=14,DECODE_FAILED=15};
enum : uint8_t {ASSET_MANEUVER=1,ASSET_LARGE_GUIDANCE=2};
// 0x02 is the v1 raw 2bpp payload; 0x12 is 2bpp + PackBits + 4xRGB565.
enum : uint8_t {FORMAT_RAW_2BPP=0x02,FORMAT_PACKBITS_PALETTE=0x12};
enum : unsigned {MAX_LARGE_W=320,MAX_LARGE_H=170,MAX_ASSET_PAYLOAD=8192};

// PackBits, the symmetric variant in the v2 spec (not Apple's: 0x80 means repeat
// once, it is not a no-op). Four failure conditions stay distinct: short input,
// output overflow, output underflow, leftover input.
inline bool packBitsDecode(const uint8_t* s,size_t n,uint8_t* d,size_t expect){
 for(size_t i=0,o=0;;){
  if(o==expect)return i==n;                    // finished, or input left over
  if(i>=n)return false;                        // output underflow
  uint8_t t=s[i++];
  if(t&0x80){
   size_t run=size_t(t&0x7f)+1;
   if(i>=n)return false;                       // truncated repeat
   if(o+run>expect)return false;               // output overflow
   std::memset(d+o,s[i++],run);o+=run;
  }else{
   size_t len=size_t(t)+1;
   if(i+len>n)return false;                    // truncated literal
   if(o+len>expect)return false;
   std::memcpy(d+o,s+i,len);i+=len;o+=len;
  }
 }
}

struct VisualBitmap {
 uint32_t session=0;uint16_t id=0;uint8_t width=0,height=0;
 std::vector<uint8_t> bytes;
 uint8_t type=ASSET_MANEUVER;                  // which slot this asset belongs to
 bool indexed=false;                           // true when the palette applies
 uint16_t palette[4]={0,0,0,0};
};

class VisualAssetReceiver {
 struct Slot {
  VisualBitmap bitmap;uint32_t leaseAt=0,leaseMs=0;bool leased=false;
  void clear(){bitmap=VisualBitmap{};leased=false;leaseAt=0;leaseMs=0;}
  const VisualBitmap* current(uint32_t now)const{
   return leased&&!bitmap.bytes.empty()&&uint32_t(now-leaseAt)<leaseMs?&bitmap:nullptr;}
 };
 struct Stage {
  VisualBitmap a;uint16_t transfer=0,total=0,stride=0;
  uint32_t crc=0,start=0;std::vector<uint8_t> seen;bool valid=false;
  uint8_t format=FORMAT_RAW_2BPP;uint16_t uncompressed=0;
 };
 Stage stage;Slot active,large;
 uint32_t session=0,navCrc=0,openSeq=0,ordinal=0;uint16_t highTransfer=0;
 static uint32_t u(const std::vector<uint8_t>&p,size_t i,int n){uint32_t v=0;for(int k=0;k<n;k++)v|=uint32_t(p[i+k])<<(8*k);return v;}
 std::vector<uint8_t> ack(uint16_t t,uint16_t id,uint8_t status,uint32_t now){return {0xc2,7,uint8_t(session),uint8_t(session>>8),uint8_t(session>>16),uint8_t(session>>24),uint8_t(t),uint8_t(t>>8),uint8_t(id),uint8_t(id>>8),status,uint8_t(current(now)!=nullptr)};}
 Slot& slotOf(uint8_t type){return type==ASSET_LARGE_GUIDANCE?large:active;}
 bool idInUse(uint16_t id)const{
  return (active.bitmap.id&&active.bitmap.id==id)||(large.bitmap.id&&large.bitmap.id==id)||
         (stage.valid&&stage.a.id==id);
 }
 // v2 DEFINE. {} means accepted (silence is the ack); an ACK means rejected.
 std::vector<uint8_t> defineV2(const std::vector<uint8_t>&p,uint32_t now,uint16_t mtu){
  if(p.size()<26)return {};
  uint16_t tr=u(p,6,2),id=u(p,8,2);uint8_t type=p[10],format=p[11];
  uint16_t w=u(p,12,2),h=u(p,14,2),stride=u(p,16,2),unc=u(p,18,2),plen=u(p,20,2);
  uint32_t crc=u(p,22,4);
  if(p.size()!=size_t(format==FORMAT_PACKBITS_PALETTE?34:26))return {};
  if(!tr||!id)return ack(tr,id,DEFINE_INVALID,now);
  if(type==ASSET_LARGE_GUIDANCE&&mtu>=37&&mtu<247)return ack(tr,id,MTU_TOO_SMALL,now);
  bool known=(type==ASSET_MANEUVER&&format==FORMAT_RAW_2BPP)||(type==ASSET_LARGE_GUIDANCE&&format==FORMAT_PACKBITS_PALETTE);
  if(!known)return ack(tr,id,ASSET_UNSUPPORTED,now);
  if(tr<=highTransfer)return ack(tr,id,DEFINE_INVALID,now);
  bool geometry;
  if(type==ASSET_LARGE_GUIDANCE)geometry=w>=1&&w<=MAX_LARGE_W&&h>=1&&h<=MAX_LARGE_H&&unc==uint16_t((uint32_t(w)*h+3)/4)&&plen&&plen<=MAX_ASSET_PAYLOAD;
  else geometry=w==h&&(w==64||w==80||w==100)&&unc==uint16_t(uint32_t(w)*h/4)&&plen==unc;
  if(!geometry)return ack(tr,id,DEFINE_INVALID,now);
  uint32_t cap=mtu>14?uint32_t(mtu)-14:0u;
  if(cap>233)cap=233;
  if(!stride||stride>cap||stride>plen)return ack(tr,id,DEFINE_INVALID,now);
  if(idInUse(id))return ack(tr,id,DEFINE_INVALID,now);
  highTransfer=tr;stage=Stage{};
  stage.a.session=session;stage.a.id=id;stage.a.width=uint8_t(w);stage.a.height=uint8_t(h);
  stage.a.type=type;stage.a.indexed=(format==FORMAT_PACKBITS_PALETTE);
  if(stage.a.indexed)for(int k=0;k<4;k++)stage.a.palette[k]=uint16_t(u(p,26+2*k,2));
  stage.a.bytes.assign(plen,0);
  stage.transfer=tr;stage.total=plen;stage.stride=stride;stage.crc=crc;stage.start=now;
  stage.format=format;stage.uncompressed=unc;
  stage.seen.assign((plen+stride-1)/stride,0);stage.valid=true;
  return {};
 }
public:
 uint32_t revision=0;
 void reset(){stage=Stage{};active.clear();large.clear();session=0;navCrc=0;openSeq=0;ordinal=0;highTransfer=0;revision++;}
 const VisualBitmap* current(uint32_t now)const{return active.current(now);}
 const VisualBitmap* currentLarge(uint32_t now)const{return large.current(now);}
 void nav(uint32_t crc,bool navigation){
  if(session&&crc!=navCrc){reset();return;}
  if(session&&!navigation&&(stage.valid||!active.bitmap.bytes.empty()||!large.bitmap.bytes.empty())){
   stage.valid=false;active.clear();large.clear();revision++;}
 }
 std::vector<uint8_t> feed(const std::vector<uint8_t>&p,uint32_t now,uint32_t currentNavCrc,uint32_t currentSeq,bool navigation,uint16_t mtu){
  nav(currentNavCrc,navigation);if(stage.valid&&uint32_t(now-stage.start)>=10000)stage.valid=false;
  if(!navigation||p.size()<6||p.size()>size_t(mtu-3)||p[0]!=0xc2)return {};
  uint32_t s=u(p,2,4);if(!s)return {};uint8_t op=p[1];
  if(op==1){if(p.size()!=14||!navigation||u(p,6,4)!=currentNavCrc||u(p,10,4)>currentSeq)return {};
   if(s==session)return {};uint32_t seq=u(p,10,4);if(session&&seq<=openSeq)return {};
   reset();session=s;navCrc=currentNavCrc;openSeq=seq;return {};}
  if(s!=session)return {};
  if(op==2){if(p.size()!=20)return {};uint16_t tr=u(p,6,2),id=u(p,8,2),n=u(p,14,2);uint8_t w=p[10],h=p[11],stride=p[13];
   if(!tr||!id||tr<=highTransfer||w!=h||(w!=64&&w!=80&&w!=100)||p[12]!=2||n!=uint16_t(w*h/4)||!stride||stride>std::min(233,int(mtu)-14))return ack(tr,id,DEFINE_INVALID,now);
   highTransfer=tr;stage=Stage{};stage.a.session=s;stage.a.id=id;stage.a.width=w;stage.a.height=h;stage.a.bytes.assign(n,0);
   stage.transfer=tr;stage.total=n;stage.stride=stride;stage.crc=u(p,16,4);stage.start=now;
   stage.seen.assign((n+stride-1)/stride,0);stage.valid=true;return {};}
  if(op==8)return defineV2(p,now,mtu);
  if(op==3){if(p.size()<11||!stage.valid||u(p,6,2)!=stage.transfer)return {};uint32_t index=u(p,8,2),len=p[10];
   uint32_t expected=std::min<uint32_t>(stage.stride,uint32_t(stage.total)-index*stage.stride);
   if(index>=stage.seen.size()||len!=expected||p.size()!=11+len){
    bool v2=stage.format==FORMAT_PACKBITS_PALETTE||stage.a.type==ASSET_LARGE_GUIDANCE;
    uint16_t tr=stage.transfer,id=stage.a.id;stage.valid=false;
    return v2?ack(tr,id,CHUNK_SET_INVALID,now):std::vector<uint8_t>{};}
   auto at=stage.a.bytes.begin()+index*stage.stride;
   if(stage.seen[index]){
    if(std::equal(p.begin()+11,p.end(),at))return {};          // idempotent replay
    bool v2=stage.format==FORMAT_PACKBITS_PALETTE||stage.a.type==ASSET_LARGE_GUIDANCE;
    uint16_t tr=stage.transfer,id=stage.a.id;stage.valid=false;
    return v2?ack(tr,id,CHUNK_SET_INVALID,now):std::vector<uint8_t>{};
   }
   std::copy(p.begin()+11,p.end(),at);stage.seen[index]=1;return {};}
  if(op==4){if(p.size()!=10)return {};uint16_t tr=u(p,6,2),id=u(p,8,2);
   if(!stage.valid||tr!=stage.transfer||id!=stage.a.id||std::find(stage.seen.begin(),stage.seen.end(),0)!=stage.seen.end())return ack(tr,id,CHUNK_SET_INVALID,now);
   if(assetCrc(stage.a.bytes.data(),stage.a.bytes.size())!=stage.crc){stage.valid=false;return ack(tr,id,ASSET_CRC_FAILED,now);}
   if(stage.format==FORMAT_PACKBITS_PALETTE){
    std::vector<uint8_t> raw(stage.uncompressed);
    if(!packBitsDecode(stage.a.bytes.data(),stage.a.bytes.size(),raw.data(),raw.size())){stage.valid=false;return ack(tr,id,DECODE_FAILED,now);}
    stage.a.bytes=std::move(raw);}
   Slot& target=slotOf(stage.a.type);
   target.bitmap=std::move(stage.a);target.leased=false;target.leaseAt=0;target.leaseMs=0;
   stage.valid=false;revision++;return ack(tr,id,ASSET_COMMITTED,now);}
  if(op==5){if(p.size()!=12)return {};uint16_t id=u(p,6,2);uint32_t order=u(p,8,4);
   if(order<=ordinal||(!id)||(id!=active.bitmap.id&&id!=large.bitmap.id&&id!=stage.a.id))return {};ordinal=order;
   if(id==active.bitmap.id){active.clear();revision++;}
   if(id==large.bitmap.id){large.clear();revision++;}
   if(stage.valid&&id==stage.a.id)stage.valid=false;return {};}
  if(op==6){if(p.size()!=14)return {};uint16_t id=u(p,6,2),ttl=u(p,12,2);uint32_t order=u(p,8,4);
   Slot* target=nullptr;
   if(id&&id==active.bitmap.id&&!active.bitmap.bytes.empty())target=&active;
   else if(id&&id==large.bitmap.id&&!large.bitmap.bytes.empty())target=&large;
   if(!target||order<=ordinal||ttl<500||ttl>2000)return {};
   bool was=target->current(now)!=nullptr;ordinal=order;target->leased=true;target->leaseAt=now;target->leaseMs=ttl;
   if(!was){revision++;return ack(0,id,ASSET_RENEWED,now);}return {};}
  return {};
 }
};
}
