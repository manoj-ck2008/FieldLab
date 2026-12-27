#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <cstring>
#include <span>
#include <vector>

namespace fieldlab {
// One scalar channel per model. Coordinate (column,row) in equal grid steps.
// Missing positions are absent from the input. A measured value always wins.
struct Point { int x,y; double value; };
enum class Kind { unavailable, observed, estimated };
struct Estimate { Kind kind=Kind::unavailable; double mean=0, model_sd=0; };
struct Params { double length=1.5, noise_ratio=0.1, signal_sd=1; int radius=2; };
class Map {
    static constexpr std::size_t max_points=81;
    using Vec=std::array<double,max_points>;
    std::array<Vec,max_points> l_{};
    std::array<Point,max_points> pts_{};
    Vec alpha_{}, one_{};
    std::size_t n_=0;
    Params p_{};
    double mean_=0, norm_=0;
    bool valid_=false;
    static bool in(int x,int y){return x>=0&&x<=8&&y>=0&&y<=8;}
    double kernel(int x,int y,Point v) const {
        const double dx=x-v.x,dy=y-v.y;
        const double d=std::sqrt(3.0*(dx*dx+dy*dy))/p_.length;
        return (1+d)*std::exp(-d);
    }
    void forward(Vec& v) const {
        for(std::size_t i=0;i<n_;++i){
            double a=v[i];
            for(std::size_t j=0;j<i;++j)a-=l_[i][j]*v[j];
            v[i]=a/l_[i][i];
        }
    }
    void solve(Vec& v) const {
        forward(v);
        for(std::size_t i=n_;i-->0;){
            double a=v[i];
            for(std::size_t j=i+1;j<n_;++j)a-=l_[j][i]*v[j];
            v[i]=a/l_[i][i];
        }
    }
public:
    bool fit(std::span<const Point> points,Params p={}) {
        valid_=false;
        if(points.empty()||points.size()>max_points||!(p.length>=.1&&p.length<=30)||
          !(p.noise_ratio>=1e-5&&p.noise_ratio<=10)||!(p.signal_sd>0&&p.signal_sd<1e8)
          ||p.radius<1||p.radius>8)return false;
        n_=points.size();p_=p; bool used[9][9]{};
        for(std::size_t i=0;i<n_;++i){
            const auto a=points[i];
            if(!in(a.x,a.y)||used[a.x][a.y]||!std::isfinite(a.value)||std::abs(a.value)>1e9)return false;
            used[a.x][a.y]=true;pts_[i]=a;
            for(std::size_t j=0;j<=i;++j){
                double h=kernel(a.x,a.y,pts_[j])+(i==j?p.noise_ratio*p.noise_ratio:0);
                for(std::size_t k=0;k<j;++k)h-=l_[i][k]*l_[j][k];
                if(i==j){if(!(h>1e-13))return false;l_[i][j]=std::sqrt(h);}
                else l_[i][j]=h/l_[j][j];
            }
            one_[i]=1;alpha_[i]=a.value;
        }
        solve(alpha_);solve(one_);
        norm_=0; double sum=0;
        for(std::size_t i=0;i<n_;++i){norm_+=one_[i];sum+=alpha_[i];}
        if(!(norm_>1e-12))return false;
        mean_=sum/norm_;
        for(std::size_t i=0;i<n_;++i)alpha_[i]-=mean_*one_[i];
        valid_=std::isfinite(mean_);return valid_;
    }
    Estimate predict(int x,int y) const {
        if(!valid_||!in(x,y))return {};
        bool left=false,right=false,above=false,below=false;
        for(std::size_t i=0;i<n_;++i){
            int dx=pts_[i].x-x,dy=pts_[i].y-y;
            if(!dx&&!dy)return {Kind::observed,pts_[i].value,0};
            if(!dy&&std::abs(dx)<=p_.radius){left|=dx<0;right|=dx>0;}
            if(!dx&&std::abs(dy)<=p_.radius){above|=dy<0;below|=dy>0;}
        }
        // Deliberately conservative support. No guessing along walls or across large gaps.
        if(!(left&&right&&above&&below))return {};
        Vec k{};double pred=mean_,w=1;
        for(std::size_t i=0;i<n_;++i){
            k[i]=kernel(x,y,pts_[i]);pred+=alpha_[i]*k[i];w-=one_[i]*k[i];
        }
        forward(k);
        double var=1+w*w/norm_;
        for(std::size_t i=0;i<n_;++i)var-=k[i]*k[i];
        if(var< -1e-9 || !std::isfinite(pred) || !std::isfinite(var))return {};
        return {Kind::estimated,pred,p_.signal_sd*std::sqrt(std::max(0.,var))};
    }
};
} // namespace fieldlab

namespace fieldlab {

// Partition- and wall-aware ordinary kriging for P09.
// Preserves the v1 Map class above unchanged.
struct ZonePoint {
    int x = 0;
    int y = 0;
    int zone = 0;
    double value = 0.0;
};

struct CellRef {
    int x = -1;
    int y = -1;
};

struct ZoneEstimate {
    Kind kind = Kind::unavailable;
    double mean = 0.0;
    double model_sd = 0.0;          // latent conditional SD (relative diagnostic until calibrated)
    double obs_sd = 0.0;            // future noisy observation SD (includes nugget variance)
    const char* reason = "unfitted";
    int partition_id = -1;
    std::array<CellRef, 4> neighbors{}; // left, right, above, below
    std::size_t support_count = 0;
};

class ZoneMap {
    static constexpr std::size_t max_points = 81;
    static constexpr int dim = 9;
    using Vec = std::array<double, max_points>;

    struct Partition {
        int zone = 0;
        std::vector<ZonePoint> pts;
        std::vector<std::vector<double>> l;
        std::vector<double> alpha;
        std::vector<double> one;
        double mean = 0.0;
        double norm = 0.0;
    };

    std::array<std::array<int, dim>, dim> cell_zone_{};
    std::array<std::array<bool, dim>, dim> cell_inaccessible_{};
    std::array<std::array<bool, dim>, dim> h_wall_{}; // wall between (x, y) and (x, y+1)
    std::array<std::array<bool, dim>, dim> v_wall_{}; // wall between (x, y) and (x+1, y)
    std::array<std::array<int, dim>, dim> cell_part_{};
    std::array<std::array<int, dim>, dim> obs_index_{};
    std::vector<ZonePoint> obs_pts_{};
    std::vector<Partition> parts_{};
    Params p_{};
    std::size_t factor_builds_ = 0;
    bool valid_ = false;
    std::uint64_t geometry_key_ = 0;
    std::uint64_t epoch_ = 0;

    static bool in(int x, int y) { return x >= 0 && x < dim && y >= 0 && y < dim; }

    double kernel(int x, int y, const ZonePoint& v) const {
        const double dx = static_cast<double>(x - v.x);
        const double dy = static_cast<double>(y - v.y);
        const double d = std::sqrt(3.0 * (dx * dx + dy * dy)) / p_.length;
        return (1.0 + d) * std::exp(-d);
    }

    static void forward_dyn(const std::vector<std::vector<double>>& l, std::vector<double>& v) {
        const auto n = v.size();
        for (std::size_t i = 0; i < n; ++i) {
            double a = v[i];
            for (std::size_t j = 0; j < i; ++j) a -= l[i][j] * v[j];
            v[i] = a / l[i][i];
        }
    }

    static void solve_dyn(const std::vector<std::vector<double>>& l, std::vector<double>& v) {
        forward_dyn(l, v);
        for (std::size_t i = v.size(); i-- > 0;) {
            double a = v[i];
            for (std::size_t j = i + 1; j < v.size(); ++j) a -= l[j][i] * v[j];
            v[i] = a / l[i][i];
        }
    }

    bool step_open(int x1, int y1, int x2, int y2) const {
        if (!in(x1, y1) || !in(x2, y2)) return false;
        if (cell_inaccessible_[x1][y1] || cell_inaccessible_[x2][y2]) return false;
        if (cell_zone_[x1][y1] != cell_zone_[x2][y2]) return false;
        if (x2 == x1 + 1 && y2 == y1) return !v_wall_[x1][y1];
        if (x2 == x1 - 1 && y2 == y1) return !v_wall_[x2][y2];
        if (y2 == y1 + 1 && x2 == x1) return !h_wall_[x1][y1];
        if (y2 == y1 - 1 && x2 == x1) return !h_wall_[x2][y2];
        return false;
    }

    bool ray_clear(int x, int y, int dx, int dy, int steps) const {
        int cx = x, cy = y;
        for (int s = 0; s < steps; ++s) {
            const int nx = cx + dx;
            const int ny = cy + dy;
            if (!step_open(cx, cy, nx, ny)) return false;
            cx = nx;
            cy = ny;
        }
        return true;
    }

    std::uint64_t compute_geom_key(std::span<const ZonePoint> points, const Params& p) const {
        std::uint64_t h = 1469598103934665603ULL;
        auto mix = [&](std::uint64_t v) { h ^= v; h *= 1099511628211ULL; };
        mix(epoch_);
        mix(static_cast<std::uint64_t>(points.size()));
        for (const auto& pt : points) {
            mix(static_cast<std::uint64_t>(pt.x + 16));
            mix(static_cast<std::uint64_t>(pt.y + 16));
            mix(static_cast<std::uint64_t>(pt.zone + 1024));
        }
        for (int x = 0; x < dim; ++x) {
            for (int y = 0; y < dim; ++y) {
                mix(static_cast<std::uint64_t>(cell_zone_[x][y] + 1024));
                mix(cell_inaccessible_[x][y] ? 1ULL : 0ULL);
                mix(h_wall_[x][y] ? 1ULL : 0ULL);
                mix(v_wall_[x][y] ? 1ULL : 0ULL);
            }
        }
        auto mix_d = [&](double d) {
            std::uint64_t bits = 0;
            std::memcpy(&bits, &d, sizeof(bits));
            mix(bits);
        };
        mix_d(p.length);
        mix_d(p.noise_ratio);
        mix_d(p.signal_sd);
        mix(static_cast<std::uint64_t>(p.radius));
        return h;
    }

public:
    ZoneMap() { reset_geometry(); }

    void reset_geometry() {
        cell_zone_ = {};
        cell_inaccessible_ = {};
        h_wall_ = {};
        v_wall_ = {};
        for (auto& r : cell_part_) r.fill(-1);
        for (auto& r : obs_index_) r.fill(-1);
        obs_pts_.clear();
        parts_.clear();
        valid_ = false;
        geometry_key_ = 0;
    }

    void set_epoch(std::uint64_t epoch) {
        if (epoch != epoch_) {
            epoch_ = epoch;
            valid_ = false;
        }
    }

    void set_zone(int x, int y, int zone) {
        if (in(x, y)) {
            cell_zone_[x][y] = zone;
            valid_ = false;
        }
    }

    void set_inaccessible(int x, int y, bool blocked) {
        if (in(x, y)) {
            cell_inaccessible_[x][y] = blocked;
            valid_ = false;
        }
    }

    bool add_wall(int x1, int y1, int x2, int y2) {
        if (!in(x1, y1) || !in(x2, y2)) return false;
        if (x2 == x1 + 1 && y2 == y1) { v_wall_[x1][y1] = true; valid_ = false; return true; }
        if (x2 == x1 - 1 && y2 == y1) { v_wall_[x2][y2] = true; valid_ = false; return true; }
        if (y2 == y1 + 1 && x2 == x1) { h_wall_[x1][y1] = true; valid_ = false; return true; }
        if (y2 == y1 - 1 && x2 == x1) { h_wall_[x2][y2] = true; valid_ = false; return true; }
        return false;
    }

    std::size_t factor_builds() const { return factor_builds_; }

    bool fit(std::span<const ZonePoint> points, Params p = {}) {
        if (points.empty() || points.size() > max_points ||
            !(p.length >= 0.1 && p.length <= 30.0) ||
            !(p.noise_ratio >= 1e-5 && p.noise_ratio <= 10.0) ||
            !(p.signal_sd > 0.0 && p.signal_sd < 1e8) ||
            p.radius < 1 || p.radius > 8) {
            valid_ = false;
            return false;
        }

        bool used[dim][dim]{};
        for (const auto& pt : points) {
            if (!in(pt.x, pt.y) || used[pt.x][pt.y] ||
                !std::isfinite(pt.value) || std::abs(pt.value) > 1e9) {
                valid_ = false;
                return false;
            }
            if (cell_inaccessible_[pt.x][pt.y]) {
                valid_ = false;
                return false;
            }
            if (cell_zone_[pt.x][pt.y] != pt.zone) {
                valid_ = false;
                return false;
            }
            used[pt.x][pt.y] = true;
        }

        const std::uint64_t key = compute_geom_key(points, p);
        const bool can_reuse = valid_ && key == geometry_key_ && obs_pts_.size() == points.size();
        if (can_reuse) {
            // Recompute value-dependent coefficients only (no Cholesky refactorization).
            for (std::size_t i = 0; i < points.size(); ++i) obs_pts_[i] = points[i];
            for (auto& part : parts_) {
                for (auto& pt : part.pts) {
                    const int oi = obs_index_[pt.x][pt.y];
                    pt.value = obs_pts_[static_cast<std::size_t>(oi)].value;
                }
                const auto m = part.pts.size();
                part.alpha.assign(m, 0.0);
                for (std::size_t i = 0; i < m; ++i) part.alpha[i] = part.pts[i].value;
                solve_dyn(part.l, part.alpha);
                double sum = 0.0;
                for (double a : part.alpha) sum += a;
                part.mean = sum / part.norm;
                for (std::size_t i = 0; i < m; ++i) part.alpha[i] -= part.mean * part.one[i];
                if (!std::isfinite(part.mean)) {
                    valid_ = false;
                    return false;
                }
            }
            return true;
        }

        valid_ = false;
        p_ = p;
        obs_pts_.assign(points.begin(), points.end());
        for (auto& r : obs_index_) r.fill(-1);
        for (std::size_t i = 0; i < obs_pts_.size(); ++i) {
            obs_index_[obs_pts_[i].x][obs_pts_[i].y] = static_cast<int>(i);
        }

        // Partition grid cells by unobstructed orthogonal connectivity within same zone.
        for (auto& r : cell_part_) r.fill(-1);
        parts_.clear();
        int next_part = 0;
        const int dirs[4][2] = {{1, 0}, {-1, 0}, {0, 1}, {0, -1}};
        for (int y = 0; y < dim; ++y) {
            for (int x = 0; x < dim; ++x) {
                if (cell_inaccessible_[x][y] || cell_part_[x][y] != -1) continue;
                Partition part;
                part.zone = cell_zone_[x][y];
                std::vector<std::pair<int, int>> q;
                q.emplace_back(x, y);
                cell_part_[x][y] = next_part;
                for (std::size_t head = 0; head < q.size(); ++head) {
                    auto [cx, cy] = q[head];
                    const int oi = obs_index_[cx][cy];
                    if (oi >= 0) part.pts.push_back(obs_pts_[static_cast<std::size_t>(oi)]);
                    for (const auto& d : dirs) {
                        const int nx = cx + d[0], ny = cy + d[1];
                        if (in(nx, ny) && cell_part_[nx][ny] == -1 && step_open(cx, cy, nx, ny)) {
                            cell_part_[nx][ny] = next_part;
                            q.emplace_back(nx, ny);
                        }
                    }
                }
                const auto m = part.pts.size();
                if (m > 0) {
                    part.l.assign(m, std::vector<double>(m, 0.0));
                    part.one.assign(m, 1.0);
                    part.alpha.assign(m, 0.0);
                    for (std::size_t i = 0; i < m; ++i) {
                        part.alpha[i] = part.pts[i].value;
                        for (std::size_t j = 0; j <= i; ++j) {
                            double h = kernel(part.pts[i].x, part.pts[i].y, part.pts[j]) +
                                       (i == j ? p_.noise_ratio * p_.noise_ratio : 0.0);
                            for (std::size_t k = 0; k < j; ++k) h -= part.l[i][k] * part.l[j][k];
                            if (i == j) {
                                if (!(h > 1e-13)) return false;
                                part.l[i][j] = std::sqrt(h);
                            } else {
                                part.l[i][j] = h / part.l[j][j];
                            }
                        }
                    }
                    solve_dyn(part.l, part.alpha);
                    solve_dyn(part.l, part.one);
                    part.norm = 0.0;
                    double sum = 0.0;
                    for (std::size_t i = 0; i < m; ++i) {
                        part.norm += part.one[i];
                        sum += part.alpha[i];
                    }
                    if (!(part.norm > 1e-12)) return false;
                    part.mean = sum / part.norm;
                    for (std::size_t i = 0; i < m; ++i) part.alpha[i] -= part.mean * part.one[i];
                    if (!std::isfinite(part.mean)) return false;
                }
                parts_.push_back(std::move(part));
                next_part++;
            }
        }
        factor_builds_++;
        geometry_key_ = key;
        valid_ = true;
        return true;
    }

    ZoneEstimate predict(int x, int y) const {
        ZoneEstimate res;
        if (!valid_) { res.reason = "unfitted"; return res; }
        if (!in(x, y)) { res.reason = "out_of_bounds"; return res; }
        if (cell_inaccessible_[x][y]) { res.reason = "inaccessible"; return res; }
        const int oi = obs_index_[x][y];
        if (oi >= 0) {
            res.kind = Kind::observed;
            res.mean = obs_pts_[static_cast<std::size_t>(oi)].value;
            res.model_sd = 0.0;
            res.obs_sd = 0.0;
            res.reason = "observed";
            res.partition_id = cell_part_[x][y];
            res.support_count = 1;
            return res;
        }
        const int pid = cell_part_[x][y];
        if (pid < 0 || static_cast<std::size_t>(pid) >= parts_.size() || parts_[static_cast<std::size_t>(pid)].pts.empty()) {
            res.reason = "no_partition_support";
            return res;
        }
        const int dirs[4][2] = {{-1, 0}, {1, 0}, {0, -1}, {0, 1}}; // left, right, above, below
        for (int d = 0; d < 4; ++d) {
            bool found = false;
            for (int step = 1; step <= p_.radius; ++step) {
                const int nx = x + dirs[d][0] * step;
                const int ny = y + dirs[d][1] * step;
                if (!in(nx, ny)) break;
                if (!ray_clear(x, y, dirs[d][0], dirs[d][1], step)) break;
                if (obs_index_[nx][ny] >= 0 && cell_part_[nx][ny] == pid) {
                    res.neighbors[static_cast<std::size_t>(d)] = {nx, ny};
                    found = true;
                    break;
                }
            }
            if (!found) {
                res.reason = "insufficient_directional_support";
                res.partition_id = pid;
                return res;
            }
        }
        const auto& part = parts_[static_cast<std::size_t>(pid)];
        const auto m = part.pts.size();
        std::vector<double> k(m, 0.0);
        double pred = part.mean;
        double w = 1.0;
        for (std::size_t i = 0; i < m; ++i) {
            k[i] = kernel(x, y, part.pts[i]);
            pred += part.alpha[i] * k[i];
            w -= part.one[i] * k[i];
        }
        forward_dyn(part.l, k);
        double var = 1.0 + (w * w) / part.norm;
        for (std::size_t i = 0; i < m; ++i) var -= k[i] * k[i];
        if (var < -1e-9 || !std::isfinite(pred) || !std::isfinite(var)) {
            res.reason = "unstable_variance";
            return res;
        }
        const double clamped_var = std::max(0.0, var);
        res.kind = Kind::estimated;
        res.mean = pred;
        res.model_sd = p_.signal_sd * std::sqrt(clamped_var);
        res.obs_sd = p_.signal_sd * std::sqrt(clamped_var + p_.noise_ratio * p_.noise_ratio);
        res.reason = "ok_experimental";
        res.partition_id = pid;
        res.support_count = m;
        return res;
    }
};

} // namespace fieldlab
