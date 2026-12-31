#include <algorithm>
#include <bit>
#include <cstddef>
#include <cstdint>
#include <cstdlib>
#include <utility>
constexpr int N=24,B=16;
static double distance(const uint16_t*q,const uint16_t*r,const int8_t*qs,const int8_t*rs){
 double a[25],b[25],*prev=a,*cur=b;std::fill_n(prev,25,1e9);prev[0]=0;
 for(int i=1;i<=N;i++){
  int lo=std::max(1,i-4),hi=std::min(N,i+4);cur[lo-1]=1e9;if(hi<N)cur[hi+1]=1e9;
  for(int j=lo;j<=hi;j++){
   int sd=0;for(int k=0;k<B;k++)sd+=std::abs(int(qs[(i-1)*B+k])-int(rs[(j-1)*B+k]));
   double d=.25*std::popcount(unsigned(q[i-1]^r[j-1]))/15.+.75*sd/(B*96.);
   cur[j]=(i==1&&j==1)?2*d:std::min({prev[j-1]+2*d,prev[j]+d,cur[j-1]+d});
  }
  std::swap(prev,cur);
 }return prev[24]/48.;
}
extern "C" int joint_batch(const uint16_t*q,const uint16_t*r,const int8_t*qs,const int8_t*rs,size_t n,double*out){
 if(!q||!qs||(n&&(!r||!rs||!out)))return 1;
 for(size_t i=0;i<n;i++)out[i]=distance(q,r+i*N,qs,rs+i*N*B);return 0;
}
