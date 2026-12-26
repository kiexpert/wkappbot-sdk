#include "whisper.h"
#include <algorithm>
#include <chrono>
#include <cstdint>
#include <iostream>
#include <memory>
#include <string>
#include <vector>
static void put32(uint32_t x){for(int i=3;i>=0;--i)std::cout.put(char((x>>(8*i))&255));}
static void put64(uint64_t x){for(int i=7;i>=0;--i)std::cout.put(char((x>>(8*i))&255));}
static uint64_t us(std::chrono::steady_clock::time_point t){return std::chrono::duration_cast<std::chrono::microseconds>(std::chrono::steady_clock::now()-t).count();}
int main(int argc,char** argv){
 if(argc!=3)return 2;std::string lang=argv[2];if(lang!="ko"&&lang!="auto"&&lang!="en")return 2;
 try{
 whisper_log_set([](enum ggml_log_level,const char*,void*){},nullptr);
 auto cp=whisper_context_default_params();cp.use_gpu=false;auto start=std::chrono::steady_clock::now();
 auto ctx=std::unique_ptr<whisper_context,decltype(&whisper_free)>(whisper_init_from_file_with_params_no_state(argv[1],cp),whisper_free);
 if(!ctx||!whisper_is_multilingual(ctx.get()))return 3;std::cout.write("WKLP",4);put64(us(start));std::cout.flush();
 unsigned char h[4];while(std::cin.read(reinterpret_cast<char*>(h),4)){
 uint32_t n=(uint32_t(h[0])<<24)|(uint32_t(h[1])<<16)|(uint32_t(h[2])<<8)|h[3];if(n<1||n>288000)return 4;
 std::vector<unsigned char> raw(n*2);if(!std::cin.read(reinterpret_cast<char*>(raw.data()),raw.size()))return 4;
 std::vector<float>x(n);for(uint32_t i=0;i<n;++i)x[i]=int16_t(uint16_t(raw[i*2])|(uint16_t(raw[i*2+1])<<8))/32768.f;
 auto p=whisper_full_default_params(WHISPER_SAMPLING_GREEDY);p.n_threads=4;p.language=lang.c_str();p.translate=false;p.no_context=true;p.no_timestamps=true;p.print_special=p.print_progress=p.print_realtime=p.print_timestamps=false;p.audio_ctx=std::min(1500,std::max(64,(int(n)/320+64+63)/64*64));
 auto whole=std::chrono::steady_clock::now();auto state=std::unique_ptr<whisper_state,decltype(&whisper_free_state)>(whisper_init_state(ctx.get()),whisper_free_state);if(!state)return 5;
 auto t=std::chrono::steady_clock::now();int rc=whisper_full_with_state(ctx.get(),state.get(),p,x.data(),int(n));auto dec=us(t);std::string text;
 if(!rc)for(int i=0;i<whisper_full_n_segments_from_state(state.get());++i){const char*s=whisper_full_get_segment_text_from_state(state.get(),i);if(!s)return 6;text+=s;if(text.size()>8192)return 6;}
 put32(uint32_t(rc));put32(uint32_t(text.size()));put64(dec);put64(us(whole));std::cout.write(text.data(),text.size());std::cout.flush();
 std::fill(raw.begin(),raw.end(),0);std::fill(x.begin(),x.end(),0);std::fill(text.begin(),text.end(),0);
 }return std::cin.eof()&&std::cin.gcount()==0?0:7;}catch(...){return 8;}
}
