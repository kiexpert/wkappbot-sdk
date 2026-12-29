// Host-only adapter for a patched scratch copy of the pinned existing LatticeRunner.
// Input pairs: 160 PCM16 samples + 1 PCM16 candidate mask per hop.
#include "lattice_runner.hpp"
#include <array>
#include <chrono>
#include <iostream>
#include <iomanip>
int main(int argc,char**argv) {
    wk::LatticeConfig cfg;cfg.max_tracks=1024;cfg.max_echo_tracks=1024;
    cfg.n_words=5;cfg.max_ttl=2;cfg.echo_shadow=true;cfg.tempo_adapt=true;
    cfg.collect_events=true;
    wk::LatticeRunner runner(cfg);runner.set_provisional_only(argc>1);
    std::array<int16_t,161> frame{};bool latch=false;int hops=0;
    auto start=std::chrono::steady_clock::now();
    while(std::cin.read(reinterpret_cast<char*>(frame.data()),sizeof(frame))) {
        latch=latch||frame[160]!=0;runner.set_external_candidate(latch);
        runner.step(frame.data());++hops;
        if((hops&1)==0)latch=false;
    }
    if(std::cin.gcount()!=0)return 2;
    auto& m=runner.finalize();
    auto ms=std::chrono::duration<double,std::milli>(std::chrono::steady_clock::now()-start).count();
    std::cout<<std::setprecision(12)<<"{\"hops\":"<<hops<<",\"ms\":"<<ms
      <<",\"raw\":"<<m.raw_candidates<<",\"accepted\":"<<m.accepted
      <<",\"rejected\":"<<m.rejected_votes<<",\"echo_suppressed\":"<<m.echo_suppressed
      <<",\"peak_tracks\":"<<m.peak_tracks<<",\"peak_echoes\":"<<m.peak_echoes
      <<",\"cap_hits\":"<<m.cap_hit_events<<",\"raw_ms\":[";
    bool first=true;
    for(const auto& e:runner.raw_events()) {
        if(!first)std::cout<<',';first=false;std::cout<<e.time_s*1000;
    }
    std::cout<<"],\"accepted_ms\":[";first=true;
    for(const auto& e:runner.accepted_events()){
        if(!first)std::cout<<',';first=false;std::cout<<e.time_s*1000;
    }
    std::cout<<"]}\n";
}
