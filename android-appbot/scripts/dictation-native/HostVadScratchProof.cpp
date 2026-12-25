// Synthetic allocation/copy/conversion microbenchmark only. No JNI or VAD inference.
#include "../../app/src/main/cpp/dictation/fixed_scrubbed.h"
#include <algorithm>
#include <array>
#include <cassert>
#include <chrono>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <new>
#include <random>
#include <type_traits>
#include <vector>

// Measure allocations separately from timing. Single-threaded fixture only.
static bool trackAlloc=false;
static size_t allocations=0;
[[gnu::noinline]] void* operator new(size_t n) {
    if(trackAlloc) ++allocations;
    if(void* p=std::malloc(n ? n : 1)) return p;
    throw std::bad_alloc();
}
[[gnu::noinline]] void operator delete(void* p) noexcept { std::free(p); }
[[gnu::noinline]] void operator delete(void* p,size_t) noexcept { std::free(p); }
constexpr int N=512;
template<typename T> struct OldScrubbed : std::vector<T> {
    explicit OldScrubbed(size_t len) : std::vector<T>(len) {}
    ~OldScrubbed(){ volatile T* p=this->data(); for(size_t i=0;i<this->size();++i)p[i]=0; }
};
using Samples=std::array<int16_t,N>;
using Floats=std::array<float,N>;
static_assert(sizeof(FixedScrubbed<int16_t,N>) == N*sizeof(int16_t));
static_assert(sizeof(FixedScrubbed<float,N>) == N*sizeof(float));
static_assert(!std::is_copy_constructible_v<FixedScrubbed<float,N>>);
static_assert(!std::is_move_constructible_v<FixedScrubbed<float,N>>);
static volatile float sink=0;
[[gnu::noinline]] float consume(const float* p) {
    float sum=0; for(int i=0;i<N;++i) sum+=p[i]; return sum;
}
template<typename Raw,typename Float>
void convert(Raw& original,Float& input,const Samples& src,Floats* proof) {
    std::copy(src.begin(),src.end(),original.data());
    for(int i=0;i<N;++i) input[i]=original[i]/32768.0f;
    if(proof) std::copy(input.data(),input.data()+N,proof->begin());
    sink=consume(input.data());
}
[[gnu::noinline]] void old(const Samples& src,Floats* proof=nullptr) {
    OldScrubbed<int16_t> original(N); OldScrubbed<float> input(N);
    convert(original,input,src,proof);
}
[[gnu::noinline]] void fixed(const Samples& src,Floats* proof=nullptr) {
    FixedScrubbed<int16_t,N> original; FixedScrubbed<float,N> input;
    convert(original,input,src,proof);
}
template<typename F> double batch(F call,const std::array<Samples,64>& fixtures) {
    const auto t=std::chrono::steady_clock::now();
    constexpr int reps=20000;
    for(int i=0;i<reps;++i)call(fixtures[i%fixtures.size()],nullptr);
    return std::chrono::duration<double,std::nano>(std::chrono::steady_clock::now()-t).count()/reps;
}
int main(){
    std::array<Samples,64> fixtures{};
    std::mt19937 rng(20261225);
    for(auto& f:fixtures)for(auto& x:f)x=static_cast<int16_t>(static_cast<int>(rng()%65536)-32768);
    fixtures[0].fill(0);fixtures[1].fill(INT16_MIN);fixtures[2].fill(INT16_MAX);
    FixedScrubbed<float,N> empty;
    for(int i=0;i<N;++i)assert(empty[i]==0.0f);
    for(const auto& f:fixtures){
        Floats a{},b{};old(f,&a);fixed(f,&b);assert(a==b);
        for(int i=0;i<N;++i)assert(a[i]==f[i]/32768.0f);
    }
    // Explicit lifetime in test-owned byte storage checks actual destructor
    // stores for both buffers without inspecting released heap/expired locals.
    auto checkWipe = [](auto value) {
        using T=decltype(value);
        using Fixed=FixedScrubbed<T,N>;
        alignas(Fixed) unsigned char storage[sizeof(Fixed)]{};
        auto* scratch=::new(static_cast<void*>(storage)) Fixed;
        for(int i=0;i<N;++i)(*scratch)[i]=value;
        scratch->~Fixed();
        assert(std::all_of(storage,storage+sizeof(storage),[](unsigned char v){return v==0;}));
    };
    checkWipe(1.0f);
    checkWipe(int16_t{-12345});
    trackAlloc=true; allocations=0; old(fixtures[3]); const auto oldAlloc=allocations;
    allocations=0; fixed(fixtures[3]); const auto fixedAlloc=allocations; trackAlloc=false;
    assert(oldAlloc==2 && fixedAlloc==0);
    std::printf("Measured allocations per call: old %zu; fixed %zu; destructor byte wipe PASS\n",oldAlloc,fixedAlloc);
    for(int i=0;i<4;++i){batch(old,fixtures);batch(fixed,fixtures);}
    std::vector<double> a,b;
    for(int i=0;i<31;++i){
        if(i%2==0){a.push_back(batch(old,fixtures));b.push_back(batch(fixed,fixtures));}
        else{b.push_back(batch(fixed,fixtures));a.push_back(batch(old,fixtures));}
    }
    std::sort(a.begin(),a.end());std::sort(b.begin(),b.end());
    std::printf("Exact parity 64x512, old two vectors vs fixed 3072-byte stack storage\n");
    std::printf("Host synthetic buffer copy/convert/read/scrub ns/call, 31 batches x 20000\n");
    std::printf("old p50 %.1f p95 %.1f; fixed p50 %.1f p95 %.1f\n",a[15],a[29],b[15],b[29]);
}
