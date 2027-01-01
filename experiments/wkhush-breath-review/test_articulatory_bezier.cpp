#include "articulatory_bezier.hpp"
#include <chrono>
#include <cstdio>
#include <random>
using namespace wkhush::articulation_probe;
int main() {
    int checks=0,fail=0;
    auto check=[&](bool good,const char* what){++checks;if(!good){++fail;if(fail<10)std::fprintf(stderr,"%s\n",what);}};
    const Limits lim{{0.,1.},10.,100.};
    check(assess({.2,.3,.7,.8},.5,lim).valid,"valid");
    check(!assess({.2,.3,.7,.8},.5,lim).geometry_violated,"inside");
    check(!assess({.5,1.1,.5,.5},.5,lim).geometry_violated,"control outside, curve inside");
    check(assess({.2,2.,2.,.2},.5,lim).geometry_violated,"interior overshoot");
    check(!assess({0.,0.,0.,0.},.5,lim).geometry_violated,"closure allowed");
    check(assess(difference({.3,.1,.1,.3},{.1,.5,.5,.1}),.5,lim).geometry_violated,"crossing interior");
    check(assess({.2,.3,.7,.8},.01,lim).motion_penalty>0.,"short motion penalty");
    check(!assess({.2,.3,.7,.8},0.,lim).valid,"invalid time");
    check(!assess({.2,NAN,.7,.8},.5,lim).valid,"nan");
    check(!assess({.2,.3,.7,.8},.5,{{1.,0.},10.,100.}).valid,"bad limits");
    std::mt19937_64 rng(20261229);std::uniform_real_distribution<double> d(-2.,2.);
    double max_gap=0.;
    for(int i=0;i<10000;++i){
        Cubic q{d(rng),d(rng),d(rng),d(rng)}; const auto range=position_range(q);
        double lo=1e9,hi=-1e9,vel=0.,acc=0.; const double secs=.11;
        for(int k=0;k<=1000;++k){
            double u=k/1000.,v=1.-u,x=eval(q,u);lo=std::min(lo,x);hi=std::max(hi,x);
            vel=std::max(vel,std::abs(3.*(v*v*(q[1]-q[0])+2.*v*u*(q[2]-q[1])+u*u*(q[3]-q[2]))/secs));
            acc=std::max(acc,std::abs(6.*(v*(q[2]-2.*q[1]+q[0])+u*(q[3]-2.*q[2]+q[1]))/(secs*secs)));
        }
        auto e=assess(q,secs,lim); check(e.valid,"random valid");
        check(range.lo<=lo+1e-10&&range.hi>=hi-1e-10,"analytic envelope");
        check(e.max_velocity>=vel-1e-9&&std::abs(e.max_acceleration-acc)<1e-8,"derivative envelope");
        max_gap=std::max({max_gap,lo-range.lo,range.hi-hi});
    }
    std::array<Cubic,1024> track{};for(auto& q:track)q={d(rng),d(rng),d(rng),d(rng)};
    double sum=0.;auto begin=std::chrono::steady_clock::now();
    for(int k=0;k<1000;++k)for(auto& q:track){q[1]+=((k&1)?-1.:1.)*1e-7;sum+=assess(q,.11,lim).motion_penalty;}
    double elapsed=std::chrono::duration<double,std::micro>(std::chrono::steady_clock::now()-begin).count();
    std::printf("checks=%d fail=%d dense_max_gap=%.8g 1024x1000_us=%.3f us_per_1024=%.3f sum=%.5f\n",checks,fail,max_gap,elapsed,elapsed/1000.,sum);
    return fail?1:0;
}
