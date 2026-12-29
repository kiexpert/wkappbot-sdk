#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <complex>
#include <cstddef>
#include <numbers>

namespace wkhush::research {
// Research-only fixed-storage evidence kernel. 512-point real FFT, 16kHz, 10ms hop.
// No FFT, source separation, event acceptance or runtime integration here.
struct PhaseResidualEvidence {
    double flux{}, complex_error{}, weighted_phase{}, novelty{}, phase_novelty{};
};
class PhaseResidualCore {
    static constexpr std::size_t first=3, last=224, bins=last-first+1, history=12;
    static constexpr double eps=1e-12;
    using C=std::complex<double>;
    std::array<C,bins> p1_{},p2_{};
    std::array<double,history> c_hist_{},p_hist_{};
    std::size_t frames_=0,hist_count_=0,hist_next_=0;
    static double median(std::array<double,history> a,std::size_t n) noexcept {
        n=std::min(n,history);
        if(!n)return 0.;
        for(std::size_t i=1;i<n;++i){const double v=a[i];std::size_t j=i;while(j&&a[j-1]>v){a[j]=a[j-1];--j;}a[j]=v;}
        return (a[(n-1)/2]+a[n/2])*.5;
    }
    static double novelty(double v,const std::array<double,history>& h,
                          std::size_t n,double floor) noexcept {
        if(n<8)return 0.;
        const auto m=median(h,n);
        auto delta=h;
        for(std::size_t i=0;i<n;++i)delta[i]=std::abs(delta[i]-m);
        return std::max(0.,v-m)/(floor+1.4826*median(delta,n));
    }
public:
    void reset() noexcept {*this=PhaseResidualCore{};}
    PhaseResidualEvidence push(const std::array<C,257>& spectrum) noexcept {
        std::array<C,bins> cur{};
        for(std::size_t i=0;i<bins;++i){
            C v=spectrum[first+i];
            if(!std::isfinite(v.real())||!std::isfinite(v.imag()))v={};
            cur[i]=v;
        }
        PhaseResidualEvidence e{};
        if(frames_>=2){
            double sum_a=0,sum_prev=0,mxprev=0,flux=0,error=0,wphase=0,wsum=0;
            for(std::size_t i=0;i<bins;++i)mxprev=std::max(mxprev,std::abs(p1_[i]));
            const double floor=std::max(eps,mxprev*.015);
            for(std::size_t i=0;i<bins;++i){
                const auto mag=std::abs(cur[i]),m1=std::abs(p1_[i]),m2=std::abs(p2_[i]);
                sum_a+=mag;sum_prev+=m1;flux+=std::max(0.,mag-m1);
                auto u=p1_[i]*std::conj(p2_[i]);
                u/=std::max(eps,std::abs(u));
                const C pred=p1_[i]*u;
                error+=std::abs(cur[i]-pred);
                const double w=std::min({mag,m1,m2});
                if(w>=floor){
                    wsum+=w;
                    wphase+=w*std::abs(std::arg(cur[i]*std::conj(pred)))/std::numbers::pi;
                }
            }
            const double denom=std::max({eps,sum_a,sum_prev});
            e.flux=flux/denom;e.complex_error=error/denom;e.weighted_phase=wphase/std::max(eps,wsum);
            e.novelty=novelty(e.complex_error,c_hist_,hist_count_,.12);
            e.phase_novelty=novelty(e.weighted_phase,p_hist_,hist_count_,.045);
            c_hist_[hist_next_]=e.complex_error;p_hist_[hist_next_]=e.weighted_phase;
            hist_next_=(hist_next_+1)%history;hist_count_=std::min(history,hist_count_+1);
        }
        p2_=p1_;p1_=cur;
        frames_=std::min<std::size_t>(frames_+1,2);
        return e;
    }
};
}  // namespace wkhush::research
