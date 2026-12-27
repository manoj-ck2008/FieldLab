#include "fieldlab.hpp"
#include "map.hpp"
#include <cstdlib>
#include <iostream>
#include <memory>
#include <vector>
using namespace fieldlab;
#define CHECK(x) do { if(!(x)){std::cerr<<"failure at "<<__FILE__<<":"<<__LINE__<<" "<<#x<<"\n";std::exit(1);} ++seen;}while(false)
int seen=0;
std::vector<Sample> gen(int fs=200,int f=50){
    std::vector<Sample> v;
    for(int i=0;i<8*fs;i++){
        double t=i/double(fs), a=tau*f*t;
        v.push_back({2'000'000'000'000LL+std::llround(t*1e9),
            float(25+.1*t+std::cos(a)),float(-13+std::sin(a)),float(5-.008*t),3});
    }
    return v;
}
int main(){
    auto w=std::make_unique<Workspace>();
    auto run=[&](const auto& v){return analyse(v,*w);};
    auto a=gen();auto r=run(a);
    CHECK(r.gate==Gate::ok);CHECK(r.blocks==4);CHECK(std::abs(r.fit_uT-1)<2e-6);
    CHECK(r.plans_built==1);CHECK(run(a).plans_built==0);
    CHECK(analyse(a,*w,false).plans_built==4);
    CHECK(run(gen(80)).gate==Gate::slow);
    CHECK(run(gen(100)).gate==Gate::slow);
    CHECK(run(gen(180)).gate==Gate::ok);
    CHECK(std::abs(run(gen(200,150)).fit_uT-1)<2e-6); // indistinguishable alias
    a=gen();a[207].ns+=1;CHECK(run(a).plans_built>=2);
    a=gen();a[208].ns=a[207].ns;CHECK(run(a).gate==Gate::invalid);
    a=gen();a[0].x=std::numeric_limits<float>::quiet_NaN();CHECK(run(a).gate==Gate::invalid);
    a=gen();a[0].y=std::numeric_limits<float>::infinity();CHECK(run(a).gate==Gate::invalid);
    a=gen();a[10].ns=-1;CHECK(run(a).gate==Gate::invalid);
    a=gen();a.erase(a.begin()+250);CHECK(run(a).gate==Gate::gap);
    a=gen();a[201].accuracy=0;CHECK(run(a).gate==Gate::unreliable);
    a=gen();a.resize(900);CHECK(run(a).gate==Gate::too_short);
    a=gen();for(std::size_t i=1;i<a.size();i+=7)a[i].ns+=800000;
    CHECK(run(a).gate==Gate::irregular);
    a=gen();for(auto& v:a){v.x=3;v.y=4;v.z=0;}
    CHECK(run(a).gate==Gate::repeats);CHECK(run(a).total_uT==5);
    CHECK(run(std::vector<Sample>{}).gate==Gate::invalid);
    CHECK(run(std::vector<Sample>(capacity+1)).gate==Gate::invalid);
    auto m=std::make_unique<Map>();
    std::vector<Point> p={{1,0,10},{1,2,10},{0,1,10},{2,1,10}};
    CHECK(m->fit(p));auto est=m->predict(1,1);
    CHECK(est.kind==Kind::estimated);CHECK(std::abs(est.mean-10)<1e-10);CHECK(est.model_sd>0);
    CHECK(m->predict(0,0).kind==Kind::unavailable);CHECK(m->predict(1,0).kind==Kind::observed);
    CHECK(m->predict(1,0).mean==10);CHECK(m->predict(9,1).kind==Kind::unavailable);
    p.pop_back();CHECK(m->fit(p));CHECK(m->predict(1,1).kind==Kind::unavailable);
    p.push_back(p[0]);CHECK(!m->fit(p));CHECK(m->predict(1,0).kind==Kind::unavailable);
    p.back()={5,1,3};CHECK(m->fit(p));CHECK(m->predict(1,1).kind==Kind::unavailable);
    p.back()={-1,2,4};CHECK(!m->fit(p));
    p.clear();for(int i=0;i<81;i++)p.push_back({i%9,i/9,double(i)});
    CHECK(m->fit(p));for(auto v:p)CHECK(m->predict(v.x,v.y).mean==v.value);
    CHECK(!m->fit(p,{0,1,1,2}));CHECK(!m->fit({}));
    std::cout<<seen<<" native checks passed\n";
}
