#include <whisper.h>
#include <algorithm>
#include <chrono>
#include <cmath>
#include <cstdint>
#include <iostream>
#include <memory>
#include <string>
#include <vector>
extern "C" void wk_research_set_audio_ctx(whisper_state *, int);
static void mute(ggml_log_level,const char *,void*) {}
using Clock = std::chrono::steady_clock;
static double ms(Clock::time_point start) {
    return std::chrono::duration<double,std::milli>(Clock::now()-start).count();
}
int main(int argc,char**argv) {
    if(argc!=3)return 2;
    whisper_log_set(mute,nullptr);
    auto setup=Clock::now();
    auto cp=whisper_context_default_params();cp.use_gpu=false;
    std::unique_ptr<whisper_context,decltype(&whisper_free)> ctx(whisper_init_from_file_with_params_no_state(argv[1],cp),whisper_free);
    auto vp=whisper_vad_default_context_params();vp.n_threads=1;vp.use_gpu=false;
    std::unique_ptr<whisper_vad_context,decltype(&whisper_vad_free)> vad(whisper_vad_init_from_file_with_params(argv[2],vp),whisper_vad_free);
    if(!ctx||!vad)return 3;
    const auto setup_ms=ms(setup);
    // Binary little-endian framed public PCM; length bound 20s; no text or labels input.
    while(true) {
        uint32_t n=0; if(!std::cin.read(reinterpret_cast<char*>(&n),4))break;
        if(n<1||n>320000)return 4;
        std::vector<int16_t> x(n); if(!std::cin.read(reinterpret_cast<char*>(x.data()),n*2))return 5;
        auto begin=Clock::now();
        whisper_vad_reset_state(vad.get());
        int first=-1,voiced=0,prefix_count=0;
        float frame[512]{};
        for(int at=0;at+512<=int(n)&&at<64000;at+=512) {
            for(int j=0;j<512;++j)frame[j]=x[at+j]/32768.0f;
            if(!whisper_vad_detect_speech_no_reset(vad.get(),frame,512)||whisper_vad_n_probs(vad.get())!=1)return 6;
            float p=whisper_vad_probs(vad.get())[0];
            if(p>=.5f) { if(first<0)first=at; ++voiced; }
            if(first>=0) {prefix_count=at-first+512;if(prefix_count>=40960)break;}
        }
        const auto vad_ms=ms(begin);
        if(first<0||prefix_count<20480||voiced<12) {
            std::cout<<"ABSTAIN "<<setup_ms<<" "<<vad_ms<<" "<<first<<" "<<prefix_count<<" "<<voiced<<"\n"<<std::flush;continue;
        }
        std::vector<float> pcm(prefix_count);
        for(int j=0;j<prefix_count;++j)pcm[j]=x[first+j]/32768.f;
        for(int context: {192,1500}) {
            auto start=Clock::now();
            std::unique_ptr<whisper_state,decltype(&whisper_free_state)> state(whisper_init_state(ctx.get()),whisper_free_state);
            if(!state||context>whisper_n_audio_ctx(ctx.get()))return 7;
            wk_research_set_audio_ctx(state.get(),context);
            if(whisper_pcm_to_mel_with_state(ctx.get(),state.get(),pcm.data(),prefix_count,4)!=0)return 8;
            std::vector<float> probs(whisper_lang_max_id()+1);
            const int id=whisper_lang_auto_detect_with_state(ctx.get(),state.get(),0,4,probs.data());
            if(id<0||id>=int(probs.size()))return 9;
            float second=0;
            for(int j=0;j<int(probs.size());++j)if(j!=id)second=std::max(second,probs[j]);
            if(!std::isfinite(probs[id])||!std::isfinite(second))return 10;
            const std::string top=whisper_lang_str(id);
            const std::string result=(top=="ko"||top=="en")&&probs[id]>=.8f&&probs[id]-second>=.4f?top:"abstain";
            std::cout<<"LID "<<context<<" "<<setup_ms<<" "<<vad_ms<<" "<<first<<" "<<prefix_count<<" "<<voiced<<" "<<top<<" "<<probs[id]<<" "<<second<<" "<<result<<" "<<ms(start)<<"\n"<<std::flush;
        }
        std::fill(pcm.begin(),pcm.end(),0);std::fill(x.begin(),x.end(),0);
    }
}
