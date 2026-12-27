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

    // P02 v2 ABI, quantiles, independent quality flags, and frequency cache key checks.
    auto a2=gen();
    auto r1=analyse(a2,*w,false);
    auto r2=analyse_v2(a2,*w,false);
    CHECK(r2.status==BridgeStatus::ok);
    CHECK(r2.gate==r1.gate);
    CHECK(r2.count==a2.size());
    CHECK(r2.blocks==r1.blocks);
    CHECK(r2.rate_hz==r1.rate_hz);
    CHECK(r2.total_uT==r1.total_uT);
    CHECK(r2.fit_uT==r1.fit_uT);
    CHECK((r2.presence_mask & presence::fit_50hz)!=0);
    CHECK((r2.presence_mask & presence::slow_quantiles)!=0);
    CHECK(r2.total_q10_uT<=r2.total_uT && r2.total_uT<=r2.total_q90_uT);
    CHECK(r2.total_mad_uT>=0.0);
    auto enc=encode_v2(r2);
    CHECK(enc.size()==abi_v2_slots && enc[0]==2.0 && enc[1]==0.0 && enc[3]==0.0);
    // Multiple simultaneous failure flags preserved independently.
    auto combo=gen(100); combo[5].accuracy=0; combo.resize(400);
    auto rc=analyse_v2(combo,*w);
    CHECK(rc.gate==Gate::unreliable);
    CHECK((rc.quality_flags & quality_bits::unreliable)!=0);
    CHECK((rc.quality_flags & quality_bits::slow)!=0);
    CHECK((rc.quality_flags & quality_bits::too_short)!=0);
    CHECK((rc.presence_mask & presence::fit_50hz)==0);
    auto encc=encode_v2(rc);
    CHECK(std::isnan(encc[19]));
    // Bad count status codes.
    CHECK(analyse_v2(std::vector<Sample>(4),*w).status==BridgeStatus::bad_count);
    CHECK(analyse_v2(std::vector<Sample>(capacity+1),*w).status==BridgeStatus::bad_count);
    // Frequency cache key rejects reusing a 50 Hz plan for 60 Hz.
    Projection pkey;
    CHECK(pkey.build(std::span(a2).first(400),50.0));
    CHECK(pkey.matches(std::span(a2).first(400),50.0));
    CHECK(!pkey.matches(std::span(a2).first(400),60.0));
    // Boundary counts 5 and 8192.
    std::vector<Sample> s5(5);
    for(int i=0;i<5;++i) s5[i]={i*5'000'000LL,0.f,0.f,0.f,3};
    auto r5=analyse_v2(s5,*w);
    CHECK(r5.status==BridgeStatus::ok && r5.gate==Gate::repeats && r5.total_uT==0.0);
    std::vector<Sample> s8192(capacity);
    for(std::size_t i=0;i<capacity;++i) s8192[i]={static_cast<std::int64_t>(i)*5'000'000LL,1.f,0.f,0.f,3};
    CHECK(analyse_v2(s8192,*w).status==BridgeStatus::ok);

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
