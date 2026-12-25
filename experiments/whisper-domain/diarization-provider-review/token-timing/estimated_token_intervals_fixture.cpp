// Real pinned header + deterministic fake completed-state getters: no runtime,
// model, audio, native inference accuracy or timing-quality evidence.
#include "estimated_token_intervals.h"
#include <cassert>
#include <iostream>
#include <vector>

struct whisper_context {};
struct Segment { int64_t t0,t1; std::vector<whisper_token_data> tokens; };
struct whisper_state { std::vector<Segment> segments; int vad = 0; bool mismatch = false; };

extern "C" int whisper_full_n_vad_segments_from_state(whisper_state *s) { return s->vad; }
extern "C" whisper_token whisper_token_eot(whisper_context *) { return 500; }
extern "C" int whisper_full_n_segments_from_state(whisper_state *s) { return (int)s->segments.size(); }
extern "C" int64_t whisper_full_get_segment_t0_from_state(whisper_state *s,int i) { return s->segments.at(i).t0; }
extern "C" int64_t whisper_full_get_segment_t1_from_state(whisper_state *s,int i) { return s->segments.at(i).t1; }
extern "C" int whisper_full_n_tokens_from_state(whisper_state *s,int i) { return (int)s->segments.at(i).tokens.size(); }
extern "C" whisper_token whisper_full_get_token_id_from_state(whisper_state *s,int i,int t) { return s->segments.at(i).tokens.at(t).id; }
extern "C" whisper_token_data whisper_full_get_token_data_from_state(whisper_state *s,int i,int t) {
    auto d = s->segments.at(i).tokens.at(t);
    if (s->mismatch) ++d.id;
    return d;
}
whisper_token_data tok(int id,int64_t a,int64_t b) {
    whisper_token_data d{}; d.id=id; d.t0=a; d.t1=b; d.t_dtw=-1; return d;
}

int main() {
    using namespace wk_token_review;
    whisper_context ctx;
    whisper_full_params p{};
    p.token_timestamps=true;
    Extent e{2,7,32000,16000,48000};
    const auto initial = whisper_state{{{0,50,{tok(501,0,0),tok(4,0,20),tok(5,20,50),tok(502,50,50)}},{55,100,{tok(6,55,100)}}}};
    auto s=initial;
    auto ok=[&]{return estimate(&ctx,&s,p,e,true);};
    int checks=0;
    auto reject=[&]{assert(!ok()); ++checks;};
    auto reset=[&]{s=initial; p={}; p.token_timestamps=true; e={2,7,32000,16000,48000};};
    auto b=ok();
    assert(b && b->count==3 && b->epoch==2 && b->operation==7 &&
           b->estimated[0].token==1 && b->estimated[0].start==32000 &&
           b->estimated[0].end==35200 && b->estimated[2].start==40800 &&
           b->estimated[2].end==48000 && b->estimated[2].lexical_ordinal==2 &&
           !Interval::source_eligible);
    ++checks;
    p.no_timestamps=true; reject(); reset();
    p.token_timestamps=false; reject(); reset();
    p.offset_ms=1; reject(); reset();
    p.duration_ms=1; reject(); reset();
    p.vad=true; reject(); reset();
    s.vad=1; reject(); reset();
    assert(!estimate(&ctx,&s,p,e,false)); ++checks;
    assert(!estimate(nullptr,&s,p,e,true)); ++checks;
    assert(!estimate(&ctx,nullptr,p,e,true)); ++checks;
    e.accepted_end--; reject(); reset();
    e.accepted_start=-1; reject(); reset();
    e.epoch=-1; reject(); reset();
    e.operation=-1; reject(); reset();
    e.retained_count=0; reject(); reset();
    e.retained_count=kMaxRetained+1; reject(); reset();
    e.accepted_start=INT64_MAX-100; e.accepted_end=INT64_MAX; reject(); reset();
    s.segments[0].tokens[1].t0=-1; reject(); reset();
    s.segments[0].tokens[1].t1=0; reject(); reset();
    s.segments[0].tokens[2].t0=19; reject(); reset();
    s.segments[0].tokens[2].t1=51; reject(); reset();
    s.segments[1].t0=49; reject(); reset();
    s.segments[1].t1=101; reject(); reset();
    e.retained_count=15999; e.accepted_end=47999; reject(); reset(); // partial sample-tick
    s.mismatch=true; reject(); reset();
    s.segments[0].tokens[0].id=-1; reject(); reset();
    s.segments.clear(); reject(); reset();
    s.segments={{0,50,{tok(501,0,0)}}}; reject(); reset();
    s.segments[0].tokens.resize(kMaxAllTokens+1,tok(501,0,0)); reject(); reset();
    s.segments.resize(kMaxSegments+1,s.segments[0]); reject(); reset();
    // DTW point alone cannot authorize a duration or replace unavailable bounds.
    s.segments[0].tokens[1].t_dtw=10;
    s.segments[0].tokens[1].t0=-1;
    s.segments[0].tokens[1].t1=-1;
    reject(); reset();
    std::cout<<"ESTIMATED_INTERVAL_FIXTURE_PASS "<<checks<<" checks\n";
}
