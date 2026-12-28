#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <stdexcept>
#include <utility>
#include <vector>

namespace wk {
constexpr std::size_t temporal=288, landmark=96;
struct Ref {
  uint32_t cp;
  std::array<float,temporal> t,tw;
  std::array<float,landmark> l,lw;
};
struct Query { std::array<float,temporal> t; std::array<float,landmark> l; };
struct Match { uint32_t cp; float distance; };
template<std::size_t N> inline float distance(const std::array<float,N>& ref,const std::array<float,N>& q,const std::array<float,N>& w) {
  float v=0;
  for(std::size_t i=0;i<N;++i) { const float d=ref[i]-q[i];v+=w[i]*d*d; }
  return v;
}
class PatternIndex {
  std::vector<Ref> refs;
  struct Work { float coarse; std::size_t index; };
  std::vector<Work> work;
  std::vector<Match> matches;
  template <std::size_t N> static bool finite(const std::array<float,N>& a) {
    return std::all_of(a.begin(),a.end(),[](float f){return std::isfinite(f);});
  }
  template <std::size_t N> static bool validWeights(const std::array<float,N>& a) {
    if(!finite(a)) return false;
    float sum=0;
    for(float w:a){if(w<0)return false;sum+=w;}
    return std::abs(sum-1.0f)<1e-3f;
  }
public:
  void install(std::vector<Ref> data) {
    if(data.empty()||data.size()>11172)throw std::invalid_argument("invalid reference inventory");
    std::vector<uint32_t> ids;
    for(const auto& r:data) {
      if(r.cp<44032||r.cp>55203||!finite(r.t)||!finite(r.l)||!validWeights(r.tw)||!validWeights(r.lw))throw std::invalid_argument("invalid reference");
      ids.push_back(r.cp);
    }
    std::sort(ids.begin(),ids.end());
    if(std::adjacent_find(ids.begin(),ids.end())!=ids.end())throw std::invalid_argument("duplicate codepoint");
    refs=std::move(data);work.reserve(refs.size());matches.reserve(refs.size());
  }
  // Scratch storage reused, one PatternIndex per worker; read-only refs can
  // be shared after moving scratch to worker-owned memory in product port.
  const std::vector<Match>& search(const Query& q,std::size_t shortlist=32,std::size_t top=5) {
    const std::size_t n=refs.size();
    if(!finite(q.t)||!finite(q.l)||!n||!shortlist||shortlist>n||!top||top>n)throw std::invalid_argument("invalid search limits");
    work.resize(n);matches.clear();matches.reserve(n);
    for(std::size_t i=0;i<n;++i) {
      const float coarse=distance(refs[i].l,q.l,refs[i].lw);
      if(!std::isfinite(coarse))throw std::invalid_argument("non-finite coarse distance");
      work[i]={coarse,i};
    }
    float threshold=INFINITY;
    if(shortlist<n) {
      std::nth_element(work.begin(),work.begin()+shortlist-1,work.end(),[](const Work&a,const Work&b){return a.coarse<b.coarse;});
      threshold=work[shortlist-1].coarse+1e-7f;
    }
    for(const auto& x:work)if(x.coarse<=threshold) {
      const auto& r=refs[x.index];
      const float score=.65f*distance(r.t,q.t,r.tw)+.35f*x.coarse;
      if(!std::isfinite(score))throw std::invalid_argument("non-finite match distance");
      matches.push_back({r.cp,score});
    }
    // Retain the original full sort for small candidate sets. For large
    // sets, find the exact distance boundary first, retain every tie, then
    // sort only the retained entries by the original deterministic order.
    constexpr std::size_t partialSelectionMinimum=512;
    if(matches.size()>partialSelectionMinimum && matches.size()>top) {
      std::nth_element(matches.begin(),matches.begin()+top-1,matches.end(),
        [](const Match&a,const Match&b){return a.distance<b.distance;});
      const float edge=matches[top-1].distance+1e-7f;
      matches.erase(std::remove_if(matches.begin(),matches.end(),
        [edge](const Match&a){return a.distance>edge;}),matches.end());
    }
    std::sort(matches.begin(),matches.end(),[](const Match&a,const Match&b){return a.distance==b.distance?a.cp<b.cp:a.distance<b.distance;});
    if(matches.size()>top) {
      const float edge=matches[top-1].distance+1e-7f;
      matches.erase(std::find_if(matches.begin()+top,matches.end(),[edge](const Match&a){return a.distance>edge;}),matches.end());
    }
    return matches;
  }
};
}
