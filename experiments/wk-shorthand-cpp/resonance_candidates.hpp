#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <vector>

namespace wk {
// Provisional acoustic evidence only. Does not influence theta, lexical or echo votes.
class ResonanceCandidates {
public:
    static constexpr int kBands=24,kCap=1024,kHistory=32;
    enum Evidence : uint32_t { Rise=1,Flux=2,Shape=4,StrictShape=8,Rhythm=16 };
    struct Candidate {
        int64_t id=0,born_ms=0,last_support_ms=0;
        uint32_t evidence=0,cross_support=0;
        float shape_score=0;
        std::array<float,kBands> profile{};
    };
    struct Stats {
        uint64_t spawned=0,shape=0,strict_shape=0,rise=0,flux=0,rhythm=0,expired=0,cap_evictions=0;
        uint32_t active=0,peak=0;
        int64_t latest_ms=0;
    };
    void enable(bool yes) {
        if(yes && tracks_.empty()) tracks_.resize(kCap);
        if(!yes) std::vector<Candidate>().swap(tracks_);
        reset();
    }
    bool enabled() const {return !tracks_.empty();}
    void reset() {
        frames_={};db_={};head_=count_=0;index_=0;streak_=strict_streak_=0;
        prev_shape_=prev_strict_=prev_rise_=prev_flux_=false;last_.fill(-100000);
        pending_=0;score_=0;profile_={};stats_={};next_id_=0;now_=0;
    }
    // The original FFT is already available. No new FFT or allocation.
    void observe(const double* re,const double* im,double power,bool valid,int64_t now_ms) {
        if(!enabled())return;
        now_=now_ms;pending_=0;score_=0;
        auto& p=frames_[index_%kHistory];p.fill(0);
        if(valid) {
            static const auto bins=[] {
                std::array<int,257> b{};b.fill(-1);
                for(int k=0;k<257;++k) {
                    const double hz=k*16000.0/512;
                    if(hz>=200 && hz<7800) b[k]=std::min(23,(int)(24*std::log(hz/200)/std::log(39.0)));
                }
                return b;
            }();
            for(int k=0;k<257;++k) if(bins[k]>=0)p[bins[k]]+=re[k]*re[k]+im[k]*im[k];
        }
        db_[index_%kHistory]=10*std::log10(std::max(0.0,power)+1e-14);
        const auto i=index_++;
        if(i<2)return;
        const double cur=db_[i%kHistory],old_db=db_[(i-2)%kHistory];
        double peak=-140;
        for(int j=0;j<=24 && j<=i;++j)peak=std::max(peak,db_[(i-j)%kHistory]);
        const double floor=std::max(-75.,peak-28.);
        std::array<double,kBands> recent{},old{};
        double rsum=0,osum=0,current_sum=0,prev_sum=0,pos=0;int band_rises=0;
        for(int b=0;b<kBands;++b) {
            for(int j=0;j<3;++j)recent[b]+=frames_[(i-j)%kHistory][b];
            if(i>=8)for(int j=3;j<9;++j)old[b]+=frames_[(i-j)%kHistory][b];
            rsum+=recent[b];osum+=old[b];
            const double a=std::sqrt(std::max(0.,p[b])),v=std::sqrt(std::max(0.,frames_[(i-1)%kHistory][b]));
            current_sum+=a;prev_sum+=v;pos+=std::max(0.,a-v);
            if(p[b]+1e-13>1.99526231497*(frames_[(i-2)%kHistory][b]+1e-13))++band_rises;
        }
        double d2=0;
        for(int b=0;b<kBands;++b) {
            const double a=std::sqrt(recent[b]/std::max(rsum,1e-12));
            const double v=std::sqrt(old[b]/std::max(osum,1e-12));
            profile_[b]=(float)a;d2+=(a-v)*(a-v);
        }
        score_=(float)std::sqrt(d2/2);
        std::array<double,6> prior{};
        if(i>=8)for(int j=0;j<6;++j)prior[j]=db_[(i-3-j)%kHistory];
        std::sort(prior.begin(),prior.end());
        const bool good=i>=8 && valid && cur>=floor && (prior[2]+prior[3])/2>=floor;
        streak_=good&&score_>=.24f?std::min(streak_+1,2):0;
        strict_streak_=good&&score_>=.32f?std::min(strict_streak_+1,3):0;
        edge(streak_>=2,prev_shape_,2,Shape);
        edge(strict_streak_>=3,prev_strict_,3,StrictShape);
        edge(valid&&cur>=floor&&cur-old_db>=2&&band_rises>=3,prev_rise_,0,Rise);
        edge(valid&&cur>=floor&&pos/std::max({current_sum,prev_sum,1e-12})>=.4,prev_flux_,1,Flux);
    }
    void rhythm() {if(enabled())pending_|=Rhythm;}
    void finish_hop() {
        if(!enabled())return;
        while(count_ && now_-tracks_[head_].born_ms>=2000) {
            head_=(head_+1)%kCap;--count_;++stats_.expired;
        }
        if(pending_) {
            // Compare candidates only as additional acoustic evidence; never vote into the old lattice.
            for(size_t i=0;i<count_;++i) {
                auto& t=tracks_[(head_+i)%kCap];
                const int64_t dt=now_-t.last_support_ms;
                if(dt<75 || dt>550)continue;
                float dot=0;
                for(int b=0;b<kBands;++b)dot+=t.profile[b]*profile_[b];
                if(dot>=.85f) { ++t.cross_support;t.last_support_ms=now_; }
            }
            if(count_==kCap) {head_=(head_+1)%kCap;--count_;++stats_.cap_evictions;}
            auto& t=tracks_[(head_+count_)%kCap];t={};t.id=next_id_++;t.born_ms=t.last_support_ms=now_;
            t.evidence=pending_;t.shape_score=score_;t.profile=profile_;++count_;
            ++stats_.spawned;stats_.latest_ms=now_;
            stats_.rise+=!!(pending_&Rise);stats_.flux+=!!(pending_&Flux);
            stats_.shape+=!!(pending_&Shape);stats_.strict_shape+=!!(pending_&StrictShape);
            stats_.rhythm+=!!(pending_&Rhythm);
            stats_.peak=std::max(stats_.peak,(uint32_t)count_);
        }
        stats_.active=(uint32_t)count_;pending_=0;
    }
    const Stats& stats() const {return stats_;}
    const Candidate* candidate(size_t n) const {return n<count_?&tracks_[(head_+n)%kCap]:nullptr;}
private:
    void edge(bool hit,bool& prev,int slot,uint32_t flag) {
        if(hit&&!prev&&now_-last_[slot]>=70) {pending_|=flag;last_[slot]=now_;}
        prev=hit;
    }
    std::vector<Candidate> tracks_;
    std::array<std::array<double,kBands>,kHistory> frames_{};
    std::array<double,kHistory> db_{};
    std::array<int64_t,4> last_{};
    std::array<float,kBands> profile_{};
    size_t head_=0,count_=0;int64_t index_=0,next_id_=0,now_=0;
    uint32_t pending_=0;float score_=0;
    int streak_=0,strict_streak_=0;
    bool prev_shape_=false,prev_strict_=false,prev_rise_=false,prev_flux_=false;
    Stats stats_{};
};
} // namespace wk
