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
using Clock=std::chrono::steady_clock;
static void mute(ggml_log_level,const char*,void*){}
static double ms(Clock::time_point t){return std::chrono::duration<double,std::milli>(Clock::now()-t).count();}
constexpr int min_prefix=20480,max_prefix=40960,max_scan=64000,min_voiced=12;
constexpr double first_budget_ms=1500,total_budget_ms=2700;
struct Prefix {int first=-1,end=0,count=0,voiced=0;double cost=0; bool valid()const{return first>=0&&count>=min_prefix&&voiced>=min_voiced;}};
struct LID {std::string top="none",decision="abstain";float p=0,second=0;double cost=0;};
static bool koen(const std::string& s){return s=="ko"||s=="en";}
static bool eligible(bool valid,const LID& l,double cost,int remaining){
    return valid&&l.decision=="abstain"&&koen(l.top)&&cost<=first_budget_ms&&remaining>=min_prefix;
}
static std::string resolve(const LID& first,const LID& second,double cost){
    return first.decision=="abstain"&&koen(first.top)&&second.decision==first.top&&cost<=total_budget_ms?first.top:"abstain";
}
static int selftest(){
    LID a{"en","abstain",.7f,.2f,800}, b{"en","en",.95f,.01f,900}, k{"ko","ko",.95f,.01f,850};
    if(!eligible(true,a,1000,40960)||eligible(false,a,1000,40960)||eligible(true,b,1000,40960)||
       eligible(true,a,1501,40960)||eligible(true,a,1000,20479)||eligible(true,LID{"fr","abstain",.7f,.2f,500},1000,40960))return 11;
    if(resolve(a,b,2000)!="en"||resolve(a,k,2000)!="abstain"||resolve(a,b,2701)!="abstain"||
       resolve(a,LID{},2000)!="abstain"||resolve(b,b,2000)!="abstain")return 12;
    std::cout<<"PASS 11 policy boundaries\n";return 0;
}
static Prefix collect(whisper_vad_context* vad,const std::vector<int16_t>&x,int start){
    Prefix p; p.end=start;
    auto t=Clock::now();
    float frame[512]{};
    for(int at=start;at+512<=int(x.size())&&at<start+max_scan;at+=512){
        for(int j=0;j<512;++j)frame[j]=x[at+j]/32768.0f;
        if(!whisper_vad_detect_speech_no_reset(vad,frame,512)||whisper_vad_n_probs(vad)!=1)throw 6;
        p.end=at+512;
        if(whisper_vad_probs(vad)[0]>=.5f){if(p.first<0)p.first=at;++p.voiced;}
        if(p.first>=0){p.count=p.end-p.first;if(p.count>=max_prefix)break;}
    }
    p.cost=ms(t);return p;
}
static LID classify(whisper_context*ctx,const Prefix&p,const std::vector<int16_t>&x){
    LID l; auto t=Clock::now();
    std::vector<float> pcm(p.count);
    for(int i=0;i<p.count;++i)pcm[i]=x[p.first+i]/32768.f;
    std::unique_ptr<whisper_state,decltype(&whisper_free_state)> state(whisper_init_state(ctx),whisper_free_state);
    if(!state||192>whisper_n_audio_ctx(ctx))throw 7;
    wk_research_set_audio_ctx(state.get(),192);
    if(whisper_pcm_to_mel_with_state(ctx,state.get(),pcm.data(),p.count,4)!=0)throw 8;
    std::vector<float> probs(whisper_lang_max_id()+1);
    int id=whisper_lang_auto_detect_with_state(ctx,state.get(),0,4,probs.data());
    if(id<0||id>=int(probs.size()))throw 9;
    l.p=probs[id];for(int j=0;j<int(probs.size());++j)if(j!=id)l.second=std::max(l.second,probs[j]);
    if(!std::isfinite(l.p)||!std::isfinite(l.second))throw 10;
    l.top=whisper_lang_str(id);
    if(koen(l.top)&&l.p>=.8f&&l.p-l.second>=.4f)l.decision=l.top;
    std::fill(pcm.begin(),pcm.end(),0);l.cost=ms(t);return l;
}
static void line(const char* name,const Prefix&p,const LID& l){
    std::cout<<name<<" "<<p.first<<" "<<p.end<<" "<<p.count<<" "<<p.voiced<<" "<<p.cost<<" "<<l.top<<" "<<l.p<<" "<<l.second<<" "<<l.decision<<" "<<l.cost<<"\n";
}
int main(int argc,char**argv){
    if(argc==2&&std::string(argv[1])=="--self-test")return selftest();
    if(argc!=3)return 2;
    whisper_log_set(mute,nullptr);auto setup=Clock::now();
    auto cp=whisper_context_default_params();cp.use_gpu=false;
    std::unique_ptr<whisper_context,decltype(&whisper_free)> ctx(whisper_init_from_file_with_params_no_state(argv[1],cp),whisper_free);
    auto vp=whisper_vad_default_context_params();vp.n_threads=1;vp.use_gpu=false;
    std::unique_ptr<whisper_vad_context,decltype(&whisper_vad_free)> vad(whisper_vad_init_from_file_with_params(argv[2],vp),whisper_vad_free);
    if(!ctx||!vad)return 3;
    const double setup_ms=ms(setup);
    try{
        for(;;){
            uint32_t n=0;if(!std::cin.read(reinterpret_cast<char*>(&n),4))break;
            if(n<1||n>320000)return 4;
            std::vector<int16_t>x(n);if(!std::cin.read(reinterpret_cast<char*>(x.data()),n*2))return 5;
            whisper_vad_reset_state(vad.get());
            Prefix a=collect(vad.get(),x,0);LID first;
            if(a.valid())first=classify(ctx.get(),a,x);
            line("FIRST",a,first);
            double cost=a.cost+first.cost;std::string final=first.decision,reason;
            if(!a.valid())reason="vad_or_short";
            else if(first.decision!="abstain")reason="first_confident";
            else if(!koen(first.top))reason="first_non_target";
            else if(cost>first_budget_ms)reason="first_budget";
            else if(int(n)-a.end<min_prefix)reason="insufficient_remaining";
            else if(eligible(a.valid(),first,cost,int(n)-a.end)){
                Prefix b=collect(vad.get(),x,a.end);LID second;
                cost+=b.cost;
                if(!b.valid())reason="second_vad_or_short";
                else if(cost>first_budget_ms)reason="second_scan_budget";
                else{
                    second=classify(ctx.get(),b,x);cost+=second.cost;
                    final=resolve(first,second,cost);
                    reason=cost>total_budget_ms?"total_budget":(final!="abstain"?"agreement":"second_uncertain_or_disagreement");
                }
                line("SECOND",b,second);
            }else reason="not_eligible";
            std::cout<<"RESULT "<<reason<<" "<<final<<" "<<cost<<" "<<setup_ms<<"\n"<<std::flush;
            std::fill(x.begin(),x.end(),0);
        }
    }catch(int e){return e;}
}
