#include "pattern_index.hpp"
#include <cassert>
#include <iostream>
#include <limits>

wk::Ref ref(uint32_t cp,float v) {
  wk::Ref r{};
  r.cp=cp; r.t.fill(v);r.l.fill(v);r.tw.fill(1.f/wk::temporal);r.lw.fill(1.f/wk::landmark);
  return r;
}
template<class F> void rejects(F f){bool threw=false;try{f();}catch(const std::invalid_argument&){threw=true;}assert(threw);}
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
 std::cout<<"399 fixed-ranking queries, ties and four rejection cases PASS\n";
}
