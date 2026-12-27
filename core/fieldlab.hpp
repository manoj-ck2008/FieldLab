#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <span>
#include <type_traits>

namespace fieldlab {
constexpr std::size_t capacity = 8192;
constexpr std::int64_t block_ns = 2'000'000'000;
constexpr double tau = 6.283185307179586476925286766559;
constexpr std::uint32_t abi_v2_version = 2;
constexpr std::size_t abi_v2_slots = 24;

struct Sample {
    std::int64_t ns;
    float x, y, z;
    std::int32_t accuracy;    // -1 when quality is unknown (CSV replay), 0 means unreliable
};
static_assert(std::is_trivially_copyable_v<Sample> && sizeof(Sample) == 24);
static_assert(offsetof(Sample, ns) == 0);
static_assert(offsetof(Sample, x) == 8);
static_assert(offsetof(Sample, y) == 12);
static_assert(offsetof(Sample, z) == 16);
static_assert(offsetof(Sample, accuracy) == 20);

enum class Gate : int { ok, invalid, unreliable, slow, irregular, gap, repeats, too_short, ill_conditioned };
constexpr const char* gate_name(Gate g) {
    switch(g) {
        case Gate::ok: return "exploratory";
        case Gate::invalid: return "invalid";
        case Gate::unreliable: return "unreliable";
        case Gate::slow: return "slow";
        case Gate::irregular: return "irregular";
        case Gate::gap: return "gap";
        case Gate::repeats: return "repeats";
        case Gate::too_short: return "too_short";
        default: return "ill_conditioned";
    }
}

enum class BridgeStatus : int {
    ok = 0,
    null_buffer = 1,
    bad_count = 2,
    bad_capacity = 3,
    non_direct = 4,
    alloc_failed = 5,
    invalid_samples = 6,
    bad_version = 7
};

namespace presence {
constexpr std::uint32_t core_summary = 1u << 0;
constexpr std::uint32_t slow_quantiles = 1u << 1;
constexpr std::uint32_t fit_50hz = 1u << 2;
constexpr std::uint32_t accuracy_summary = 1u << 3;
} // namespace presence

namespace quality_bits {
constexpr std::uint32_t unreliable = 1u << 0;
constexpr std::uint32_t slow = 1u << 1;
constexpr std::uint32_t gap = 1u << 2;
constexpr std::uint32_t irregular = 1u << 3;
constexpr std::uint32_t repeats = 1u << 4;
constexpr std::uint32_t too_short = 1u << 5;
constexpr std::uint32_t ill_conditioned = 1u << 6;
constexpr std::uint32_t unknown_accuracy = 1u << 7;
} // namespace quality_bits

struct Result {
    Gate gate = Gate::invalid;
    double rate_hz = 0, total_uT = 0, jitter_p99 = 0, max_gap_ratio = 0, repeat_fraction = 0;
    double fit_uT = 0;    // only valid for Gate::ok
    std::size_t blocks = 0, plans_built = 0;
};

struct ResultV2 {
    BridgeStatus status = BridgeStatus::invalid_samples;
    std::uint32_t presence_mask = 0;
    std::uint32_t quality_flags = 0;
    Gate gate = Gate::invalid;
    std::size_t count = 0;
    std::int64_t span_ns = 0;
    double rate_hz = 0;
    double total_uT = 0;
    double total_q10_uT = 0;
    double total_q90_uT = 0;
    double total_mad_uT = 0;
    double axis_med_x_uT = 0;
    double axis_med_y_uT = 0;
    double axis_med_z_uT = 0;
    double jitter_p99 = 0;
    double max_gap_ratio = 0;
    double repeat_fraction = 0;
    std::size_t blocks = 0;
    std::size_t plans_built = 0;
    double fit_uT = 0;    // only valid when (presence_mask & presence::fit_50hz) != 0 && gate == Gate::ok
    std::size_t unreliable_count = 0;
    std::size_t unknown_accuracy_count = 0;
    std::int32_t min_accuracy = -1;
    std::int32_t max_accuracy = -1;
};

inline double quantile(double* a, std::size_t n, double p) {
    const double pos = p*static_cast<double>(n-1);
    const auto j = static_cast<std::size_t>(pos);
    std::nth_element(a,a+j,a+n);
    const double lo=a[j];
    return (j+1==n || pos==j) ? lo : lo+(*std::min_element(a+j+1,a+n)-lo)*(pos-j);
}

// Fixed size to keep heap allocation out of the hot path. Own one Workspace per worker,
// allocated once on the heap. The exact same time offsets are required for plan reuse.
class Projection {
    std::array<std::int64_t,capacity> t_{};
    std::array<double,capacity> x_{}, y_{};
    std::size_t n_=0;
    double freq_hz_=50.0;
public:
    bool matches(std::span<const Sample> s, double freq_hz = 50.0) const {
        if (s.size()!=n_ || n_==0 || freq_hz != freq_hz_) return false;
        for (std::size_t i=0;i<n_;++i) if(s[i].ns-s[0].ns!=t_[i]) return false;
        return true;
    }
    // Residualise cos and sin against intercept and linear time. Invert just
    // the 2x2 residual Gram matrix. All input times come from a validated 2 s block.
    bool build(std::span<const Sample> s, double freq_hz = 50.0) {
        n_=0;
        const auto n=s.size();
        if(n<4 || n>capacity || !std::isfinite(freq_hz) || freq_hz <= 0.0) return false;
        double mt=0, mx=0, my=0;
        for(std::size_t i=0;i<n;++i) {
            t_[i]=s[i].ns-s[0].ns;
            const double t=t_[i]*1e-9, angle=freq_hz*tau*t;
            mt+=t; mx+=(x_[i]=std::cos(angle)); my+=(y_[i]=std::sin(angle));
        }
        mt/=n; mx/=n; my/=n;
        double tt=0,tx=0,ty=0;
        for(std::size_t i=0;i<n;++i){
            const double t=t_[i]*1e-9-mt;
            tt+=t*t; tx+=t*(x_[i]-mx); ty+=t*(y_[i]-my);
        }
        if(!(tt>1e-12)) return false;
        tx/=tt;ty/=tt;
        double xx=0, yy=0, xy=0;
        for(std::size_t i=0;i<n;++i){
            const double t=t_[i]*1e-9-mt;
            const double a=(x_[i]-=mx+tx*t), b=(y_[i]-=my+ty*t);
            xx+=a*a; yy+=b*b; xy+=a*b;
        }
        const double det=xx*yy-xy*xy;
        if(!(det>1e-10*static_cast<double>(n)*n)) return false;
        for(std::size_t i=0;i<n;++i){
            const double a=x_[i], b=y_[i];
            x_[i]=(yy*a-xy*b)/det;
            y_[i]=(xx*b-xy*a)/det;
        }
        freq_hz_=freq_hz;
        n_=n;return true;
    }
    // Four lanes break reduction dependencies while retaining FP64 accumulation.
    // Call only after a successful build or exact time-grid match.
    double project(std::span<const Sample> s) const {
        if(n_==0 || n_!=s.size()) return std::numeric_limits<double>::quiet_NaN();
        double sums[6][4]{};
        for(std::size_t i=0;i<n_;++i){
            const auto j=i&3u;
            const auto& v=s[i];
            const double a=x_[i],b=y_[i];
            sums[0][j]+=a*v.x; sums[1][j]+=a*v.y; sums[2][j]+=a*v.z;
            sums[3][j]+=b*v.x; sums[4][j]+=b*v.y; sums[5][j]+=b*v.z;
        }
        double e=0;
        for(const auto& r:sums){const double a=(r[0]+r[1])+(r[2]+r[3]);e+=a*a;}
        return std::sqrt(e*0.5);
    }
};

struct Workspace {
    Projection projection;
    std::array<double,capacity> tmp{};
    std::array<double,capacity/350+1> amps{};
};

inline bool validate_sample(const Sample& v, const Sample* prev) {
    if (v.ns < 0) return false;
    if (prev && v.ns <= prev->ns) return false;
    if (!std::isfinite(v.x) || !std::isfinite(v.y) || !std::isfinite(v.z)) return false;
    if (std::abs(v.x) > 1e6 || std::abs(v.y) > 1e6 || std::abs(v.z) > 1e6) return false;
    if (v.accuracy < -1 || v.accuracy > 3) return false;
    return true;
}

inline Result analyse(std::span<const Sample> a,Workspace& w,bool reuse=true) {
    const auto n=a.size(); Result r;
    if(n<5 || n>capacity) return r;
    std::size_t repeats=0; bool unreliable=false;
    for(std::size_t i=0;i<n;++i){
        const auto& v=a[i];
        if(!validate_sample(v, i ? &a[i-1] : nullptr)) return r;
        unreliable|=v.accuracy==0;
        if(i && v.x==a[i-1].x && v.y==a[i-1].y && v.z==a[i-1].z) ++repeats;
        const double x=v.x,y=v.y,z=v.z;
        w.tmp[i]=std::sqrt(x*x+y*y+z*z);
    }
    r.total_uT=quantile(w.tmp.data(),n,.5);
    for(std::size_t i=1;i<n;++i)w.tmp[i-1]=static_cast<double>(a[i].ns-a[i-1].ns);
    const double dt=quantile(w.tmp.data(),n-1,.5);
    const auto span=a.back().ns-a[0].ns;
    r.rate_hz=(n-1)*1e9/static_cast<double>(span);
    r.repeat_fraction=static_cast<double>(repeats)/(n-1);
    for(std::size_t i=0;i<n-1;++i){
        const double q=w.tmp[i]/dt;
        r.max_gap_ratio=std::max(r.max_gap_ratio,q); w.tmp[i]=std::abs(q-1);
    }
    r.jitter_p99=quantile(w.tmp.data(),n-1,.99);
    if(unreliable)r.gate=Gate::unreliable;
    else if(std::min(r.rate_hz,1e9/dt)<179.999)r.gate=Gate::slow;
    else if(r.max_gap_ratio>1.6000001)r.gate=Gate::gap;
    else if(r.jitter_p99>.1000001)r.gate=Gate::irregular;
    else if(r.repeat_fraction>.10)r.gate=Gate::repeats;
    else if(span+dt+1<3*block_ns)r.gate=Gate::too_short;
    else {
        std::size_t first=0;
        for(std::int64_t end=block_ns; end<=span+dt+1; end+=block_ns) {
            std::size_t last=first;
            while(last<n && a[last].ns-a[0].ns<end) ++last;
            if(last-first<350 || r.blocks>=w.amps.size()){r.gate=Gate::gap;return r;}
            const auto part=a.subspan(first,last-first);
            if(!reuse||!w.projection.matches(part)){
                if(!w.projection.build(part)){r.gate=Gate::ill_conditioned;return r;}
                ++r.plans_built;
            }
            const double amp=w.projection.project(part);
            if(!std::isfinite(amp)){r.gate=Gate::ill_conditioned;return r;}
            w.amps[r.blocks++]=amp;
            first=last;
        }
        if(r.blocks<3){r.gate=Gate::too_short;return r;}
        r.fit_uT=quantile(w.amps.data(),r.blocks,.5);r.gate=Gate::ok;
    }
    return r;
}

inline ResultV2 analyse_v2(std::span<const Sample> a, Workspace& w, bool reuse = true) {
    ResultV2 r;
    const auto n = a.size();
    if (n < 5 || n > capacity) {
        r.status = BridgeStatus::bad_count;
        return r;
    }
    std::size_t repeats = 0;
    std::size_t unreliable_cnt = 0;
    std::size_t unknown_acc_cnt = 0;
    std::int32_t min_acc = a[0].accuracy;
    std::int32_t max_acc = a[0].accuracy;

    for (std::size_t i = 0; i < n; ++i) {
        const auto& v = a[i];
        if (!validate_sample(v, i ? &a[i - 1] : nullptr)) {
            r.status = BridgeStatus::invalid_samples;
            return r;
        }
        if (v.accuracy == 0) ++unreliable_cnt;
        if (v.accuracy == -1) ++unknown_acc_cnt;
        min_acc = std::min(min_acc, v.accuracy);
        max_acc = std::max(max_acc, v.accuracy);
        if (i && v.x == a[i - 1].x && v.y == a[i - 1].y && v.z == a[i - 1].z) ++repeats;
        const double x = v.x, y = v.y, z = v.z;
        w.tmp[i] = std::sqrt(x * x + y * y + z * z);
    }

    r.status = BridgeStatus::ok;
    r.count = n;
    r.span_ns = a.back().ns - a[0].ns;
    r.unreliable_count = unreliable_cnt;
    r.unknown_accuracy_count = unknown_acc_cnt;
    r.min_accuracy = min_acc;
    r.max_accuracy = max_acc;
    r.presence_mask = presence::core_summary | presence::slow_quantiles | presence::accuracy_summary;

    // Quantiles on magnitudes (preserve linear interpolation at p*(n-1)).
    r.total_uT = quantile(w.tmp.data(), n, 0.5);
    r.total_q10_uT = quantile(w.tmp.data(), n, 0.1);
    r.total_q90_uT = quantile(w.tmp.data(), n, 0.9);
    for (std::size_t i = 0; i < n; ++i) {
        w.tmp[i] = std::abs(w.tmp[i] - r.total_uT);
    }
    r.total_mad_uT = quantile(w.tmp.data(), n, 0.5);

    // Axis medians (FP64).
    for (std::size_t i = 0; i < n; ++i) w.tmp[i] = static_cast<double>(a[i].x);
    r.axis_med_x_uT = quantile(w.tmp.data(), n, 0.5);
    for (std::size_t i = 0; i < n; ++i) w.tmp[i] = static_cast<double>(a[i].y);
    r.axis_med_y_uT = quantile(w.tmp.data(), n, 0.5);
    for (std::size_t i = 0; i < n; ++i) w.tmp[i] = static_cast<double>(a[i].z);
    r.axis_med_z_uT = quantile(w.tmp.data(), n, 0.5);

    // Timing metrics (exact integer differences before double conversion).
    for (std::size_t i = 1; i < n; ++i) w.tmp[i - 1] = static_cast<double>(a[i].ns - a[i - 1].ns);
    const double dt = quantile(w.tmp.data(), n - 1, 0.5);
    r.rate_hz = static_cast<double>(n - 1) * 1e9 / static_cast<double>(r.span_ns);
    r.repeat_fraction = static_cast<double>(repeats) / static_cast<double>(n - 1);
    for (std::size_t i = 0; i < n - 1; ++i) {
        const double q = w.tmp[i] / dt;
        r.max_gap_ratio = std::max(r.max_gap_ratio, q);
        w.tmp[i] = std::abs(q - 1.0);
    }
    r.jitter_p99 = quantile(w.tmp.data(), n - 1, 0.99);

    // Independent quality flags (all evaluated even if an earlier gate fails).
    if (unreliable_cnt > 0) r.quality_flags |= quality_bits::unreliable;
    if (unknown_acc_cnt > 0) r.quality_flags |= quality_bits::unknown_accuracy;
    if (std::min(r.rate_hz, 1e9 / dt) < 179.999) r.quality_flags |= quality_bits::slow;
    if (r.max_gap_ratio > 1.6000001) r.quality_flags |= quality_bits::gap;
    if (r.jitter_p99 > 0.1000001) r.quality_flags |= quality_bits::irregular;
    if (r.repeat_fraction > 0.10) r.quality_flags |= quality_bits::repeats;
    if (static_cast<double>(r.span_ns) + dt + 1.0 < static_cast<double>(3 * block_ns)) {
        r.quality_flags |= quality_bits::too_short;
    }

    // Preserve exact v1 gate precedence.
    if (r.quality_flags & quality_bits::unreliable) r.gate = Gate::unreliable;
    else if (r.quality_flags & quality_bits::slow) r.gate = Gate::slow;
    else if (r.quality_flags & quality_bits::gap) r.gate = Gate::gap;
    else if (r.quality_flags & quality_bits::irregular) r.gate = Gate::irregular;
    else if (r.quality_flags & quality_bits::repeats) r.gate = Gate::repeats;
    else if (r.quality_flags & quality_bits::too_short) r.gate = Gate::too_short;
    else {
        std::size_t first = 0;
        for (std::int64_t end = block_ns; static_cast<double>(end) <= static_cast<double>(r.span_ns) + dt + 1.0; end += block_ns) {
            std::size_t last = first;
            while (last < n && a[last].ns - a[0].ns < end) ++last;
            if (last - first < 350 || r.blocks >= w.amps.size()) {
                r.gate = Gate::gap;
                r.quality_flags |= quality_bits::gap;
                return r;
            }
            const auto part = a.subspan(first, last - first);
            if (!reuse || !w.projection.matches(part)) {
                if (!w.projection.build(part)) {
                    r.gate = Gate::ill_conditioned;
                    r.quality_flags |= quality_bits::ill_conditioned;
                    return r;
                }
                ++r.plans_built;
            }
            const double amp = w.projection.project(part);
            if (!std::isfinite(amp)) {
                r.gate = Gate::ill_conditioned;
                r.quality_flags |= quality_bits::ill_conditioned;
                return r;
            }
            w.amps[r.blocks++] = amp;
            first = last;
        }
        if (r.blocks < 3) {
            r.gate = Gate::too_short;
            r.quality_flags |= quality_bits::too_short;
            return r;
        }
        r.fit_uT = quantile(w.amps.data(), r.blocks, 0.5);
        r.gate = Gate::ok;
        r.presence_mask |= presence::fit_50hz;
    }
    return r;
}

inline std::array<double, abi_v2_slots> encode_v2(const ResultV2& r) {
    return {
        static_cast<double>(abi_v2_version),
        static_cast<double>(static_cast<int>(r.status)),
        static_cast<double>(r.presence_mask),
        static_cast<double>(static_cast<int>(r.gate)),
        static_cast<double>(r.count),
        static_cast<double>(r.span_ns),
        r.rate_hz,
        r.total_uT,
        r.total_q10_uT,
        r.total_q90_uT,
        r.total_mad_uT,
        r.axis_med_x_uT,
        r.axis_med_y_uT,
        r.axis_med_z_uT,
        r.jitter_p99,
        r.max_gap_ratio,
        r.repeat_fraction,
        static_cast<double>(r.blocks),
        static_cast<double>(r.plans_built),
        (r.presence_mask & presence::fit_50hz) ? r.fit_uT : std::numeric_limits<double>::quiet_NaN(),
        static_cast<double>(r.unreliable_count),
        static_cast<double>(r.unknown_accuracy_count),
        static_cast<double>(r.min_accuracy),
        static_cast<double>(r.max_accuracy)
    };
}

} // namespace fieldlab
