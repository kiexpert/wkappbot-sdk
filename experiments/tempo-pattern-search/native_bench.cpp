#include "pattern_index.hpp"
#include <chrono>
#include <fstream>
#include <iomanip>
#include <iostream>
#include <numeric>
#include <string>
template<class T> void read(std::ifstream& is,T& v){is.read(reinterpret_cast<char*>(&v),sizeof(T));if(!is)throw std::runtime_error("truncated fixture");}
template<class T,std::size_t N> void read(std::ifstream& is,std::array<T,N>& v){is.read(reinterpret_cast<char*>(v.data()),N*sizeof(T));if(!is)throw std::runtime_error("truncated fixture");}
int main(int ac,char**av){
 if(ac!=2)return 2;std::ifstream in(av[1],std::ios::binary); uint32_t n,nq;read(in,n);read(in,nq);
 if(n<32||n>11172||!nq||nq>10000)return 3;wk::PatternIndex engine;std::vector<wk::Ref> refs(n);
 for(auto&r:refs){read(in,r.cp);read(in,r.t);read(in,r.tw);read(in,r.l);read(in,r.lw);}
 engine.install(std::move(refs));
 std::vector<wk::Query> q(nq);std::vector<uint32_t> expected(nq),expected_full(nq),expected_short(nq);
 for(uint32_t i=0;i<nq;i++){read(in,expected[i]);read(in,expected_full[i]);read(in,expected_short[i]);read(in,q[i].t);read(in,q[i].l);}
 uint32_t full_agree=0,short_agree=0,strong=0,short_top5=0;std::vector<double> short_times,full_times;
 for(uint32_t i=0;i<nq;i++){
  for(int loop=0;loop<20;loop++){
   for(int m=0;m<2;m++){
    const bool full=(m^int(loop&1))!=0;auto t=std::chrono::steady_clock::now();
    auto& result=engine.search(q[i],full?n:32);
    auto us=std::chrono::duration<double,std::micro>(std::chrono::steady_clock::now()-t).count();
    (full?full_times:short_times).push_back(us);
    if(loop==0){if(full)full_agree+=(result.front().cp==expected_full[i]);else {short_agree+=(result.front().cp==expected_short[i]);strong+=(result.front().cp==expected[i]);short_top5+=std::any_of(result.begin(),result.end(),[&](auto v){return v.cp==expected[i];});}}
   }
  }
 }
 auto p=[](auto a,double v){std::sort(a.begin(),a.end());return a[std::size_t(v*(a.size()-1))];};
 std::cout<<"{\"queries\":"<<nq<<",\"native_python_top1_full_agreement\":"<<full_agree<<",\"native_python_top1_short_agreement\":"<<short_agree<<",\"native_short_first_label\":"<<strong<<",\"native_short_top5_includes_ties\":"<<short_top5<<",\"short_p50_us\":"<<p(short_times,.5)<<",\"short_p95_us\":"<<p(short_times,.95)<<",\"full_p50_us\":"<<p(full_times,.5)<<",\"full_p95_us\":"<<p(full_times,.95)<<"}\n";
}
