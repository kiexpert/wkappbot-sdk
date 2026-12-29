#include "wk_shorthand_capi.h"
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <vector>

static int g_checks=0,g_failed=0;
// Counter macro instead of assert(): NDEBUG release builds still execute every check.
#define CHECK(cond) do { \
    ++g_checks; \
    if(!(cond)) { ++g_failed; std::printf("  FAIL: %s (line %d)\n", #cond, __LINE__); } \
} while(0)

static constexpr double pi=3.141592653589793;
static std::vector<int16_t> fixed_energy() {
    // Deliberate non-musical acoustic test tone bank, energy held fixed across a spectral switch.
    std::vector<int16_t> x(32000);
    for(size_t i=0;i<x.size();++i) {
        double t=i/16000.0;
        double a=std::cos(2*pi*450*t)+std::cos(2*pi*1250*t);
        double b=std::cos(2*pi*750*t)+std::cos(2*pi*2600*t);
        x[i]=(int16_t)std::lround(3200*(i<16000?a:b));
    }
    return x;
}
static void collect(const WkCapiEvent* e, void* user) {
    auto* out=static_cast<std::vector<WkCapiEvent>*>(user);
    out->push_back(*e);
}
static bool same_event(const WkCapiEvent& a,const WkCapiEvent& b) {
    // Compare meaningful fields, not unspecified padding bytes.
    return a.kind==b.kind && a.id==b.id && a.frame==b.frame && a.lang==b.lang &&
        a.time_s==b.time_s && a.valley==b.valley && a.period_s==b.period_s &&
        a.rms==b.rms && a.env==b.env && a.votes==b.votes && a.bootstrap==b.bootstrap &&
        a.parent_t==b.parent_t && a.delay_ms==b.delay_ms && a.sim==b.sim && a.wcorr==b.wcorr &&
        a.gain==b.gain && a.env_ratio==b.env_ratio && a.ratio_est==b.ratio_est &&
        a.direction==b.direction && std::equal(a.bc,a.bc+6,b.bc) && a.vtl_est==b.vtl_est &&
        a.t0_ms==b.t0_ms && a.ipc==b.ipc && a.mixed_guard==b.mixed_guard &&
        a.aligned_residual==b.aligned_residual;
}
int main() {
    auto x=fixed_energy();WkRunnerConfig cfg;wk_config_default(&cfg);cfg.phase0=1;cfg.echo_shadow=1;
    auto* a=wk_runner_create(&cfg);auto* b=wk_runner_create(&cfg);auto* c=wk_runner_create(&cfg);
    CHECK(a&&b&&c);
    if(!a||!b||!c) {
        if(a)wk_runner_destroy(a);if(b)wk_runner_destroy(b);if(c)wk_runner_destroy(c);
        std::printf("wk_resonance_candidate_test: checks=%d failed=%d -> FAIL\n",g_checks,g_failed);
        return 1;
    }
    wk_runner_set_resonance_enabled(b,0);
    std::vector<WkCapiEvent> av,bv,cv;
    wk_runner_set_callback(a,collect,&av);wk_runner_set_callback(b,collect,&bv);wk_runner_set_callback(c,collect,&cv);
    wk_runner_feed(a,x.data(),x.size());wk_runner_feed(b,x.data(),x.size());
    for(size_t n=0;n<x.size();n+=137)wk_runner_feed(c,x.data()+n,std::min<size_t>(137,x.size()-n));
    WkResonanceStats as{},bs{},cs{};wk_runner_get_resonance_stats(a,&as);wk_runner_get_resonance_stats(b,&bs);wk_runner_get_resonance_stats(c,&cs);
    CHECK(as.spawned>0 && as.strict_shape>0 && bs.spawned==0);
    CHECK(as.spawned==cs.spawned && as.shape==cs.shape && as.strict_shape==cs.strict_shape && as.peak==cs.peak);
    CHECK(as.active==cs.active && as.active<=1024 && as.cap_evictions==0);
    bool found=false;
    for(size_t i=0;i<as.active;++i) {
        WkResonanceCandidate r{},s{};
        CHECK(wk_runner_get_resonance_candidate(a,i,&r)==1 && wk_runner_get_resonance_candidate(c,i,&s)==1);
        CHECK(r.id==s.id && r.born_ms==s.born_ms && r.evidence==s.evidence && r.shape_score==s.shape_score && r.cross_support==s.cross_support);
        CHECK(r.born_ms<=2000 && r.last_support_ms>=r.born_ms);
        if((r.evidence&8u)&&r.born_ms>=1000&&r.born_ms<=1150)found=true;
    }
    CHECK(found); WkResonanceCandidate missing{};CHECK(!wk_runner_get_resonance_candidate(a,as.active,&missing));
    CHECK(av.size()==bv.size() && av.size()==cv.size());
    for(size_t i=0;i<av.size();++i)CHECK(same_event(av[i],bv[i])&&same_event(av[i],cv[i]));
    std::vector<int16_t> quiet(48000);wk_runner_feed(a,quiet.data(),quiet.size());
    wk_runner_get_resonance_stats(a,&as);CHECK(as.active==0 && as.expired==as.spawned);
    wk_runner_reset(c,nullptr);wk_runner_get_resonance_stats(c,&cs);CHECK(cs.spawned==0 && cs.active==0);
    wk_runner_feed(c,x.data(),x.size());wk_runner_get_resonance_stats(c,&cs);CHECK(cs.strict_shape>0);
    // The independent branch can use a weak FFT below the old -60dB power floor.
    wk_runner_reset(c,nullptr);
    for(auto& v:x)v=(int16_t)(v/160);
    wk_runner_feed(c,x.data(),x.size());wk_runner_get_resonance_stats(c,&cs);
    CHECK(cs.strict_shape>0);
    bool weak=false;
    for(size_t i=0;i<cs.active;++i) {
        WkResonanceCandidate r{};CHECK(wk_runner_get_resonance_candidate(c,i,&r));
        weak|=(r.evidence&8u) && r.born_ms>=1000 && r.born_ms<=1150;
    }
    CHECK(weak);
    wk_runner_destroy(a);wk_runner_destroy(b);wk_runner_destroy(c);
    std::printf("wk_resonance_candidate_test: checks=%d failed=%d -> %s\n",
                g_checks,g_failed,g_failed==0?"PASS":"FAIL");
    return g_failed==0?0:1;
}
