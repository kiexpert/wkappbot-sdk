#include "pattern_index.hpp"
#include <cassert>
#include <iostream>
#include <limits>
#include <cstring>
#include <random>

wk::Ref ref(uint32_t cp,float v) {
  wk::Ref r{};
  r.cp=cp; r.t.fill(v);r.l.fill(v);r.tw.fill(1.f/wk::temporal);r.lw.fill(1.f/wk::landmark);
  return r;
}
template<class F> void rejects(F f){bool threw=false;try{f();}catch(const std::invalid_argument&){threw=true;}assert(threw);}
// Independent full-sort oracle, including the original tolerance at both
// boundaries and the exact final distance/codepoint ordering.
std::vector<wk::Match> oracle(const std::vector<wk::Ref>& refs,const wk::Query& q,
                              std::size_t shortlist,std::size_t top) {
  std::vector<std::pair<float,std::size_t>> coarse;
  for(std::size_t i=0;i<refs.size();++i)
    coarse.push_back({wk::distance(refs[i].l,q.l,refs[i].lw),i});
  std::sort(coarse.begin(),coarse.end());
  const float boundary=shortlist==refs.size()?INFINITY:coarse[shortlist-1].first+1e-7f;
  std::vector<wk::Match> result;
  for(const auto& x:coarse)if(x.first<=boundary) {
    const auto& r=refs[x.second];
    result.push_back({r.cp,.65f*wk::distance(r.t,q.t,r.tw)+.35f*x.first});
  }
  std::sort(result.begin(),result.end(),[](const wk::Match&a,const wk::Match&b){
    return a.distance==b.distance?a.cp<b.cp:a.distance<b.distance;});
  if(result.size()>top) {
    const float edge=result[top-1].distance+1e-7f;
    result.erase(std::find_if(result.begin()+top,result.end(),
      [edge](const wk::Match&m){return m.distance>edge;}),result.end());
  }
  return result;
}
void exact(const std::vector<wk::Match>& got,const std::vector<wk::Match>& want) {
  assert(got.size()==want.size());
  for(std::size_t i=0;i<got.size();++i) {
    assert(got[i].cp==want[i].cp);
    assert(std::memcmp(&got[i].distance,&want[i].distance,sizeof(float))==0);
  }
}
void partialSelectionRegression() {
  std::mt19937 rng(20261225u);
  auto sample=[&](){return float(int(rng()%2049)-1024)/1024.f;};
  for(std::size_t n:{std::size_t(512),std::size_t(513),std::size_t(1024),std::size_t(11172)}) {
    for(int kind=0;kind<4;++kind) {
      std::vector<wk::Ref> refs;
      for(std::size_t i=0;i<n;++i) {
        auto r=ref(44032+static_cast<uint32_t>(i),0.f);
        if(kind==0){for(auto& x:r.t)x=sample();for(auto& x:r.l)x=sample();}
        else if(kind==1){r.t.fill(float(i%7)/10);r.l.fill(float(i%31)/10);}
        else if(kind==3){r.t.fill(float(i%7)*.0001f);r.l.fill(float(i%31)*.0001f);}
        refs.push_back(r);
      }
      std::shuffle(refs.begin(),refs.end(),rng);
      wk::PatternIndex a;a.install(refs);
      for(int qn=0;qn<3;++qn){
        wk::Query q{};if(kind==0){for(auto& x:q.t)x=sample();for(auto& x:q.l)x=sample();}
        for(std::size_t shortlist:{std::size_t(1),std::size_t(32),std::size_t(512),n})
          for(std::size_t top:{std::size_t(1),std::size_t(5),std::size_t(32),n})
            exact(a.search(q,shortlist,top),oracle(refs,q,shortlist,top));
      }
    }
  }
  wk::PatternIndex a;
  wk::Query q{};auto r=ref(44032,0.f);a.install({r});
  rejects([&]{a.search(q,1,0);});
  rejects([&]{a.search(q,1,2);});
  q.t[0]=std::numeric_limits<float>::infinity();rejects([&]{a.search(q,1,1);});
  q={};q.l[0]=std::numeric_limits<float>::max();rejects([&]{a.search(q,1,1);});
  q={};q.t[0]=std::numeric_limits<float>::max();rejects([&]{a.search(q,1,1);});
  q={};assert(a.search(q,1,1).front().cp==44032);
  // Even zero-weight lanes may overflow the subtraction and produce NaN.
  r.lw[0]=0.f;r.lw[1]+=1.f/wk::landmark;r.l[0]=-std::numeric_limits<float>::max();
  a.install({r});q.l[0]=std::numeric_limits<float>::max();
  rejects([&]{a.search(q,1,1);});
  a.install({ref(44032,0.f)});q={};assert(a.search(q,1,1).front().cp==44032);
}
int main(){
 wk::PatternIndex a;std::vector<wk::Ref> refs;
 for(uint32_t i=0;i<399;i++)refs.push_back(ref(44032+i,float(i)/10));
 a.install(refs);
 for(uint32_t i=0;i<399;i++) {
   wk::Query q{};q.t.fill(float(i)/10);q.l.fill(float(i)/10);
   auto shortList=a.search(q,32,5); auto full=a.search(q,399,5);
   assert(shortList.front().cp==44032+i && full.front().cp==shortList.front().cp);
 }
 wk::Query bad{};bad.l[0]=std::numeric_limits<float>::quiet_NaN();
 rejects([&]{a.search(bad,32);});
 wk::Query neutral{}; rejects([&]{a.search(neutral,0);});
 auto dup=refs;dup[1].cp=dup[0].cp;rejects([&]{a.install(dup);});
 auto nan=refs;nan[0].tw[0]=std::numeric_limits<float>::infinity();rejects([&]{a.install(nan);});
 auto badweight=refs;badweight[0].tw.fill(0);rejects([&]{a.install(badweight);});
 assert(a.search(neutral,32).front().cp==44032); // rejection preserves prior inventory
 for(auto&r:refs){r.t.fill(0);r.l.fill(0);}a.install(refs);
 auto ties=a.search(neutral,32,5);assert(ties.size()==399);assert(ties.front().cp==44032);assert(ties.back().cp==44430);
 partialSelectionRegression();
 std::cout<<"768 partial-selection parity cases, overflow rejection, and 399 fixed-ranking queries, ties and four rejection cases PASS\n";
}
