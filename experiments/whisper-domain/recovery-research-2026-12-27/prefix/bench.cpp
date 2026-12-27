#include <algorithm>
#include <array>
#include <bit>
#include <chrono>
#include <cstdint>
#include <fstream>
#include <iostream>
#include <limits>
#include <set>
#include <stdexcept>
#include <vector>
#include <numeric>
using Clock=std::chrono::steady_clock;
struct Row{uint32_t label;std::vector<uint16_t> code;std::array<uint16_t,24> q{};};
struct Entry{uint64_t key;uint32_t row;bool operator<(const Entry&o)const{return key<o.key||(key==o.key&&row<o.row);}};
using Entries=std::vector<Entry>;
static uint64_t key(const Row&r,int k){uint64_t v=0;for(int i=0;i<k;++i)v=(v<<15)|r.code[i];return v;}
static std::vector<Row> read(std::ifstream&f,uint32_t n){
 std::vector<Row> rows;for(uint32_t i=0;i<n;i++){Row r{};uint32_t count;f.read((char*)&r.label,4);f.read((char*)&count,4);if(!f||count>128)throw std::runtime_error("bounds");r.code.resize(count);f.read((char*)r.code.data(),count*2);if(!f)throw std::runtime_error("truncated");for(int j=0;j<24&&count;j++)r.q[j]=r.code[(j*(count-1)+11)/23];rows.push_back(std::move(r));}return rows;}
static Entries build(const std::vector<Row>&r,int k){Entries e;e.reserve(r.size());for(uint32_t i=0;i<r.size();i++)if(r[i].code.size()>=size_t(k))e.push_back({key(r[i],k),i});std::sort(e.begin(),e.end());return e;}
static std::vector<uint32_t> lookup(const Entries&e,const Row&q,int k){std::vector<uint32_t> ids;if(q.code.size()<size_t(k))return ids;auto v=key(q,k);auto a=std::lower_bound(e.begin(),e.end(),Entry{v,0});auto b=std::upper_bound(e.begin(),e.end(),Entry{v,UINT32_MAX});ids.reserve(b-a);for(auto i=a;i!=b;++i)ids.push_back(i->row);return ids;}
static std::vector<uint32_t> scan(const std::vector<Row>&r,const Row&q,int k){std::vector<uint32_t> ids;if(q.code.size()<size_t(k))return ids;uint64_t v=key(q,k);for(uint32_t i=0;i<r.size();i++)if(r[i].code.size()>=size_t(k)&&key(r[i],k)==v)ids.push_back(i);return ids;}
static std::vector<uint32_t> exact(const std::vector<Row>&r,const Row&q,const std::vector<uint32_t>*cand=nullptr){std::vector<uint32_t> ids;if(q.code.empty())return ids;auto append=[&](uint32_t i){if(r[i].code==q.code)ids.push_back(i);};if(cand){for(auto i:*cand)append(i);}else for(uint32_t i=0;i<r.size();i++)append(i);return ids;}
struct Best{int d=INT32_MAX;std::vector<uint32_t> ids;bool operator==(const Best&o)const{return d==o.d&&ids==o.ids;}};
static Best nearest(const std::vector<Row>&r,const Row&q,const std::vector<uint32_t>*cand=nullptr){Best b;if(q.code.empty())return b;auto add=[&](uint32_t i){if(r[i].code.empty())return;int d=0;for(int j=0;j<24;j++)d+=std::popcount(uint16_t(r[i].q[j]^q.q[j]));if(d<b.d){b.d=d;b.ids={i};}else if(d==b.d)b.ids.push_back(i);};if(cand){for(auto i:*cand)add(i);}else for(uint32_t i=0;i<r.size();i++)add(i);return b;}
static double us(Clock::time_point a){return std::chrono::duration<double,std::micro>(Clock::now()-a).count();}
static double pct(std::vector<double> v,double p){std::sort(v.begin(),v.end());return v[std::min(v.size()-1,size_t(p*v.size()))];}
static volatile size_t sink=0;
int main(int argc,char**argv){
 if(argc!=2){std::cout<<"usage: bench input.bin\n";return 0;}
 std::ifstream f(argv[1],std::ios::binary);uint32_t nr,nq;f.read((char*)&nr,4);f.read((char*)&nq,4);auto refs=read(f,nr),qs=read(f,nq);
 std::set<uint32_t> labels;for(auto&r:refs)labels.insert(r.label);
 auto e1=build(refs,1);auto e2=build(refs,2);auto e3=build(refs,3);
 size_t known=0,oov=0;for(auto&q:qs)(labels.count(q.label)&&q.label?known:oov)++;
 std::cout<<"ROWS "<<nr<<" "<<nq<<" known "<<known<<" oov "<<oov<<" entries_memory_bytes "<<(e1.capacity()+e2.capacity()+e3.capacity())*sizeof(Entry)<<" entry_size "<<sizeof(Entry)<<"\n";
 for(int k=1;k<=3;k++){
  const auto&e=k==1?e1:k==2?e2:e3;size_t none=0,amb=0,hit=0,oovmatch=0,parity=0;std::vector<double> ci,cs,buildt,first;std::vector<double> posting;
  for(auto&q:qs){auto x=lookup(e,q,k);auto z=scan(refs,q,k);if(x!=z)throw std::runtime_error("prefix parity");parity++;std::set<uint32_t> ls;for(auto i:x)ls.insert(refs[i].label);none+=ls.empty();amb+=ls.size()>1;if(labels.count(q.label)&&q.label)hit+=ls.count(q.label);else oovmatch+=!ls.empty();posting.push_back(x.size());}
  // Repeated warm lookup and exhaustive prefix scan, both materialize identical row IDs.
  for(int r=0;r<20;r++)for(auto&q:qs){auto t=Clock::now();auto x=lookup(e,q,k);ci.push_back(us(t));sink=sink+x.size();t=Clock::now();auto z=scan(refs,q,k);cs.push_back(us(t));sink=sink+z.size();}
  for(int r=0;r<30;r++){auto t=Clock::now();auto cold=build(refs,k);buildt.push_back(us(t));t=Clock::now();auto v=lookup(cold,qs[r%qs.size()],k);first.push_back(us(t));sink=sink+v.size();}
  std::cout<<"PREFIX "<<k<<" parity "<<parity<<" hit "<<hit<<"/"<<known<<" nomatch "<<none<<" ambiguous "<<amb<<" oovmatch "<<oovmatch<<"/"<<oov<<" postings_p50 "<<pct(posting,.5)<<" p95 "<<pct(posting,.95)<<" warm_us "<<pct(ci,.5)<<" "<<pct(ci,.95)<<" scan_us "<<pct(cs,.5)<<" "<<pct(cs,.95)<<" build_us "<<pct(buildt,.5)<<" "<<pct(buildt,.95)<<" first_us "<<pct(first,.5)<<" "<<pct(first,.95)<<"\n";
 }
 size_t exactmatch=0,exacthit=0,exactoov=0,cert=0,nearesthit=0,nearoov=0;std::vector<double> et,es,ht,ns;
 for(auto&q:qs){
  int k=std::min<size_t>(3,q.code.size());std::vector<uint32_t> c;if(k)c=lookup(k==1?e1:k==2?e2:e3,q,k);
  auto x=exact(refs,q,&c),z=exact(refs,q);if(x!=z)throw std::runtime_error("exact parity");std::set<uint32_t> ls;for(auto i:x)ls.insert(refs[i].label);exactmatch+=!ls.empty();if(labels.count(q.label)&&q.label)exacthit+=ls.count(q.label);else exactoov+=!ls.empty();
  auto p=lookup(e1,q,1);Best b=nearest(refs,q,&p);if(b.d==0)cert++;else b=nearest(refs,q);Best full=nearest(refs,q);if(!(b==full))throw std::runtime_error("nearest parity");std::set<uint32_t> nl;for(auto i:b.ids)nl.insert(refs[i].label);if(labels.count(q.label)&&q.label)nearesthit+=nl.size()==1&&nl.count(q.label);else nearoov+=!nl.empty();
 }
 for(int r=0;r<10;r++)for(auto&q:qs){int k=std::min<size_t>(3,q.code.size());auto t=Clock::now();std::vector<uint32_t> c;if(k)c=lookup(k==1?e1:k==2?e2:e3,q,k);auto x=exact(refs,q,&c);et.push_back(us(t));sink=sink+x.size();t=Clock::now();auto z=exact(refs,q);es.push_back(us(t));sink=sink+z.size();t=Clock::now();auto p=lookup(e1,q,1);Best b=nearest(refs,q,&p);if(b.d!=0)b=nearest(refs,q);ht.push_back(us(t));sink=sink+b.ids.size();t=Clock::now();auto full=nearest(refs,q);ns.push_back(us(t));sink=sink+full.ids.size();}
 std::cout<<"EXACT parity "<<nq<<" matched "<<exactmatch<<" truthhit "<<exacthit<<"/"<<known<<" oovmatch "<<exactoov<<"/"<<oov<<" index_us "<<pct(et,.5)<<" "<<pct(et,.95)<<" scan_us "<<pct(es,.5)<<" "<<pct(es,.95)<<"\n";
 std::cout<<"NEAR parity "<<nq<<" zero_cert "<<cert<<" fallback "<<nq-cert<<" strict "<<nearesthit<<"/"<<known<<" oov_candidates "<<nearoov<<"/"<<oov<<" hybrid_us "<<pct(ht,.5)<<" "<<pct(ht,.95)<<" exhaustive_us "<<pct(ns,.5)<<" "<<pct(ns,.95)<<"\n";
}
