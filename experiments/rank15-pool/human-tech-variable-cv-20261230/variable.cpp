#include <algorithm>
#include <bit>
#include <cstdint>
#include <cstddef>
#include <cmath>
#include <utility>
constexpr int MAXN=128,INF=30000;
static double variable_distance(const uint16_t* q,int m,const uint16_t* r,int n) noexcept {
 int a[MAXN+1],b[MAXN+1],*prev=a,*cur=b;
 std::fill_n(prev,n+1,INF);prev[0]=0;
 const double w=std::min(1.0,4.0/24.0+std::max(1.0/m,1.0/n));
 int plo=0,phi=0;
 for(int i=1;i<=m;i++){
  int lo=std::max(1,int(std::ceil(n*(i/double(m)-w)-1e-10)));
  int hi=std::min(n,int(std::floor(n*(i/double(m)+w)+1e-10)));
  cur[lo-1]=INF;
  for(int j=lo;j<=hi;j++){
   int d=std::popcount(unsigned(q[i-1]^r[j-1]));
   int diag=(j-1>=plo&&j-1<=phi)?prev[j-1]+2*d:INF;
   int up=(j>=plo&&j<=phi)?prev[j]+d:INF;
   cur[j]=(i==1&&j==1)?2*d:std::min({diag,up,cur[j-1]+d});
  }std::swap(prev,cur);plo=lo;phi=hi;
 }
 if(n<plo||n>phi||prev[n]>=INF)return 1e9;
 return prev[n]/double(m+n);
}
extern "C" int wk_variable_batch(const uint16_t* q,int m,const uint16_t* refs,const int32_t* offsets,size_t count,double* out) noexcept {
 if(!q||m<1||m>MAXN||(count&&(!refs||!offsets||!out)))return 1;
 for(size_t k=0;k<count;k++){
  int n=offsets[k+1]-offsets[k];if(n<1||n>MAXN)return 2;
  out[k]=variable_distance(q,m,refs+offsets[k],n);
 }
 return 0;
}
