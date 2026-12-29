#include "phase_residual_core.hpp"
#include <array>
#include <cassert>
#include <chrono>
#include <cmath>
#include <iostream>
#include <limits>
#include <random>
using namespace wkhush::research;
using C=std::complex<double>;
int main(){
    PhaseResidualCore c;
    std::array<C,257> s{};
    for(int i=0;i<20;++i){auto q=c.push(s);assert(q.flux==0&&q.complex_error==0&&q.novelty==0);}
    c.reset();
    for(int i=0;i<20;++i){
        s[17]=std::polar(1.,.7*i);
        auto q=c.push(s);
        if(i>=2){assert(q.complex_error<1e-12);assert(q.weighted_phase<1e-12);}
    }
    // Energy drops by 12 dB while observed phase differs; flux is zero.
    s[17]=std::polar(.25,.7*20+std::numbers::pi);
    auto q=c.push(s);
    assert(q.flux==0);assert(q.complex_error>1.2);assert(q.weighted_phase>.99);assert(q.novelty>10.);assert(q.phase_novelty>20.);
    c.reset();s={};s[8]={std::numeric_limits<double>::quiet_NaN(),1.};
    for(int i=0;i<20;++i){auto r=c.push(s);assert(std::isfinite(r.complex_error));}
    // Cross-check the scalar port on deterministic complex spectra streamed from a fixture.
    std::array<C,257> frame{};std::size_t rows=0;double maxerr=0;
    c.reset();
    double re,im;
    while(std::cin>>re>>im){
        frame[0]={re,im};
        for(std::size_t k=1;k<frame.size();++k){if(!(std::cin>>re>>im))return 2;frame[k]={re,im};}
        std::array<double,5> expected{};for(auto& v:expected)if(!(std::cin>>v))return 3;
        auto z=c.push(frame);std::array<double,5> actual{z.flux,z.complex_error,z.weighted_phase,z.novelty,z.phase_novelty};
        for(std::size_t k=0;k<5;++k){maxerr=std::max(maxerr,std::abs(actual[k]-expected[k]));assert(std::abs(actual[k]-expected[k])<1e-8);}
        ++rows;
    }
    std::cout<<"parity_rows="<<rows<<" max_abs_error="<<maxerr<<"\n";
    if(rows) return 0;
    c.reset();std::mt19937_64 rng(77);std::uniform_real_distribution<double> d(-1,1);
    for(auto& v:frame)v={d(rng),d(rng)};
    auto start=std::chrono::steady_clock::now();double sink=0;
    for(int i=0;i<100000;++i){frame[10]={std::sin(i*.13),std::cos(i*.13)};sink+=c.push(frame).complex_error;}
    const double ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
    std::cout<<"100000 frames ms="<<ms<<" checksum="<<sink<<"\n";
    return 0;
}
