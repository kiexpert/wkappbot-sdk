#include <algorithm>
#include <bit>
#include <cstddef>
#include <cstdint>
#include <utility>
constexpr int N=24, INF=30000;
static uint16_t signature(uint16_t old, uint16_t now) noexcept {
  int prev[8],next[8]; std::fill_n(prev,8,5);std::fill_n(next,8,5);
  for(int r=0;r<5;r++){const int k=12-3*r;prev[(old>>k)&7]=r;next[(now>>k)&7]=r;}
  uint16_t bits=0;
  for(int b=0;b<8;b++){if(next[b]<prev[b])bits|=uint16_t(1u<<b);else if(next[b]>prev[b])bits|=uint16_t(1u<<(b+8));}
  return bits;
}
extern "C" void transition_features(const uint16_t* data,size_t count,uint16_t* out) noexcept {
  for(size_t n=0;n<count;n++){auto p=data+n*N;auto q=out+n*N;q[0]=0;for(int i=1;i<N;i++)q[i]=signature(p[i-1],p[i]);}
}
static int distance(const uint16_t* q,const uint16_t* r,const uint16_t* qt,const uint16_t* rt) noexcept {
  int a[N+1],b[N+1];int* prev=a;int* cur=b;std::fill_n(prev,N+1,INF);prev[0]=0;
  for(int i=1;i<=N;i++){
    int lo=std::max(1,i-4),hi=std::min(N,i+4);cur[lo-1]=INF;if(hi<N)cur[hi+1]=INF;
    for(int j=lo;j<=hi;j++){
      int d=3*std::popcount(unsigned(q[i-1]^r[j-1]))+std::popcount(unsigned(qt[i-1]^rt[j-1]));
      cur[j]=(i==1&&j==1)?2*d:std::min({prev[j-1]+2*d,prev[j]+d,cur[j-1]+d});
    }
    std::swap(prev,cur);
  }return prev[N];
}
extern "C" int transition_batch(const uint16_t* q,const uint16_t* refs,const uint16_t* qt,const uint16_t* rts,size_t count,int32_t* out) noexcept {
 if(!q||!qt||(count&&(!refs||!rts||!out)))return 1;
 for(size_t n=0;n<count;n++)out[n]=distance(q,refs+n*N,qt,rts+n*N);return 0;
}
