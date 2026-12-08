#pragma once
// Host raster sink for the real renderer and real pinned font decoders.
// No ESP32/display driver is emulated. Wide-line AA is approximated by coverage.
#include "Arduino.h"
#include <vector>
#include <string>
#include <cmath>
#include <algorithm>
#include <fstream>
#define TFT_BLACK 0x0000
#define TFT_WHITE 0xffff
#define TFT_DARKGREY 0x7bef
#define TFT_RED 0xf800
#define TFT_GREEN 0x07e0
#define TFT_ORANGE 0xfda0
#define TFT_MAGENTA 0xf81f
#include <Fonts/Font16.h>
#include <Fonts/Font32rle.h>
#include <Fonts/Font64rle.h>
#include <Fonts/glcdfont.c>
namespace host {
struct Draw { std::string kind,text; int x1=0,y1=0,x2=0,y2=0,x3=0,y3=0,font=0; float stroke=0; };
inline std::vector<Draw> draws;
inline std::vector<uint16_t> screen;
inline unsigned pushes=0;
inline void save(const std::string& path) {
 std::ofstream f(path,std::ios::binary);f<<"P6\n320 170\n255\n";
 for (auto c:screen) { unsigned char rgb[]={static_cast<unsigned char>(((c>>11)&31)*255/31),static_cast<unsigned char>(((c>>5)&63)*255/63),static_cast<unsigned char>((c&31)*255/31)};f.write(reinterpret_cast<char*>(rgb),3); }
}
}
class TFT_eSPI {
protected:
 int w_=320,h_=170,size_=1;uint16_t fg_=0,bg_=0xffff;std::vector<uint16_t> pixels_;
public:
 TFT_eSPI():pixels_(320*170) {} virtual ~TFT_eSPI()=default;
 void init() {} void setRotation(int) {} int width() const {return w_;} int height() const {return h_;}
 void setTextSize(int n) {size_=n;} void setTextDatum(int) {}
 void setTextColor(uint16_t fg,uint16_t bg) {fg_=fg;bg_=bg;}
 void fillScreen(uint16_t c) {std::fill(pixels_.begin(),pixels_.end(),c);}
 virtual void drawPixel(int x,int y,uint16_t c) {if(x>=0&&y>=0&&x<w_&&y<h_)pixels_[y*w_+x]=c;}
 virtual uint16_t readPixel(int x,int y) {return x>=0&&y>=0&&x<w_&&y<h_?pixels_[y*w_+x]:0;}
 void drawFastHLine(int x,int y,int n,uint16_t c) {for(int i=0;i<n;i++)drawPixel(x+i,y,c);}
 void drawFastVLine(int x,int y,int n,uint16_t c) {for(int i=0;i<n;i++)drawPixel(x,y+i,c);}
 void fillRect(int x,int y,int w,int h,uint16_t c) {for(int j=0;j<h;j++)drawFastHLine(x,y+j,w,c);}
 void drawRect(int x,int y,int w,int h,uint16_t c) {drawFastHLine(x,y,w,c);drawFastHLine(x,y+h-1,w,c);drawFastVLine(x,y,h,c);drawFastVLine(x+w-1,y,h,c);}
 void fillCircle(int x,int y,int r,uint16_t c) {host::draws.push_back({"circle","",x,y,r});for(int j=-r;j<=r;j++)for(int i=-r;i<=r;i++)if(i*i+j*j<=r*r)drawPixel(x+i,y+j,c);}
 void drawWideLine(float ax,float ay,float bx,float by,float stroke,uint16_t c,uint16_t) {
  host::Draw e{"line","",int(ax),int(ay),int(bx),int(by)};e.stroke=stroke;host::draws.push_back(e);
  float dx=bx-ax,dy=by-ay,len=dx*dx+dy*dy;
  for(int y=int(std::floor(std::min(ay,by)-stroke));y<=std::ceil(std::max(ay,by)+stroke);y++)for(int x=int(std::floor(std::min(ax,bx)-stroke));x<=std::ceil(std::max(ax,bx)+stroke);x++) {
   float t=len==0?0:std::clamp(((x-ax)*dx+(y-ay)*dy)/len,0.0f,1.0f);
   if(std::hypot(x-(ax+t*dx),y-(ay+t*dy))<=stroke/2)drawPixel(x,y,c);
  }
 }
 void drawLine(int ax,int ay,int bx,int by,uint16_t c) {drawWideLine(ax,ay,bx,by,1,c,bg_);}
 void fillTriangle(int ax,int ay,int bx,int by,int cx,int cy,uint16_t c) {
  host::draws.push_back({"triangle","",ax,ay,bx,by,cx,cy});
  auto cross=[](int x,int y,int px,int py,int qx,int qy){return (x-qx)*(py-qy)-(px-qx)*(y-qy);};
  for(int y=std::min({ay,by,cy});y<=std::max({ay,by,cy});y++)for(int x=std::min({ax,bx,cx});x<=std::max({ax,bx,cx});x++) {
   int p=cross(x,y,ax,ay,bx,by),q=cross(x,y,bx,by,cx,cy),r=cross(x,y,cx,cy,ax,ay);
   if(!((p<0||q<0||r<0)&&(p>0||q>0||r>0)))drawPixel(x,y,c);
  }
 }
 int fontHeight(int font) const {return (font==6?48:font==4?26:font==2?16:8)*size_;}
 int textWidth(const char* s,int font) const {
  int width=0;
  for(const unsigned char* p=reinterpret_cast<const unsigned char*>(s);*p;p++) {
   if(*p<32||*p>127)continue;int i=*p-32;
   width+=(font==6?widtbl_f64[i]:font==4?widtbl_f32[i]:font==2?widtbl_f16[i]:6)*size_;
  }
  return width;
 }
 int drawString(const char* s,int x,int y,int font) {
  host::Draw e{"text",s,x,y,x+textWidth(s,font),y+fontHeight(font)};e.font=font;host::draws.push_back(e);
  int cursor=x;
  for(const unsigned char* p=reinterpret_cast<const unsigned char*>(s);*p;p++) {
   if(*p<32||*p>127)continue;int i=*p-32;
   if(font==6||font==4) {
    int width=font==6?widtbl_f64[i]:widtbl_f32[i],height=font==6?48:26,pc=0;
    const uint8_t* data=font==6?chrtbl_f64[i]:chrtbl_f32[i];
    while(pc<width*height) {uint8_t b=*data++;int n=(b&127)+1;for(int j=0;j<n&&pc<width*height;j++,pc++)if(b&128)fillRect(cursor+(pc%width)*size_,y+(pc/width)*size_,size_,size_,fg_);}
    cursor+=width*size_;
   } else if(font==2) {
    int width=widtbl_f16[i],bytes=(width+6)/8;const uint8_t* data=chrtbl_f16[i];
    for(int j=0;j<16;j++)for(int k=0;k+1<width;k++)if(data[j*bytes+k/8]&(0x80>>(k%8)))fillRect(cursor+k*size_,y+j*size_,size_,size_,fg_);
    cursor+=width*size_;
   } else {
    for(int k=0;k<5;k++)for(int j=0;j<8;j++)if(::font[*p*5+k]&(1<<j))fillRect(cursor+k*size_,y+j*size_,size_,size_,fg_);
    cursor+=6*size_;
   }
  }
  return cursor-x;
 }
 int drawCentreString(const char* s,int x,int y,int f) {return drawString(s,x-textWidth(s,f)/2,y,f);}
};
class TFT_eSprite: public TFT_eSPI {
public:
 explicit TFT_eSprite(TFT_eSPI*) {}
 void setColorDepth(int) {} void* createSprite(int w,int h) {w_=w;h_=h;pixels_.assign(w*h,0);return pixels_.data();}
 void fillSprite(uint16_t c) {fillScreen(c);if(w_==320&&h_==170)host::draws.clear();}
 void pushSprite(int,int) {host::screen=pixels_;host::pushes++;}
};
