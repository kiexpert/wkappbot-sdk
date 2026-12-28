#include "native_grouped_review.hpp"
#include <chrono>
#include <iostream>
#include <iomanip>
#include <sstream>
using namespace wk::observed_review;
using Clock=std::chrono::steady_clock;
struct Query {std::vector<ObservedView> views;std::size_t k;Method method;};
int main(int argc,char** argv) try {
    if(argc!=2) throw std::invalid_argument("run, baseline, bench, or selftest");
    std::string mode=argv[1];
    if(mode=="selftest") {
        auto a=parse_key(std::string(64,'0'));auto b=a;b[3]=1;
        Index index({b,a});
        auto rows=grouped_candidates(index,{{b,"v",0,1},{a,"b",1,2},{a,"a",2,4},{a,"c",1,3}});
        if(rows.size()!=4||rows[0].variant!="c"||rows[1].variant!="a"||rows[2].variant!="b"||rows[3].standard!=b)return 1;
        bool detected=false;try{grouped_candidates(index,{{a,"v",1,2},{a,"v",2,3}});}catch(const std::invalid_argument&){detected=true;}
        if(!detected)return 1;
        detected=false;try{grouped_candidates(index,{{a,"v",1,0}});}catch(const std::invalid_argument&){detected=true;}
        return detected?0:1;
    }
    std::size_t n,nq;
    auto read_key=[](){std::string s;if(!(std::cin>>s))throw std::invalid_argument("missing key");return parse_key(s);};
    if(!(std::cin>>n)||n>100000)throw std::invalid_argument("invalid fixture inventory");
    std::vector<Key> keys;keys.reserve(n);
    for(std::size_t i=0;i<n;++i)keys.push_back(read_key());
    Index index(keys);
    if(!(std::cin>>nq)||nq>10000)throw std::invalid_argument("invalid query count");
    std::vector<Query> queries;
    for(std::size_t i=0;i<nq;++i) {
        std::string m;std::size_t k,nv;
        if(!(std::cin>>m>>k>>nv)||nv<1||nv>3||(m!="sum"&&m!="majority"))throw std::invalid_argument("invalid query fixture");
        Query q{{},k,m=="sum"?Method::sum:Method::majority};
        for(std::size_t j=0;j<nv;++j)q.views.push_back({read_key(),read_key()});
        queries.push_back(std::move(q));
    }
    if(mode=="run"||mode=="baseline") {
        for(const auto& q:queries) {
            auto result=index.search(q.views,q.k,q.method,mode=="baseline");
            std::cout<<result.size();
            for(const auto& link:result)std::cout<<' '<<hex_key(link.standard)<<' '<<link.num<<' '<<link.den;
            std::cout<<'\n';
        }
    } else if(mode=="bench") {
        std::array<std::vector<double>,4> times;
        std::vector<std::string> key_strings; for(const auto& key:keys)key_strings.push_back(hex_key(key));
        std::uint64_t checksum=0;
        auto time=[&](auto fn){auto t=Clock::now();auto result=fn();auto elapsed=std::chrono::duration<double,std::micro>(Clock::now()-t).count();checksum+=result.size();return elapsed;};
        for(unsigned repeat=0;repeat<8;++repeat) for(const auto& q:queries) {
            // Alternate warm baseline and optimized to reduce order bias.
            for(unsigned j=0;j<2;++j) {
                unsigned which=(j+repeat)%2;
                times[which].push_back(time([&]{return index.search(q.views,q.k,q.method,which==1);}));
            }
            times[2].push_back(time([&]{return Index(keys).search(q.views,q.k,q.method);}));
            std::vector<std::pair<std::string,std::string>> view_strings;
            for(const auto& v:q.views)view_strings.emplace_back(hex_key(v.value),hex_key(v.known));
            times[3].push_back(time([&]{
                std::vector<Key> parsed;parsed.reserve(key_strings.size());
                for(const auto& key:key_strings)parsed.push_back(parse_key(key));
                std::vector<ObservedView> views;
                for(const auto& v:view_strings)views.push_back({parse_key(v.first),parse_key(v.second)});
                auto matches=Index(std::move(parsed)).search(views,q.k,q.method);
                std::vector<std::string> formatted;formatted.reserve(matches.size());
                for(const auto& link:matches)formatted.push_back(hex_key(link.standard));
                return formatted;
            }));
        }
        std::cout<<std::setprecision(9);
        for(auto& ts:times){
            std::sort(ts.begin(),ts.end());
            if(ts.empty())return 1;
            std::cout<<ts[ts.size()/2]<<' '<<ts[(ts.size()-1)*95/100]<<' ';
        }
        std::cout<<checksum<<'\n';
    } else throw std::invalid_argument("unknown mode");
    return 0;
} catch(const std::exception& e) { std::cerr<<e.what()<<'\n';return 2; }
