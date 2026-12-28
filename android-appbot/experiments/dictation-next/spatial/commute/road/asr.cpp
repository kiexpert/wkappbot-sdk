#include "whisper.h"
#include <algorithm>
#include <fstream>
#include <iostream>
#include <vector>
#include <memory>
#include <chrono>
void mute(enum ggml_log_level,const char*,void*) {}
int main(int argc,char**argv){
 if(argc==1){std::cout<<"Usage: asr MODEL PUBLIC_PCM... (scratch only)\n";return 0;} if(argc<3)return 2;whisper_log_set(mute,nullptr);
 auto cp=whisper_context_default_params();cp.use_gpu=false;
 auto ctx=std::unique_ptr<whisper_context,decltype(&whisper_free)>(whisper_init_from_file_with_params_no_state(argv[1],cp),whisper_free);
 if(!ctx)return 3;
 for(int k=2;k<argc;k++){
  std::ifstream f(argv[k],std::ios::binary);std::vector<int16_t> p;int16_t v;while(f.read((char*)&v,2))p.push_back(v);
  std::vector<float>x(p.size());for(size_t i=0;i<x.size();i++)x[i]=p[i]/32768.f;
  auto prm=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);prm.n_threads=4;prm.no_context=true;prm.no_timestamps=true;prm.translate=false;prm.print_special=prm.print_progress=prm.print_realtime=prm.print_timestamps=false;
  std::string name=argv[k];prm.language=(name.find("_0_")!=std::string::npos||name.find("_1_")!=std::string::npos)?"en":"ko"; // override via exact field below
  // filename eval_noise_speech_mode; speech ids 0,1 English / 2,3 Korean
  size_t a=name.find('_'), b=name.find('_',a+1);int si=atoi(name.c_str()+b+1);prm.language=si<2?"en":"ko";
  prm.audio_ctx=std::min(1500,(static_cast<int>(x.size())/320+64+63)/64*64);
  auto state=std::unique_ptr<whisper_state,decltype(&whisper_free_state)>(whisper_init_state(ctx.get()),whisper_free_state);
  auto t=std::chrono::steady_clock::now();int rc=whisper_full_with_state(ctx.get(),state.get(),prm,x.data(),x.size());auto ms=std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now()-t).count();
  std::string text; if(!rc)for(int s=0;s<whisper_full_n_segments_from_state(state.get());s++)text+=whisper_full_get_segment_text_from_state(state.get(),s);
  std::replace(text.begin(),text.end(),'\n',' ');std::cout<<name<<"\t"<<rc<<"\t"<<ms<<"\t"<<text<<std::endl;
 }
}
