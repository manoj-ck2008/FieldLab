#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <span>

namespace fieldlab {
// One scalar channel per model. Coordinate (column,row) in equal grid steps.
// Missing positions are absent from the input. A measured value always wins.
struct Point { int x,y; double value; };
enum class Kind { unavailable, observed, estimated };
struct Estimate { Kind kind=Kind::unavailable; double mean=0, model_sd=0; };
struct Params { double length=1.5, noise_ratio=0.1, signal_sd=1; int radius=2; };
class Map {
    static constexpr std::size_t max_points=81;
    using Vec=std::array<double,max_points>;
    std::array<Vec,max_points> l_{};
    std::array<Point,max_points> pts_{};
    Vec alpha_{}, one_{};
    std::size_t n_=0;
    Params p_{};
    double mean_=0, norm_=0;
    bool valid_=false;
    static bool in(int x,int y){return x>=0&&x<=8&&y>=0&&y<=8;}
    double kernel(int x,int y,Point v) const {
        const double dx=x-v.x,dy=y-v.y;
        const double d=std::sqrt(3.0*(dx*dx+dy*dy))/p_.length;
        return (1+d)*std::exp(-d);
    }
    void forward(Vec& v) const {
        for(std::size_t i=0;i<n_;++i){
            double a=v[i];
            for(std::size_t j=0;j<i;++j)a-=l_[i][j]*v[j];
            v[i]=a/l_[i][i];
        }
    }
    void solve(Vec& v) const {
        forward(v);
        for(std::size_t i=n_;i-->0;){
            double a=v[i];
            for(std::size_t j=i+1;j<n_;++j)a-=l_[j][i]*v[j];
            v[i]=a/l_[i][i];
        }
    }
public:
    bool fit(std::span<const Point> points,Params p={}) {
        valid_=false;
        if(points.empty()||points.size()>max_points||!(p.length>=.1&&p.length<=30)||
          !(p.noise_ratio>=1e-5&&p.noise_ratio<=10)||!(p.signal_sd>0&&p.signal_sd<1e8)
          ||p.radius<1||p.radius>8)return false;
        n_=points.size();p_=p; bool used[9][9]{};
        for(std::size_t i=0;i<n_;++i){
            const auto a=points[i];
            if(!in(a.x,a.y)||used[a.x][a.y]||!std::isfinite(a.value)||std::abs(a.value)>1e9)return false;
            used[a.x][a.y]=true;pts_[i]=a;
            for(std::size_t j=0;j<=i;++j){
                double h=kernel(a.x,a.y,pts_[j])+(i==j?p.noise_ratio*p.noise_ratio:0);
                for(std::size_t k=0;k<j;++k)h-=l_[i][k]*l_[j][k];
                if(i==j){if(!(h>1e-13))return false;l_[i][j]=std::sqrt(h);}
                else l_[i][j]=h/l_[j][j];
            }
            one_[i]=1;alpha_[i]=a.value;
        }
        solve(alpha_);solve(one_);
        norm_=0; double sum=0;
        for(std::size_t i=0;i<n_;++i){norm_+=one_[i];sum+=alpha_[i];}
        if(!(norm_>1e-12))return false;
        mean_=sum/norm_;
        for(std::size_t i=0;i<n_;++i)alpha_[i]-=mean_*one_[i];
        valid_=std::isfinite(mean_);return valid_;
    }
    Estimate predict(int x,int y) const {
        if(!valid_||!in(x,y))return {};
        bool left=false,right=false,above=false,below=false;
        for(std::size_t i=0;i<n_;++i){
            int dx=pts_[i].x-x,dy=pts_[i].y-y;
            if(!dx&&!dy)return {Kind::observed,pts_[i].value,0};
            if(!dy&&std::abs(dx)<=p_.radius){left|=dx<0;right|=dx>0;}
            if(!dx&&std::abs(dy)<=p_.radius){above|=dy<0;below|=dy>0;}
        }
        // Deliberately conservative support. No guessing along walls or across large gaps.
        if(!(left&&right&&above&&below))return {};
        Vec k{};double pred=mean_,w=1;
        for(std::size_t i=0;i<n_;++i){
            k[i]=kernel(x,y,pts_[i]);pred+=alpha_[i]*k[i];w-=one_[i]*k[i];
        }
        forward(k);
        double var=1+w*w/norm_;
        for(std::size_t i=0;i<n_;++i)var-=k[i]*k[i];
        if(var< -1e-9 || !std::isfinite(pred) || !std::isfinite(var))return {};
        return {Kind::estimated,pred,p_.signal_sd*std::sqrt(std::max(0.,var))};
    }
};
} // namespace fieldlab
