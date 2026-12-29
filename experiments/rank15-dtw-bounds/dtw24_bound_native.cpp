// Opt-in Rank15 candidate filter, no DP or database modifications.
// Rank15 15-bit codes, sampled24, +/-4 band, weighted Hamming DTW.
// Every legal path contributes one cost per row and one per column increment.
#include <cstdint>
#include <algorithm>
#include <cstddef>

extern "C" int rank15_bounds(const uint16_t* q, const uint16_t* refs, size_t n,
                             int32_t* lower, int32_t* upper) noexcept {
    if (!q || !refs || !lower || !upper) return -1;
    for (size_t k=0;k<n;++k) {
        const uint16_t* r=refs+24*k;
        int row[24], col[24];
        std::fill(row,row+24,16);
        std::fill(col,col+24,16);
        int diag=0,first=0,last=0;
        for(int i=0;i<24;++i){
            for(int j=std::max(0,i-4);j<=std::min(23,i+4);++j){
                const int cost=__builtin_popcount(static_cast<unsigned>(q[i]^r[j]));
                row[i]=std::min(row[i],cost);
                col[j]=std::min(col[j],cost);
                if(i==j) {
                    diag+=2*cost;
                    if(i==0)first=cost;
                    if(i==23)last=cost;
                }
            }
        }
        row[0]=col[0]=first;
        int lb=last-std::max(row[23],col[23]);
        for(int i=0;i<24;++i) lb+=row[i]+col[i];
        lower[k]=lb;
        upper[k]=diag;
    }
    return 0;
}

// Reusable envelope of bit agreement over each legal +/-4 band.
static void envelope(const uint16_t* x,uint16_t* a,uint16_t* o) noexcept {
    for(int i=0;i<24;++i) {
        uint16_t all=32767, any=0;
        for(int j=std::max(0,i-4);j<=std::min(23,i+4);++j){
            all &= x[j]; any |= x[j];
        }
        a[i]=all; o[i]=any;
    }
}
extern "C" int rank15_envelopes(const uint16_t* refs,size_t n,
                                uint16_t* ands,uint16_t* ors) noexcept {
    if(!refs||!ands||!ors)return -1;
    for(size_t k=0;k<n;++k)envelope(refs+24*k,ands+24*k,ors+24*k);
    return 0;
}
static inline int forced_cost(uint16_t x,uint16_t a,uint16_t o) noexcept {
    return __builtin_popcount(static_cast<unsigned>((x&~o)|(~x&a)));
}
extern "C" int rank15_envelope_bounds(const uint16_t* q,const uint16_t* refs,
    const uint16_t* ands,const uint16_t* ors,size_t n,int32_t* lower,int32_t* upper) noexcept {
    if(!q||!refs||!ands||!ors||!lower||!upper)return -1;
    uint16_t qa[24],qo[24];envelope(q,qa,qo);
    for(size_t k=0;k<n;++k){
        const auto* r=refs+k*24;const auto* a=ands+k*24;const auto* o=ors+k*24;
        int first=__builtin_popcount(static_cast<unsigned>(q[0]^r[0]));
        int lb=2*first, ub=2*first;
        for(int i=1;i<24;++i){
            int row=forced_cost(q[i],a[i],o[i]),col=forced_cost(r[i],qa[i],qo[i]);
            int diag=__builtin_popcount(static_cast<unsigned>(q[i]^r[i]));
            lb+=row+col;ub+=2*diag;
            if(i==23)lb+=diag-std::max(row,col);
        }
        lower[k]=lb;upper[k]=ub;
    }
    return 0;
}
