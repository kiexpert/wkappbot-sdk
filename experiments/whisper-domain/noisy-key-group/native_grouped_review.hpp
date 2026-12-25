#pragma once
// Research only: lexical candidate grouping, not a recognition/acceptance path.
#include <algorithm>
#include <array>
#include <cstdint>
#include <stdexcept>
#include <string>
#include <tuple>
#include <utility>
#include <vector>

namespace wk::observed_review {
using Key = std::array<std::uint64_t, 4>;
inline Key parse_key(const std::string& s) {
    if (s.size() != 64) throw std::invalid_argument("256-bit key required");
    Key k{};
    for (std::size_t i=0;i<s.size();++i) {
        unsigned v;
        if (s[i]>='0' && s[i]<='9') v=unsigned(s[i]-'0');
        else if(s[i]>='a' && s[i]<='f') v=unsigned(s[i]-'a'+10);
        else throw std::invalid_argument("lowercase hex required");
        k[i/16]=(k[i/16]<<4)|v;
    }
    return k;
}
inline std::string hex_key(const Key& k) {
    constexpr char digits[]="0123456789abcdef";
    std::string s;
    s.reserve(64);
    for(auto word:k) for(int shift=60;shift>=0;shift-=4) s.push_back(digits[(word>>shift)&15]);
    return s;
}
inline unsigned popcount(std::uint64_t x) {
#if !defined(WK_FORCE_PORTABLE) && (defined(__GNUC__) || defined(__clang__))
    return unsigned(__builtin_popcountll(x));
#else
    x -= (x >> 1) & UINT64_C(0x5555555555555555);
    x = (x & UINT64_C(0x3333333333333333)) + ((x >> 2) & UINT64_C(0x3333333333333333));
    return unsigned((((x+(x>>4)) & UINT64_C(0x0f0f0f0f0f0f0f0f))*UINT64_C(0x0101010101010101))>>56);
#endif
}
struct ObservedView {Key value, known;};
enum class Method {sum, majority};
struct Prepared {
    std::array<ObservedView,3> views{};
    unsigned count{}, denominator{};
};
inline Prepared prepare(const std::vector<ObservedView>& input,Method method) {
    if(input.empty()||input.size()>3) throw std::invalid_argument("one to three views required");
    Prepared p;
    if(method==Method::sum) {
        p.count=unsigned(input.size());
        std::copy(input.begin(),input.end(),p.views.begin());
    } else if(method==Method::majority) {
        p.count=1;
        // Three views maximum. Strict majority means exclusive evidence on
        // one side, or at least two observations of that side. Equal votes
        // and unobserved bits become unknown, exactly like Python.
        for(std::size_t w=0;w<4;++w) {
            std::array<std::uint64_t,3> ones{},zeros{};
            for(std::size_t i=0;i<input.size();++i) {
                ones[i]=input[i].value[w]&input[i].known[w];
                zeros[i]=~input[i].value[w]&input[i].known[w];
            }
            auto any=[](const auto& a){return a[0]|a[1]|a[2];};
            auto two=[](const auto& a){return (a[0]&a[1])|(a[0]&a[2])|(a[1]&a[2]);};
            auto yes=(any(ones)&~any(zeros))|two(ones);
            auto no=(any(zeros)&~any(ones))|two(zeros);
            p.views[0].value[w]=yes;
            p.views[0].known[w]=yes|no;
        }
    } else throw std::invalid_argument("unknown method");
    for(unsigned i=0;i<p.count;++i) for(auto word:p.views[i].known) p.denominator+=popcount(word);
    return p;
}
inline unsigned mismatches(const Key& key,const Prepared& p) {
    unsigned n=0;
    for(unsigned i=0;i<p.count;++i)
        for(std::size_t w=0;w<4;++w)
            n+=popcount((key[w]^p.views[i].value[w])&p.views[i].known[w]);
    return n;
}
struct Link {
    Key standard; unsigned num,den;
    bool operator==(const Link& b)const{return standard==b.standard&&num==b.num&&den==b.den;}
};
struct Candidate {
    Key standard; std::string variant; unsigned num,den;
};
inline void validate_candidate(const Candidate& c) {
    // Exact generated native score domain: <= 3 observed 256-bit views.
    // Python also accepts arbitrary external integers; this native prototype
    // deliberately does not claim that separate unrestricted API domain.
    if(c.variant.empty()||!c.den||c.den>768||c.num>c.den)
        throw std::invalid_argument("invalid native candidate ratio");
}
inline bool rational_less(const Candidate& a,const Candidate& b) {
    validate_candidate(a);validate_candidate(b);
    return std::make_tuple(a.standard,std::uint64_t(a.num)*b.den,a.variant)
         < std::make_tuple(b.standard,std::uint64_t(b.num)*a.den,b.variant);
}
class Index {
    std::vector<Key> keys_;
    using Rank=std::pair<unsigned,std::size_t>;
public:
    explicit Index(std::vector<Key> keys):keys_(std::move(keys)) {
        std::sort(keys_.begin(),keys_.end());
        if(std::adjacent_find(keys_.begin(),keys_.end())!=keys_.end())
            throw std::invalid_argument("duplicate canonical key");
    }
    const std::vector<Key>& keys()const{return keys_;}
    std::vector<Link> search(const std::vector<ObservedView>& views,std::size_t shortlist,
                             Method method,bool baseline=false)const {
        if(!shortlist) throw std::invalid_argument("positive shortlist required");
        auto q=prepare(views,method);
        if(!q.denominator||keys_.empty())return {};
        std::vector<Rank> rank;
        rank.reserve(keys_.size());
        const auto k=std::min(shortlist,keys_.size());
        if(baseline || keys_.size()<=64 || k==keys_.size()) {
            for(std::size_t i=0;i<keys_.size();++i)rank.emplace_back(mismatches(keys_[i],q),i);
            std::sort(rank.begin(),rank.end());
            const auto cutoff=rank[k-1].first;
            rank.erase(std::find_if(rank.begin()+k,rank.end(),[cutoff](const auto& r){return r.first>cutoff;}),rank.end());
        } else {
            // Distances have exactly 769 possible integer values. A histogram
            // finds the kth boundary without sorting the whole inventory.
            std::array<std::size_t,769> histogram{};
            std::vector<std::uint16_t> scores(keys_.size());
            for(std::size_t i=0;i<keys_.size();++i) {
                const auto n=mismatches(keys_[i],q);
                scores[i]=std::uint16_t(n); ++histogram[n];
            }
            unsigned cutoff=0; std::size_t cumulative=0;
            for(;;++cutoff) {cumulative+=histogram[cutoff];if(cumulative>=k)break;}
            rank.reserve(cumulative);
            for(std::size_t i=0;i<keys_.size();++i) if(scores[i]<=cutoff)rank.emplace_back(scores[i],i);
            std::sort(rank.begin(),rank.end());
        }
        std::vector<Link> result;
        result.reserve(rank.size());
        for(const auto& r:rank)result.push_back({keys_[r.second],r.first,q.denominator});
        return result;
    }
};
// Grouped presentation: standard rows implied by keys; variant candidates
// remain multiply linked. This only sorts validated generated native ratios.
inline std::vector<Candidate> grouped_candidates(const Index& index,std::vector<Candidate> links) {
    for(const auto& c:links) {
        validate_candidate(c);
        if(!std::binary_search(index.keys().begin(),index.keys().end(),c.standard))
            throw std::invalid_argument("unknown canonical group");
    }
    auto by_identity=[](const Candidate& a,const Candidate& b){return std::tie(a.standard,a.variant)<std::tie(b.standard,b.variant);};
    std::sort(links.begin(),links.end(),by_identity);
    for(std::size_t i=1;i<links.size();++i)
        if(!by_identity(links[i-1],links[i]))throw std::invalid_argument("duplicate candidate link");
    std::sort(links.begin(),links.end(),rational_less);
    return links;
}
}
