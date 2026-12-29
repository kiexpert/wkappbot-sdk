// Binary differential fixture: u32 case count, each u32 refs, q[24] u16,
// then refs[N*24] u16 and expected scores[N] i32, little endian.
#include <cstdio>
#include <cstdint>
#include <cstddef>
#include <vector>
extern "C" int wk_dtw24_batch(const uint16_t*,const uint16_t*,size_t,int32_t*) noexcept;
extern "C" int wk_dtw24_neon_batch(const uint16_t*,const uint16_t*,size_t,int32_t*) noexcept;
extern "C" int wk_dtw24_neon_available() noexcept;
template<class T> bool read(T* p,size_t n){return n==0||std::fread(p,sizeof(T),n,stdin)==n;}
int main(){
    uint32_t cases;
    if(!read(&cases,1))return 2;
    size_t pairs=0,lanes=0,tails=0;
    for(uint32_t c=0;c<cases;++c){
        uint32_t n;uint16_t q[24];
        if(!read(&n,1)||n>100000||!read(q,24))return 3;
        std::vector<uint16_t> refs(n*24);
        std::vector<int32_t> answer(n),a(n),b(n);
        if(!read(refs.data(),refs.size())||!read(answer.data(),n))return 4;
        if(wk_dtw24_batch(q,refs.data(),n,a.data())||
            wk_dtw24_neon_batch(q,refs.data(),n,b.data()))return 5;
        for(uint32_t j=0;j<n;++j) if(a[j]!=answer[j]||b[j]!=answer[j]){
            std::fprintf(stderr,"mismatch case %u row %u: %d %d expected %d\n",c,j,a[j],b[j],answer[j]);return 6;
        }
        pairs+=n;
        if(wk_dtw24_neon_available()){lanes+=n/8*8;tails+=n%8;}
        else tails+=n;
    }
    if(std::fgetc(stdin)!=EOF)return 7;
    if(wk_dtw24_neon_batch(nullptr,nullptr,0,nullptr)!=1)return 8;
    std::printf("PASS cases=%u pairs=%zu NEON=%d lane_rows=%zu tail_rows=%zu\n",cases,pairs,wk_dtw24_neon_available(),lanes,tails);
}
