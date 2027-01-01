#include "wk_shorthand_capi.h"
#include <array>
#include <chrono>
#include <cstdio>
#include <cstdlib>
#include <vector>
#include <algorithm>
struct Events{std::vector<WkCapiEvent> rows;};
static void on_event(const WkCapiEvent* e,void* p){static_cast<Events*>(p)->rows.push_back(*e);}
static bool same(const WkCapiEvent&a,const WkCapiEvent&b){
 return a.kind==b.kind&&a.lang==b.lang&&a.id==b.id&&a.frame==b.frame&&a.time_s==b.time_s&&
 a.valley==b.valley&&a.period_s==b.period_s&&a.rms==b.rms&&a.env==b.env&&a.votes==b.votes&&
 a.bootstrap==b.bootstrap&&a.parent_t==b.parent_t&&a.delay_ms==b.delay_ms&&a.sim==b.sim&&
 a.wcorr==b.wcorr&&a.gain==b.gain&&a.env_ratio==b.env_ratio&&a.ratio_est==b.ratio_est&&
 a.direction==b.direction&&std::equal(a.bc,a.bc+6,b.bc)&&a.vtl_est==b.vtl_est&&a.t0_ms==b.t0_ms&&
 a.ipc==b.ipc&&a.mixed_guard==b.mixed_guard&&a.aligned_residual==b.aligned_residual;
}
int main(){
 WkRunnerConfig cfg;wk_config_default(&cfg);cfg.phase0=1;cfg.tempo_adapt=1;cfg.echo_shadow=1;cfg.max_tracks=1024;cfg.max_echo_tracks=1024;cfg.n_words=5;
 auto* a=wk_runner_create(&cfg);auto* b=wk_runner_create(&cfg);if(!a||!b)return 2;
 wk_runner_set_resonance_enabled(b,0);Events ae,be;wk_runner_set_callback(a,on_event,&ae);wk_runner_set_callback(b,on_event,&be);
 std::array<int16_t,160> hop{};std::vector<WkResonanceCandidate> cand;uint64_t last=0;double ma=0,mb=0;size_t hops=0,n;
 while((n=std::fread(hop.data(),sizeof(int16_t),hop.size(),stdin))>0){
  std::fill(hop.begin()+n,hop.end(),0);
  auto t=std::chrono::steady_clock::now();wk_runner_feed(a,hop.data(),160);
  auto m=std::chrono::steady_clock::now();wk_runner_feed(b,hop.data(),160);
  auto u=std::chrono::steady_clock::now();ma+=std::chrono::duration<double,std::milli>(m-t).count();mb+=std::chrono::duration<double,std::milli>(u-m).count();
  WkResonanceStats s{};wk_runner_get_resonance_stats(a,&s);
  if(s.spawned!=last){if(s.spawned!=last+1||s.active==0)return 3;WkResonanceCandidate c{};if(!wk_runner_get_resonance_candidate(a,s.active-1,&c))return 4;cand.push_back(c);last=s.spawned;}
  ++hops;
 }
 if(ae.rows.size()!=be.rows.size())return 5;for(size_t i=0;i<ae.rows.size();++i)if(!same(ae.rows[i],be.rows[i]))return 6;
 WkResonanceStats s{};wk_runner_get_resonance_stats(a,&s);
 std::printf("{\"hops\":%zu,\"enabled_ms\":%.6f,\"disabled_ms\":%.6f,\"peak\":%u,\"cap\":%llu,\"old_event_rows\":%zu,\"candidates\":[",hops,ma,mb,s.peak,(unsigned long long)s.cap_evictions,ae.rows.size());
 bool first=true;for(auto&c:cand){if(!first)std::printf(",");first=false;std::printf("[%lld,%u,%.5f]",(long long)c.born_ms,c.evidence,c.shape_score);}
 std::printf("],\"accepted\":[");first=true;for(auto&e:ae.rows)if(e.kind==WK_CAPI_EV_SYLLABLE){if(!first)std::printf(",");first=false;std::printf("%.0f",e.time_s*1000+20);}
 std::puts("]}");wk_runner_destroy(a);wk_runner_destroy(b);
}
