#pragma once
// Research-only normalized geometry and motion feasibility check.
// No calibrated anatomy; no live caller; no hard acoustic-only rejection.
#include <algorithm>
#include <array>
#include <cmath>
#include <limits>

namespace wkhush::articulation_probe {
using Cubic = std::array<double,4>;
struct Range { double lo, hi; };
struct Limits { Range position; double max_velocity, max_acceleration; };
struct Assessment { bool valid, geometry_violated; double max_velocity, max_acceleration, motion_penalty; };

inline bool finite(const Cubic& q) noexcept {
    for (double x:q) if (!std::isfinite(x)) return false;
    return true;
}
inline double eval(const Cubic& q, double u) noexcept {
    const double v=1.-u;
    return v*v*v*q[0]+3.*v*v*u*q[1]+3.*v*u*u*q[2]+u*u*u*q[3];
}
inline double quad(double a,double b,double c,double u) noexcept {
    return (a*u+b)*u+c;
}
// Exact extrema for a cubic via the zeros of its quadratic derivative.
// Stable q formulation; only roots strictly within [0,1] matter.
inline Range position_range(const Cubic& q) noexcept {
    Range r{std::min(q[0],q[3]),std::max(q[0],q[3])};
    const double d0=3.*(q[1]-q[0]),d1=3.*(q[2]-q[1]),d2=3.*(q[3]-q[2]);
    const double a=d0-2.*d1+d2,b=2.*(d1-d0),c=d0;
    auto include=[&](double u) noexcept {
        if(u>0. && u<1.) { const double v=eval(q,u);r.lo=std::min(r.lo,v);r.hi=std::max(r.hi,v); }
    };
    if (a==0.) { if (b!=0.) include(-c/b); }
    else {
        const double disc=std::fma(b,b,-4.*a*c);
        if(disc>=0.) {
            const double root=std::sqrt(disc),z=-.5*(b+std::copysign(root,b));
            if(z!=0.) {include(z/a);include(c/z);} else include(-b/(2.*a));
        }
    }
    return r;
}
inline double velocity_max(const Cubic& q,double seconds) noexcept {
    const double d0=3.*(q[1]-q[0]),d1=3.*(q[2]-q[1]),d2=3.*(q[3]-q[2]);
    const double a=d0-2.*d1+d2,b=2.*(d1-d0),c=d0;
    double vmax=std::max(std::abs(d0),std::abs(d2));
    if(a!=0.) {const double u=-b/(2.*a);if(u>0.&&u<1.)vmax=std::max(vmax,std::abs(quad(a,b,c,u)));}
    return vmax/seconds;
}
inline double acceleration_max(const Cubic& q,double seconds) noexcept {
    return std::max(std::abs(6.*(q[2]-2.*q[1]+q[0])),
                    std::abs(6.*(q[3]-2.*q[2]+q[1])))/(seconds*seconds);
}
inline Assessment assess(const Cubic& q,double seconds,Limits limits) noexcept {
    if(!finite(q)||!std::isfinite(seconds)||seconds<1e-6||
       !std::isfinite(limits.position.lo)||!std::isfinite(limits.position.hi)||
       !std::isfinite(limits.max_velocity)||!std::isfinite(limits.max_acceleration)||
       limits.position.lo>limits.position.hi||limits.max_velocity<=0.||limits.max_acceleration<=0.)
        return {false,false,0.,0.,0.};
    // Research coordinates are bounded normalized values; reject invalid numerics rather than
    // classify a speech candidate based on overflowing calculations.
    for(double x:q) if(std::abs(x)>1e6) return {false,false,0.,0.,0.};
    const Range r=position_range(q);
    const double v=velocity_max(q,seconds),a=acceleration_max(q,seconds);
    const double tol=64.*std::numeric_limits<double>::epsilon()*
        std::max({1.,std::abs(r.lo),std::abs(r.hi),std::abs(limits.position.lo),std::abs(limits.position.hi)});
    const bool violation=r.lo<limits.position.lo-tol||r.hi>limits.position.hi+tol;
    // Uncalibrated motion limits are a soft cost; no user identity inference.
    const double pv=std::max(0.,v/limits.max_velocity-1.),pa=std::max(0.,a/limits.max_acceleration-1.);
    const double cost=pv*pv+pa*pa;
    if(!std::isfinite(cost))return {false,false,0.,0.,0.};
    return {true,violation,v,a,cost};
}
// Coordinate difference for a model-defined relative condition, e.g. lip gap≥0.
// Zero gap (closure) is permitted. A violation refers to this model only.
inline Cubic difference(const Cubic& upper,const Cubic& lower) noexcept {
    Cubic r{};for(unsigned i=0;i<4;++i)r[i]=upper[i]-lower[i];return r;
}
} // namespace wkhush::articulation_probe
