// Exact host batch port of Rank15CandidateSearch.dtw24 (no search or labels).
#include <algorithm>
#include <bit>
#include <cstddef>
#include <cstdint>
#include <utility>

constexpr int N=24, INF=30000;
static int distance(const uint16_t* q,const uint16_t* r) noexcept {
    int a[N+1],b[N+1];
    int* prev=a; int* cur=b;
    std::fill_n(prev,N+1,INF); prev[0]=0;
    for(int i=1;i<=N;++i){
        const int lo=std::max(1,i-4),hi=std::min(N,i+4);
        // Unreachable band boundaries only; all reachable cells are overwritten.
        cur[lo-1]=INF;
        if(hi<N) cur[hi+1]=INF;
        for(int j=lo;j<=hi;++j){
            const int d=std::popcount(unsigned(q[i-1]^r[j-1]));
            cur[j]=(i==1 && j==1)?2*d:std::min({prev[j-1]+2*d,prev[j]+d,cur[j-1]+d});
        }
        std::swap(prev,cur);
    }
    return prev[N];
}
extern "C" int wk_dtw24_batch(const uint16_t* q,const uint16_t* refs,size_t count,int32_t* out) noexcept {
    if(!q || (count && (!refs || !out))) return 1;
    for(size_t i=0;i<count;++i) out[i]=distance(q,refs+i*N);
    return 0;
}
