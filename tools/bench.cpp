#include "fieldlab.hpp"
#include "map.hpp"
#include <chrono>
#include <cstdlib>
#include <iostream>
#include <memory>
#include <string_view>
#include <vector>
using namespace fieldlab;
using Clock=std::chrono::steady_clock;
volatile double keeper=0;
template<class F> void bench(std::string_view name,int batch,F fn){
    for(int j=0;j<40;j++)keeper=fn(j);
    std::array<double,301> v{};
    for(double& n:v){
        const auto start=Clock::now();
        for(int j=0;j<batch;j++){keeper=fn(j);}
        const auto stop=Clock::now();
        n=std::chrono::duration<double,std::nano>(stop-start).count()/batch;
    }
    std::sort(v.begin(),v.end());
    std::cout<<name<<","<<batch<<","<<v[150]<<","<<v[285]<<","<<v[297]<<"\n";
}
int main(){
    std::cout<<"operation,batch,median_ns_per_op,p95_ns_per_op,p99_ns_per_op\n";
    auto w=std::make_unique<Workspace>();std::vector<Sample> v;
    for(int i=0;i<2000;i++){
        const double t=i*.005;
        v.push_back({i*5'000'000LL,float(25+std::cos(tau*50*t)),float(-13+std::sin(tau*50*t)),float(38+t*.001),3});
    }
    auto block=std::span(v).first(400);
    bench("projection_rebuild_400",8,[&](int i){v[1].z=float(38+i*.001);w->projection.build(block);return w->projection.project(block);});
    bench("projection_checked_reuse_400",32,[&](int i){v[1].z=float(38+i*.001);if(!w->projection.matches(block))std::abort();return w->projection.project(block);});
    bench("analysis_uncached_2000",2,[&](int i){v[1].z=float(38+i*.001);return analyse(v,*w,false).fit_uT;});
    bench("analysis_cached_2000",2,[&](int i){v[1].z=float(38+i*.001);return analyse(v,*w,true).fit_uT;});
    for(int i=1;i<2000;i++)v[i].ns+=std::int64_t(22000*std::cos(i*.37));
    bench("analysis_jittered_2000",2,[&](int i){v[1].z=float(38+i*.001);auto res=analyse(v,*w);if(res.gate!=Gate::ok)std::abort();return res.fit_uT;});
    auto m=std::make_unique<Map>();std::vector<Point> p;
    for(int i=0;i<81;i++)if(!(i%9%2 && i/9%2))p.push_back({i%9,i/9,std::sin(i*.47)});
    bench("map_fit_plus_one_query_65",1,[&](int i){p[0].value=keeper*.001+i;if(!m->fit(p))std::abort();return m->predict(1,1).mean;});
    bench("map_query_one_65",32,[&](int i){auto r=m->predict(1+2*(i%4),1+2*(i/4%4));return r.mean+r.model_sd;});
    std::cerr<<"workspace_bytes="<<sizeof(Workspace)<<" map_bytes="<<sizeof(Map)<<"\n";
}
