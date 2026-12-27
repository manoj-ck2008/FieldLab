#include "fieldlab.hpp"
#include "map.hpp"
#include <cstdlib>
#include <fstream>
#include <iostream>
#include <iomanip>
#include <memory>
#include <sstream>
#include <string>
#include <vector>
using namespace fieldlab;
namespace {
[[noreturn]] void fail(const char* s){std::cerr<<s<<'\n';std::exit(2);}
std::string line(std::istream& f){
    std::string s;
    if(!std::getline(f,s))return {};
    if(!s.empty()&&s.back()=='\r')s.pop_back();
    if(s.empty() || s.size()>1024)fail("blank or oversized CSV line");
    return s;
}
template<class T> void number(std::istringstream& input,T& dest) {
    std::string token,extra;
    if(!std::getline(input,token,','))fail("missing column");
    std::istringstream field(token);
    if(!(field>>dest)||(field>>extra))fail("bad numeric field");
}
template<typename... T> void fields(const std::string& s,T&... v){
    if (std::count(s.begin(),s.end(),',')!=static_cast<int>(sizeof...(v))-1)
        fail("wrong column count");
    std::istringstream input(s);(number(input,v),...);
}
}
int main(int argc,char** argv){
    if(argc!=3) fail("usage: replay mag|map file.csv");
    std::ifstream f(argv[2]); if(!f)fail("cannot open input");
    std::string header=line(f),s; std::cout<<std::setprecision(17);
    if(std::string(argv[1])=="mag"){
        const bool native=header=="t_ns,x_uT,y_uT,z_uT,accuracy";
        if(!native && header!="time_s,x_uT,y_uT,z_uT")fail("wrong magnetic header");
        std::vector<Sample> v;
        while(!(s=line(f)).empty()){
            Sample a{};
            if(native)fields(s,a.ns,a.x,a.y,a.z,a.accuracy);
            else {double t;fields(s,t,a.x,a.y,a.z);
                if(!(t>=0&&t<86400))fail("expected relative seconds");
                a.ns=std::llround(t*1e9);a.accuracy=-1;}
            if(v.size()>=capacity)fail("split into smaller captures");
            v.push_back(a);
        }
        auto work=std::make_unique<Workspace>();const auto r=analyse(v,*work);
        if(r.gate==Gate::invalid)fail("invalid sensor input");
        std::cout<<"{\"gate\":\""<<gate_name(r.gate)<<"\",\"events\":"<<v.size()<<",\"rate_hz\":"<<r.rate_hz
         <<",\"total_uT\":"<<r.total_uT<<",\"jitter_p99\":"<<r.jitter_p99<<",\"max_gap_ratio\":"<<r.max_gap_ratio
         <<",\"repeat_fraction\":"<<r.repeat_fraction<<",\"blocks\":"<<r.blocks<<",\"plans_built\":"<<r.plans_built
         <<",\"fit50_uT\":";
        if(r.gate==Gate::ok)std::cout<<r.fit_uT;else std::cout<<"null";
        std::cout<<"}\n";
    } else if(std::string(argv[1])=="map"){
        if(header!="x,y,value")fail("wrong map header");
        std::vector<Point> pts;
        while(!(s=line(f)).empty()){
            Point p{};fields(s,p.x,p.y,p.value);
            if(pts.size()>=81)fail("too many points");
            pts.push_back(p);
        }
        auto map=std::make_unique<Map>();
        if(!map->fit(pts))fail("invalid grid");
        std::cout<<"x,y,kind,value,model_sd\n";
        for(int y=0;y<9;y++)for(int x=0;x<9;x++){
            auto r=map->predict(x,y);std::cout<<x<<','<<y<<',';
            if(r.kind==Kind::observed)std::cout<<"observed,"<<r.mean<<',';
            else if(r.kind==Kind::estimated)std::cout<<"estimated,"<<r.mean<<','<<r.model_sd;
            else std::cout<<"unavailable,,";
            std::cout<<'\n';
        }
    } else fail("unknown mode");
}
