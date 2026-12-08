#include "SnapshotParser.h"
#include "DisplayFrame.h"
#include <cassert>
#include <iostream>
#include <fstream>
int main(int argc,char** argv) {
 const std::string base=R"({"v":1,"session":"p1","seq":1,"ctx":"nav","theme":"day","nav":{"turn":"right","next":118,"road":"road"},"lights":[],"guide":{"source":"amap_link","lights":[{"dir":"unknown","color":"yellow","sec":null,"ageMs":0}],"lanes":{"count":4,"back":[11,23,23,3],"front":[1,255,255,255],"optimal":[255,255,255,255],"ageMs":0}}})";
 moto::UnifiedState s;std::string error;
 assert(moto::parseSnapshot(base,s,error));
 moto::UiMachine ui;ui.bootFinished();assert(ui.accept(s,1000));
 assert(ui.page(1000)==moto::Page::NAV);
 auto f=moto::displayFrame(ui,1000,true,false);
 assert(f.structured && f.lanes.size()==4 && f.lights.size()==1);
 assert(f.lanes[0].back==11 && f.lanes[0].front==1 && f.lanes[0].optimal==255);
 assert(f.lanes[1].back==23 && f.lanes[1].front==255);
 assert(f.lights[0].color=="yellow" && f.lights[0].seconds==-1);
 assert(moto::displayFrame(ui,6000,true,false).lights.empty());
 s.seq=2;s.laneAgeMs=29999;assert(ui.accept(s,6000));
 assert(moto::displayFrame(ui,6000,true,false).lanes.size()==4);
 assert(moto::displayFrame(ui,6001,true,false).lanes.empty());
 s.seq=3;s.context=moto::Context::IDLE;ui.accept(s,6002);
 assert(moto::displayFrame(ui,6002,true,false).lanes.empty());
 assert(moto::displayFrame(ui,6002,true,false).lights.empty());
 ui.disconnected();assert(moto::displayFrame(ui,6003,true,false).lanes.empty());
 auto bad=base;auto at=bad.find("[1,255,255,255]");bad.replace(at,15,"[1]");
 assert(!moto::parseSnapshot(bad,s,error));
 const auto reject=[&](const std::string& from,const std::string& to) {
   auto invalid=base;auto offset=invalid.find(from);assert(offset!=std::string::npos);
   invalid.replace(offset,from.size(),to);assert(!moto::parseSnapshot(invalid,s,error));
 };
 reject("\"amap_link\"","\"unknown\"");
 reject("\"ctx\":\"nav\"","\"ctx\":\"cruise\"");
 reject("\"lights\":[]",R"("lights":[{"dir":"route","color":"red","ageMs":0}])");
 auto idle=base;idle.replace(idle.find("\"nav\""),5,"\"idle\"");
 assert(moto::parseSnapshot(idle,s,error)&&s.context==moto::Context::IDLE);
 reject("\"count\":4","\"count\":9");
 reject("[11,23,23,3]","[11,23,23]");
 reject("[1,255,255,255]","[1,256,255,255]");
 reject("\"ageMs\":0}}}","\"ageMs\":-1}}}");
 assert(moto::parseSnapshot(base,s,error));
 // Null front remains unknown even when optimal contains a known recommendation code.
 auto noFront=base;auto offset=noFront.find("[1,255,255,255]");
 noFront.replace(offset,std::string("[1,255,255,255]").size(),"null");
 assert(moto::parseSnapshot(noFront,s,error));assert(s.lanes[0].front==-1);
 assert(moto::parseSnapshot(R"({"v":1,"session":"legacy","seq":1,"ctx":"nav","theme":"day","nav":{"turn":"right"},"lights":[]})",s,error));
 assert(!s.structured && s.lanes.empty());
 // Older receivers can still use the ordinary turn and distance.
 const auto withHint=[&](const std::string& turn,const std::string& hint,bool structured) {
   return "{\"v\":1,\"session\":\"hint\",\"seq\":1,\"ctx\":\"nav\",\"theme\":\"day\","
     "\"nav\":{\"turn\":\""+turn+"\",\"iconHint\":\""+hint+"\",\"next\":118,\"road\":\"road\"},\"lights\":[]"+
     (structured?",\"guide\":{\"source\":\"amap_link\",\"lights\":[],\"lanes\":null}":"")+"}";
 };
 for(const char* hint:{"waypoint","service_area","toll_gate","tunnel","uturn_right","route_exit"}) {
   assert(moto::parseSnapshot(withHint("unknown",hint,true),s,error));
   assert(s.nav.turn==hint&&s.nav.next==118&&s.nav.road=="road");
 }
 for(const char* hint:{"roundabout_enter","roundabout_exit"}) {
   assert(moto::parseSnapshot(withHint("roundabout",hint,true),s,error)&&s.nav.turn==hint);
 }
 assert(moto::parseSnapshot(withHint("straight","follow",true),s,error)&&s.nav.turn=="follow");
 assert(moto::parseSnapshot(withHint("right","route_exit",true),s,error)&&s.nav.turn=="right");
 assert(moto::parseSnapshot(withHint("unknown","roundabout_exit",true),s,error)&&s.nav.turn=="unknown");
 assert(moto::parseSnapshot(withHint("left","tunnel",true),s,error)&&s.nav.turn=="left");
 assert(moto::parseSnapshot(withHint("unknown","future",true),s,error)&&s.nav.turn=="unknown");
 assert(moto::parseSnapshot(withHint("unknown","tunnel",false),s,error)&&s.nav.turn=="unknown");
 if(argc>1) {
   std::ifstream input(argv[1]);std::string line;int count=0;
   while(std::getline(input,line)) {
     ++count;assert(moto::parseSnapshot(line,s,error));assert(s.session=="structured-p1-interop");
     assert(ui.accept(s,10000+count));auto actual=moto::displayFrame(ui,10000+count,true,false);
     if(count==1)assert(actual.structured&&actual.lanes.empty()&&actual.lights.empty());
     if(count==2||count==3) {
       assert(actual.lanes.size()==4&&actual.lanes[0].front==1&&actual.lanes[0].optimal==255);
       assert(actual.lights.size()==1&&actual.lights[0].color=="red");
       assert(actual.lights[0].seconds==(count==2?28:26));
     }
     if(count==4)assert(actual.lights.empty()&&actual.lanes.empty()&&actual.page==moto::Page::NAV);
     if(count==5)assert(actual.lights.empty()&&actual.lanes.empty()&&actual.page==moto::Page::IDLE);
   }
   assert(count==5);std::cout<<"actual Android encoder to firmware 5 frames PASS\n";
 }
 std::cout<<"structured parser/state 16 scenarios PASS\n";
}
