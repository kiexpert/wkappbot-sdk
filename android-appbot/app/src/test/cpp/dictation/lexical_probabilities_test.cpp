// Host fixture, compiled with the same pinned whisper.h. Only state accessor
// implementations are mocked; real decoder behavior requires a model test.
#include "../../../main/cpp/dictation/lexical_probabilities.h"
#include <cassert>
#include <limits>
#include <vector>
struct whisper_context {};
struct Token { int id; float p; };
struct whisper_state { std::vector<std::vector<Token>> segments; };
extern "C" whisper_token whisper_token_eot(whisper_context *) { return 100; }
extern "C" int whisper_full_n_segments_from_state(whisper_state *s) { return (int)s->segments.size(); }
extern "C" int whisper_full_n_tokens_from_state(whisper_state *s, int i) { return (int)s->segments.at(i).size(); }
extern "C" whisper_token whisper_full_get_token_id_from_state(whisper_state *s, int i, int t) { return s->segments.at(i).at(t).id; }
extern "C" float whisper_full_get_token_p_from_state(whisper_state *s, int i, int t) { return s->segments.at(i).at(t).p; }

int main() {
    using namespace wk_dictation;
    whisper_context context;
    std::array<float,kLexicalCapacity> out{};
    whisper_state s{{{{99,.25f},{100,-1.f},{101,-1.f},{2,1.f}},{{10,0.f}}}};
    assert(collect_lexical_probabilities(&context,&s,out.data())==3);
    assert(out[0]==.25f && out[1]==1.f && out[2]==0.f);
    s.segments = {{{100,.5f},{101,.2f}}};
    assert(collect_lexical_probabilities(&context,&s,out.data())==-1);
    s.segments.clear();
    assert(collect_lexical_probabilities(&context,&s,out.data())==-1);
    for (float p : {std::numeric_limits<float>::quiet_NaN(), std::numeric_limits<float>::infinity(), -.01f, 1.01f}) {
        s.segments = {{{2,.6f},{1,p}}};
        assert(collect_lexical_probabilities(&context,&s,out.data())==-1);
    }
    s.segments={{{-1,.6f}}};
    assert(collect_lexical_probabilities(&context,&s,out.data())==-1);
    s.segments={std::vector<Token>(kLexicalCapacity, {1,.7f})};
    assert(collect_lexical_probabilities(&context,&s,out.data())==kLexicalCapacity);
    s.segments[0].push_back({100,.01f});
    assert(collect_lexical_probabilities(&context,&s,out.data())==kLexicalCapacity);
    s.segments[0].push_back({1,.7f});
    assert(collect_lexical_probabilities(&context,&s,out.data())==-1);
    assert(collect_lexical_probabilities(nullptr,&s,out.data())==-1);
    assert(collect_lexical_probabilities(&context,nullptr,out.data())==-1);
    assert(collect_lexical_probabilities(&context,&s,nullptr)==-1);
}
