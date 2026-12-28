#include <cstdint>
#include <algorithm>
#include <limits>
// Fixed 24 sampled original rank15 tokens, constrained DTW +-4 positions.
// Symmetric diagonal weight 2 and step weights 1; all paths have same
// effective total weight. Returns weighted integer Hamming distance.
extern "C" void dtw24(const uint16_t* q, const uint16_t* refs, int rows, uint16_t* out) {
 constexpr int N=24,B=4,INF=30000;
 for(int row=0;row<rows;row++){
   const uint16_t* a=refs+N*row;
   int prev[N+1],cur[N+1];std::fill(prev,prev+N+1,INF); prev[0]=0;
   for(int i=1;i<=N;i++){
     std::fill(cur,cur+N+1,INF);
     for(int j=std::max(1,i-B);j<=std::min(N,i+B);j++){
       int c=__builtin_popcount(unsigned(q[i-1]^a[j-1]));
       if(i==1&&j==1)cur[j]=2*c; // weight exactly 2N over path
       else cur[j]=std::min({prev[j-1]+2*c,prev[j]+c,cur[j-1]+c});
     }
     std::copy(cur,cur+N+1,prev);
   }
   out[row]=uint16_t(prev[N]);
 }
}
