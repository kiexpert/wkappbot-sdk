#include <algorithm>
#include <cstdint>
#include <cstddef>
#include <cstdlib>
constexpr int N=24,INF=30000;
void encode(const uint16_t* a,uint8_t* out,size_t n){
 for(size_t i=0;i<n;i++){
  auto*p=out+i*8;std::fill_n(p,8,5);
  for(int k=0;k<5;k++)p[(a[i]>>(12-3*k))&7]=k;
 }
}
extern "C" void wk_rankfoot_encode(const uint16_t*a,uint8_t*out,size_t n){encode(a,out,n);}
extern "C" int wk_rankfoot_batch(const uint8_t*q,const uint8_t*r,size_t n,int32_t*out){
 if(!q||!r||!out)return 1;
 for(size_t k=0;k<n;k++){
  int a[N+1],b[N+1];int*prev=a,*cur=b;std::fill_n(prev,N+1,INF);prev[0]=0;
  for(int i=1;i<=N;i++){
   int lo=std::max(1,i-4),hi=std::min(N,i+4);cur[lo-1]=INF;if(hi<N)cur[hi+1]=INF;
   for(int j=lo;j<=hi;j++){
    int d=0;for(int z=0;z<8;z++)d+=std::abs(int(q[(i-1)*8+z])-int(r[(k*N+j-1)*8+z]));
    cur[j]=(i==1&&j==1)?2*d:std::min({prev[j-1]+2*d,prev[j]+d,cur[j-1]+d});
   }
   std::swap(prev,cur);
  }out[k]=prev[N];
 }return 0;
}
