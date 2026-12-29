// Exact 8-lane ARM64 NEON candidate scoring; existing scalar handles tails/fallback.
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <utility>
#if defined(__aarch64__) && defined(__ARM_NEON)
#include <arm_neon.h>

static void neon8(const uint16_t* q,const uint16_t* refs,int32_t* out) noexcept {
    constexpr int N=24;
    uint16_t column[24][8];
    for(int j=0;j<N;++j)
        for(int lane=0;lane<8;++lane)
            column[j][lane]=refs[lane*N+j];
    uint16x8_t r[N];
    for(int j=0;j<N;++j)r[j]=vld1q_u16(column[j]);
    uint16x8_t a[N+1],b[N+1];
    uint16x8_t* prev=a;uint16x8_t* cur=b;
    const auto inf=vdupq_n_u16(30000);
    for(int j=0;j<=N;++j)prev[j]=inf;
    prev[0]=vdupq_n_u16(0);
    for(int i=1;i<=N;++i){
        const int lo=std::max(1,i-4),hi=std::min(N,i+4);
        cur[lo-1]=inf;
        if(hi<N)cur[hi+1]=inf;
        const auto qi=vdupq_n_u16(q[i-1]);
        for(int j=lo;j<=hi;++j){
            // Two byte popcounts sum exactly to each 16-bit candidate Hamming cost.
            const auto bits=veorq_u16(qi,r[j-1]);
            const auto d=vpaddlq_u8(vcntq_u8(vreinterpretq_u8_u16(bits)));
            const auto twice=vaddq_u16(d,d);
            cur[j]=(i==1&&j==1)?twice:
                vminq_u16(vminq_u16(vaddq_u16(prev[j-1],twice),vaddq_u16(prev[j],d)),
                         vaddq_u16(cur[j-1],d));
        }
        std::swap(prev,cur);
    }
    // Scores <=720 on valid inputs; sentinel+30 <=30030, no u16 overflow.
    vst1q_s32(out,vreinterpretq_s32_u32(vmovl_u16(vget_low_u16(prev[N]))));
    vst1q_s32(out+4,vreinterpretq_s32_u32(vmovl_u16(vget_high_u16(prev[N]))));
}
#endif
extern "C" int wk_dtw24_batch(const uint16_t*,const uint16_t*,size_t,int32_t*) noexcept;
extern "C" int wk_dtw24_neon_batch(const uint16_t* q,const uint16_t* refs,size_t count,int32_t* out) noexcept {
    if(!q || (count && (!refs || !out)))return 1;
    size_t i=0;
#if defined(__aarch64__) && defined(__ARM_NEON)
    for(;count-i>=8;i+=8)neon8(q,refs+i*24,out+i);
#endif
    if(i==count)return 0;
    return wk_dtw24_batch(q,refs+24*i,count-i,out+i);
}
extern "C" int wk_dtw24_neon_available() noexcept {
#if defined(__aarch64__) && defined(__ARM_NEON)
    return 1;
#else
    return 0;
#endif
}
