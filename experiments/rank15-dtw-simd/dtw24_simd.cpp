// Optional exact 16-lane AVX2 batch. Link the existing portable kernel unchanged.
#include <algorithm>
#include <cstddef>
#include <cstdint>
#include <utility>

extern "C" int wk_dtw24_batch(const uint16_t*,const uint16_t*,size_t,int32_t*) noexcept;
#if !defined(WK_FORCE_NO_AVX2) && (defined(__x86_64__) || defined(__i386__)) && (defined(__GNUC__) || defined(__clang__))
#include <immintrin.h>
#define WK_AVX2 1
#else
#define WK_AVX2 0
#endif
constexpr int N=24, INF=30000;
#if WK_AVX2
__attribute__((target("avx2")))
static void tile16(const uint16_t* q,const uint16_t* r,int32_t* out) noexcept {
    // Transpose one tile of 16 row-major references; no persistent bank copy.
    alignas(32) uint16_t ref[N][16];
    for(int k=0;k<16;++k) for(int j=0;j<N;++j) ref[j][k]=r[k*N+j];
    alignas(32) __m256i a[N+1],b[N+1];
    auto* prev=a; auto* cur=b;
    const __m256i inf=_mm256_set1_epi16(INF),mask=_mm256_set1_epi8(15),ones=_mm256_set1_epi8(1);
    const __m256i lut=_mm256_setr_epi8(0,1,1,2,1,2,2,3,1,2,2,3,2,3,3,4,0,1,1,2,1,2,2,3,1,2,2,3,2,3,3,4);
    for(int j=0;j<=N;++j) prev[j]=inf;
    prev[0]=_mm256_setzero_si256();
    for(int i=1;i<=N;++i){
        const int lo=std::max(1,i-4),hi=std::min(N,i+4);
        cur[lo-1]=inf;
        if(hi<N) cur[hi+1]=inf;
        const __m256i query=_mm256_set1_epi16(static_cast<int16_t>(q[i-1]));
        for(int j=lo;j<=hi;++j){
            const __m256i x=_mm256_xor_si256(query,_mm256_load_si256(reinterpret_cast<const __m256i*>(ref[j-1])));
            const __m256i pl=_mm256_shuffle_epi8(lut,_mm256_and_si256(x,mask));
            const __m256i ph=_mm256_shuffle_epi8(lut,_mm256_and_si256(_mm256_srli_epi16(x,4),mask));
            const __m256i d=_mm256_maddubs_epi16(_mm256_add_epi8(pl,ph),ones),d2=_mm256_add_epi16(d,d);
            cur[j]=(i==1 && j==1)?d2:_mm256_min_epu16(_mm256_min_epu16(_mm256_add_epi16(prev[j-1],d2),_mm256_add_epi16(prev[j],d)),_mm256_add_epi16(cur[j-1],d));
        }
        std::swap(prev,cur);
    }
    const auto result=prev[N];
    _mm256_storeu_si256(reinterpret_cast<__m256i*>(out),_mm256_cvtepu16_epi32(_mm256_castsi256_si128(result)));
    _mm256_storeu_si256(reinterpret_cast<__m256i*>(out+8),_mm256_cvtepu16_epi32(_mm256_extracti128_si256(result,1)));
}
#endif
extern "C" int wk_dtw24_has_avx2() noexcept {
#if WK_AVX2
    return __builtin_cpu_supports("avx2") != 0;
#else
    return 0;
#endif
}
extern "C" int wk_dtw24_simd_batch(const uint16_t* q,const uint16_t* refs,size_t count,int32_t* out,int force_scalar) noexcept {
    if(!q || (count && (!refs || !out))) return 1;
    if(count==0) return 0;
    size_t k=0;
#if WK_AVX2
    if(!force_scalar && wk_dtw24_has_avx2()) for(;count-k>=16;k+=16) tile16(q,refs+k*N,out+k);
#else
    (void)force_scalar;
#endif
    return wk_dtw24_batch(q,refs+k*N,count-k,out+k);
}
