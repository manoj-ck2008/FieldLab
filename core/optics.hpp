#pragma once
#include <algorithm>
#include <array>
#include <cmath>
#include <cstddef>
#include <cstdint>
#include <limits>
#include <span>
#include <vector>

namespace fieldlab::optics {

constexpr int grid_n = 15;
constexpr int total_patches = grid_n * grid_n;         // 225
constexpr int border_ring_width = 2;                   // outer two rings
constexpr int border_patch_count = 104;                // 225 - 11*11
constexpr int central_patch_count = 121;               // 11*11
constexpr int min_matched_central = 75;
constexpr int min_border_inliers = 52;                 // half of 104

struct YPlaneView {
    const std::uint8_t* data = nullptr;
    std::size_t size = 0;
    int width = 0;
    int height = 0;
    int row_stride = 0;
    int pixel_stride = 1;
    int crop_x = 0;
    int crop_y = 0;
    int crop_w = 0;
    int crop_h = 0;
    int rotation_deg = 0; // 0, 90, 180, 270 clockwise
    bool full_range = true;
};

struct GrayCrop {
    int width = 0;
    int height = 0;
    std::vector<float> luma; // row-major [0, 255]
};

struct OpticsParams {
    int search_radius = 3;
    double min_ncc = 0.83;
    double min_texture_std = 2.0;
    double max_clipped_frac = 0.15;
    double min_peak_margin = 0.015;
    double min_grad_det = 1e-2;
    double max_grad_cond = 200.0;
    double max_subpixel_step = 1.0;
    double max_subpixel_rms = 25.0;
    double affine_inlier_px = 0.5;
    double max_edge_p90_px = 0.75;
    int irls_iters = 8;
};

enum class PatchStatus : std::uint8_t {
    valid = 0,
    out_of_bounds = 1,
    low_texture = 2,
    clipped = 3,
    low_ncc = 4,
    boundary_peak = 5,
    ambiguous_peak = 6,
    ill_conditioned_grad = 7,
    subpixel_out_of_range = 8,
    high_residual = 9
};

struct PatchResult {
    PatchStatus status = PatchStatus::out_of_bounds;
    double ncc = 0.0;
    double dx = 0.0;     // raw displacement in crop pixels
    double dy = 0.0;
    double res_x = 0.0;  // residual after subtracting shared affine motion
    double res_y = 0.0;
    double center_x = 0.0;
    double center_y = 0.0;
    bool is_border = false;
    bool affine_inlier = false;
};

enum class ComparisonStatus : int {
    ok = 0,
    invalid_input = 1,
    geometry_mismatch = 2,
    insufficient_border_inliers = 3,
    missing_border_side = 4,
    ill_conditioned_affine = 5,
    disturbed_border = 6,
    insufficient_central_patches = 7
};

constexpr const char* status_name(ComparisonStatus s) {
    switch (s) {
        case ComparisonStatus::ok: return "ok";
        case ComparisonStatus::invalid_input: return "invalid_input";
        case ComparisonStatus::geometry_mismatch: return "geometry_mismatch";
        case ComparisonStatus::insufficient_border_inliers: return "insufficient_border_inliers";
        case ComparisonStatus::missing_border_side: return "missing_border_side";
        case ComparisonStatus::ill_conditioned_affine: return "ill_conditioned_affine";
        case ComparisonStatus::disturbed_border: return "disturbed_border";
        default: return "insufficient_central_patches";
    }
}

struct FrameMatchResult {
    ComparisonStatus status = ComparisonStatus::invalid_input;
    std::array<PatchResult, total_patches> patches{};
    std::array<double, 6> affine{}; // [a0, a1, a2, b0, b1, b2]
    int border_inliers = 0;
    std::array<bool, 4> border_sides_ok{}; // top, bottom, left, right
    double edge_p90_px = 0.0;
    int valid_central_count = 0;
    double rejected_fraction = 1.0;
};

struct LumaStats {
    bool valid = false;
    double mean_luma = 0.0;
    double row_diff_var = 0.0;
    double col_diff_var = 0.0;
    double clipped_low_frac = 0.0;
    double clipped_high_frac = 0.0;
};

struct PairedOpticsResult {
    ComparisonStatus status = ComparisonStatus::invalid_input;
    FrameMatchResult quiet;
    FrameMatchResult test;
    int matched_central_count = 0;
    double quiet_p90_px = 0.0;
    double test_p90_px = 0.0;
    double delta_p90_px = 0.0; // test - quiet
    double central_rejected_fraction = 1.0;
    std::array<bool, total_patches> paired_valid{};
    LumaStats ref_luma;
    LumaStats quiet_luma;
    LumaStats test_luma;
};

inline bool is_border_patch(int gx, int gy) {
    return gx < border_ring_width || gx >= grid_n - border_ring_width ||
           gy < border_ring_width || gy >= grid_n - border_ring_width;
}

inline double quantile_vec(std::vector<double>& v, double p) {
    if (v.empty()) return 0.0;
    const double pos = p * static_cast<double>(v.size() - 1);
    const auto j = static_cast<std::size_t>(pos);
    std::nth_element(v.begin(), v.begin() + static_cast<std::ptrdiff_t>(j), v.end());
    const double lo = v[j];
    if (j + 1 == v.size() || pos == static_cast<double>(j)) return lo;
    const double hi = *std::min_element(v.begin() + static_cast<std::ptrdiff_t>(j + 1), v.end());
    return lo + (hi - lo) * (pos - static_cast<double>(j));
}

inline bool extract_y_crop(const YPlaneView& view, GrayCrop& out) {
    out = {};
    if (!view.data || view.width <= 0 || view.height <= 0 || view.row_stride <= 0 || view.pixel_stride <= 0) {
        return false;
    }
    if (view.crop_w <= 0 || view.crop_h <= 0 || view.crop_x < 0 || view.crop_y < 0) {
        return false;
    }
    if (static_cast<std::int64_t>(view.crop_x) + static_cast<std::int64_t>(view.crop_w) > static_cast<std::int64_t>(view.width) ||
        static_cast<std::int64_t>(view.crop_y) + static_cast<std::int64_t>(view.crop_h) > static_cast<std::int64_t>(view.height)) {
        return false;
    }
    if (view.rotation_deg != 0 && view.rotation_deg != 90 && view.rotation_deg != 180 && view.rotation_deg != 270) {
        return false;
    }
    // Overflow-safe bounds check for last accessed byte.
    const std::uint64_t last_row = static_cast<std::uint64_t>(view.crop_y + view.crop_h - 1);
    const std::uint64_t last_col = static_cast<std::uint64_t>(view.crop_x + view.crop_w - 1);
    const std::uint64_t max_idx = last_row * static_cast<std::uint64_t>(view.row_stride) +
                                  last_col * static_cast<std::uint64_t>(view.pixel_stride);
    if (max_idx >= static_cast<std::uint64_t>(view.size)) return false;

    const bool swap = (view.rotation_deg == 90 || view.rotation_deg == 270);
    out.width = swap ? view.crop_h : view.crop_w;
    out.height = swap ? view.crop_w : view.crop_h;
    out.luma.resize(static_cast<std::size_t>(out.width) * static_cast<std::size_t>(out.height));

    for (int sy = 0; sy < view.crop_h; ++sy) {
        const std::size_t row_off = static_cast<std::size_t>(view.crop_y + sy) * static_cast<std::size_t>(view.row_stride);
        for (int sx = 0; sx < view.crop_w; ++sx) {
            const std::size_t idx = row_off + static_cast<std::size_t>(view.crop_x + sx) * static_cast<std::size_t>(view.pixel_stride);
            double val = static_cast<double>(view.data[idx]);
            if (!view.full_range) {
                val = std::clamp((val - 16.0) * (255.0 / 219.0), 0.0, 255.0);
            }
            int dx = sx, dy = sy;
            if (view.rotation_deg == 90) {
                dx = view.crop_h - 1 - sy;
                dy = sx;
            } else if (view.rotation_deg == 180) {
                dx = view.crop_w - 1 - sx;
                dy = view.crop_h - 1 - sy;
            } else if (view.rotation_deg == 270) {
                dx = sy;
                dy = view.crop_w - 1 - sx;
            }
            out.luma[static_cast<std::size_t>(dy) * static_cast<std::size_t>(out.width) + static_cast<std::size_t>(dx)] =
                static_cast<float>(val);
        }
    }
    return true;
}

inline LumaStats compute_luma_stats(const GrayCrop& crop) {
    LumaStats st;
    const std::size_t n = static_cast<std::size_t>(crop.width) * static_cast<std::size_t>(crop.height);
    if (crop.width < 2 || crop.height < 2 || crop.luma.size() != n) return st;

    double sum = 0.0;
    std::size_t low = 0, high = 0;
    for (float px : crop.luma) {
        if (!std::isfinite(px)) return st;
        sum += px;
        if (px <= 1.0f) ++low;
        if (px >= 254.0f) ++high;
    }
    st.mean_luma = sum / static_cast<double>(n);
    st.clipped_low_frac = static_cast<double>(low) / static_cast<double>(n);
    st.clipped_high_frac = static_cast<double>(high) / static_cast<double>(n);

    // Row mean differences (captures horizontal stripe variation without claiming frequency).
    std::vector<double> rmeans(static_cast<std::size_t>(crop.height), 0.0);
    for (int y = 0; y < crop.height; ++y) {
        double rs = 0.0;
        const std::size_t off = static_cast<std::size_t>(y) * static_cast<std::size_t>(crop.width);
        for (int x = 0; x < crop.width; ++x) rs += crop.luma[off + static_cast<std::size_t>(x)];
        rmeans[static_cast<std::size_t>(y)] = rs / static_cast<double>(crop.width);
    }
    double rdm = 0.0;
    for (int y = 1; y < crop.height; ++y) rdm += (rmeans[static_cast<std::size_t>(y)] - rmeans[static_cast<std::size_t>(y - 1)]);
    rdm /= static_cast<double>(crop.height - 1);
    double rdv = 0.0;
    for (int y = 1; y < crop.height; ++y) {
        const double d = (rmeans[static_cast<std::size_t>(y)] - rmeans[static_cast<std::size_t>(y - 1)]) - rdm;
        rdv += d * d;
    }
    st.row_diff_var = rdv / static_cast<double>(crop.height - 1);

    // Column mean differences.
    std::vector<double> cmeans(static_cast<std::size_t>(crop.width), 0.0);
    for (int x = 0; x < crop.width; ++x) {
        double cs = 0.0;
        for (int y = 0; y < crop.height; ++y) {
            cs += crop.luma[static_cast<std::size_t>(y) * static_cast<std::size_t>(crop.width) + static_cast<std::size_t>(x)];
        }
        cmeans[static_cast<std::size_t>(x)] = cs / static_cast<double>(crop.height);
    }
    double cdm = 0.0;
    for (int x = 1; x < crop.width; ++x) cdm += (cmeans[static_cast<std::size_t>(x)] - cmeans[static_cast<std::size_t>(x - 1)]);
    cdm /= static_cast<double>(crop.width - 1);
    double cdv = 0.0;
    for (int x = 1; x < crop.width; ++x) {
        const double d = (cmeans[static_cast<std::size_t>(x)] - cmeans[static_cast<std::size_t>(x - 1)]) - cdm;
        cdv += d * d;
    }
    st.col_diff_var = cdv / static_cast<double>(crop.width - 1);
    st.valid = true;
    return st;
}

inline double sample_bilinear(const GrayCrop& img, double x, double y) {
    const int x0 = static_cast<int>(std::floor(x));
    const int y0 = static_cast<int>(std::floor(y));
    const double fx = x - x0;
    const double fy = y - y0;
    const int w = img.width;
    const auto at = [&](int px, int py) -> double {
        return img.luma[static_cast<std::size_t>(py) * static_cast<std::size_t>(w) + static_cast<std::size_t>(px)];
    };
    const double v00 = at(x0, y0);
    const double v10 = at(x0 + 1, y0);
    const double v01 = at(x0, y0 + 1);
    const double v11 = at(x0 + 1, y0 + 1);
    return (v00 * (1.0 - fx) + v10 * fx) * (1.0 - fy) + (v01 * (1.0 - fx) + v11 * fx) * fy;
}

inline bool solve3x3(const std::array<std::array<double, 3>, 3>& a,
                     const std::array<double, 3>& b,
                     std::array<double, 3>& x) {
    double m[3][4];
    for (int r = 0; r < 3; ++r) {
        for (int c = 0; c < 3; ++c) m[r][c] = a[r][c];
        m[r][3] = b[r];
    }
    for (int col = 0; col < 3; ++col) {
        int piv = col;
        double best = std::abs(m[col][col]);
        for (int r = col + 1; r < 3; ++r) {
            if (std::abs(m[r][col]) > best) {
                best = std::abs(m[r][col]);
                piv = r;
            }
        }
        if (!(best > 1e-12)) return false;
        if (piv != col) {
            for (int c = col; c < 4; ++c) std::swap(m[col][c], m[piv][c]);
        }
        const double inv = 1.0 / m[col][col];
        for (int r = col + 1; r < 3; ++r) {
            const double f = m[r][col] * inv;
            for (int c = col; c < 4; ++c) m[r][c] -= f * m[col][c];
        }
    }
    for (int r = 2; r >= 0; --r) {
        double sum = m[r][3];
        for (int c = r + 1; c < 3; ++c) sum -= m[r][c] * x[c];
        x[r] = sum / m[r][r];
        if (!std::isfinite(x[r])) return false;
    }
    return true;
}

inline FrameMatchResult match_frame(const GrayCrop& ref, const GrayCrop& tgt, const OpticsParams& params = {}) {
    FrameMatchResult out;
    const std::size_t expected = static_cast<std::size_t>(ref.width) * static_cast<std::size_t>(ref.height);
    if (ref.width < 60 || ref.height < 60 || ref.luma.size() != expected) {
        out.status = ComparisonStatus::invalid_input;
        return out;
    }
    if (tgt.width != ref.width || tgt.height != ref.height || tgt.luma.size() != expected) {
        out.status = ComparisonStatus::geometry_mismatch;
        return out;
    }
    const int r_search = params.search_radius;
    const int usable_w = ref.width - 2 * (r_search + 2);
    const int usable_h = ref.height - 2 * (r_search + 2);
    if (usable_w < grid_n * 3 || usable_h < grid_n * 3) {
        out.status = ComparisonStatus::invalid_input;
        return out;
    }
    const int patch_w = usable_w / grid_n;
    const int patch_h = usable_h / grid_n;
    const int start_x0 = (ref.width - patch_w * grid_n) / 2;
    const int start_y0 = (ref.height - patch_h * grid_n) / 2;
    const double inv_n = 1.0 / static_cast<double>(patch_w * patch_h);

    for (int gy = 0; gy < grid_n; ++gy) {
        for (int gx = 0; gx < grid_n; ++gx) {
            const int pidx = gy * grid_n + gx;
            PatchResult& pr = out.patches[static_cast<std::size_t>(pidx)];
            pr.is_border = is_border_patch(gx, gy);
            const int px0 = start_x0 + gx * patch_w;
            const int py0 = start_y0 + gy * patch_h;
            pr.center_x = static_cast<double>(px0) + 0.5 * static_cast<double>(patch_w - 1);
            pr.center_y = static_cast<double>(py0) + 0.5 * static_cast<double>(patch_h - 1);

            if (px0 - r_search - 1 < 0 || py0 - r_search - 1 < 0 ||
                px0 + patch_w + r_search + 1 >= ref.width || py0 + patch_h + r_search + 1 >= ref.height) {
                pr.status = PatchStatus::out_of_bounds;
                continue;
            }

            // Reference patch statistics.
            double rmean = 0.0;
            std::size_t clipped = 0;
            for (int y = 0; y < patch_h; ++y) {
                const std::size_t row = static_cast<std::size_t>(py0 + y) * static_cast<std::size_t>(ref.width);
                for (int x = 0; x < patch_w; ++x) {
                    const float v = ref.luma[row + static_cast<std::size_t>(px0 + x)];
                    rmean += v;
                    if (v <= 1.0f || v >= 254.0f) ++clipped;
                }
            }
            if (static_cast<double>(clipped) * inv_n > params.max_clipped_frac) {
                pr.status = PatchStatus::clipped;
                continue;
            }
            rmean *= inv_n;
            double renergy = 0.0;
            for (int y = 0; y < patch_h; ++y) {
                const std::size_t row = static_cast<std::size_t>(py0 + y) * static_cast<std::size_t>(ref.width);
                for (int x = 0; x < patch_w; ++x) {
                    const double d = ref.luma[row + static_cast<std::size_t>(px0 + x)] - rmean;
                    renergy += d * d;
                }
            }
            if (std::sqrt(renergy * inv_n) < params.min_texture_std || !(renergy > 1e-9)) {
                pr.status = PatchStatus::low_texture;
                continue;
            }
            const double rnorm = std::sqrt(renergy);

            // Integer NCC search over [-r_search, +r_search].
            double best_ncc = -2.0;
            int best_dx = 0, best_dy = 0;
            std::vector<double> scores;
            scores.reserve(static_cast<std::size_t>((2 * r_search + 1) * (2 * r_search + 1)));
            std::vector<std::pair<int, int>> offsets;
            offsets.reserve(scores.capacity());

            bool tgt_clipped = false;
            for (int dy = -r_search; dy <= r_search; ++dy) {
                for (int dx = -r_search; dx <= r_search; ++dx) {
                    double tmean = 0.0;
                    std::size_t tclip = 0;
                    for (int y = 0; y < patch_h; ++y) {
                        const std::size_t row = static_cast<std::size_t>(py0 + dy + y) * static_cast<std::size_t>(tgt.width);
                        for (int x = 0; x < patch_w; ++x) {
                            const float v = tgt.luma[row + static_cast<std::size_t>(px0 + dx + x)];
                            tmean += v;
                            if (v <= 1.0f || v >= 254.0f) ++tclip;
                        }
                    }
                    if (dx == 0 && dy == 0 && static_cast<double>(tclip) * inv_n > params.max_clipped_frac) {
                        tgt_clipped = true;
                    }
                    tmean *= inv_n;
                    double tenergy = 0.0, dot = 0.0;
                    for (int y = 0; y < patch_h; ++y) {
                        const std::size_t rrow = static_cast<std::size_t>(py0 + y) * static_cast<std::size_t>(ref.width);
                        const std::size_t trow = static_cast<std::size_t>(py0 + dy + y) * static_cast<std::size_t>(tgt.width);
                        for (int x = 0; x < patch_w; ++x) {
                            const double rv = ref.luma[rrow + static_cast<std::size_t>(px0 + x)] - rmean;
                            const double tv = tgt.luma[trow + static_cast<std::size_t>(px0 + dx + x)] - tmean;
                            tenergy += tv * tv;
                            dot += rv * tv;
                        }
                    }
                    const double score = (tenergy > 1e-9) ? (dot / (rnorm * std::sqrt(tenergy))) : -2.0;
                    scores.push_back(score);
                    offsets.emplace_back(dx, dy);
                    if (score > best_ncc) {
                        best_ncc = score;
                        best_dx = dx;
                        best_dy = dy;
                    }
                }
            }
            pr.ncc = best_ncc;
            if (tgt_clipped) {
                pr.status = PatchStatus::clipped;
                continue;
            }
            if (best_ncc < params.min_ncc) {
                pr.status = PatchStatus::low_ncc;
                continue;
            }
            if (std::abs(best_dx) == r_search || std::abs(best_dy) == r_search) {
                pr.status = PatchStatus::boundary_peak;
                continue;
            }
            // Check ambiguity against non-adjacent offsets (Chebyshev distance >= 2).
            double second_ncc = -2.0;
            for (std::size_t k = 0; k < scores.size(); ++k) {
                const int adx = std::abs(offsets[k].first - best_dx);
                const int ady = std::abs(offsets[k].second - best_dy);
                if (std::max(adx, ady) >= 2 && scores[k] > second_ncc) {
                    second_ncc = scores[k];
                }
            }
            if (second_ncc > -1.0 && (best_ncc - second_ncc) < params.min_peak_margin) {
                pr.status = PatchStatus::ambiguous_peak;
                continue;
            }

            // Two-axis Gauss-Newton subpixel refinement (2 iterations with bilinear interpolation).
            double cur_dx = static_cast<double>(best_dx);
            double cur_dy = static_cast<double>(best_dy);
            bool grad_ok = true;
            double final_rms = 0.0;
            for (int iter = 0; iter < 3; ++iter) {
                double sxx = 0.0, sxy = 0.0, syy = 0.0, sxt = 0.0, syt = 0.0;
                double diff_sq = 0.0;
                for (int y = 0; y < patch_h; ++y) {
                    const std::size_t rrow = static_cast<std::size_t>(py0 + y) * static_cast<std::size_t>(ref.width);
                    for (int x = 0; x < patch_w; ++x) {
                        const double sx = static_cast<double>(px0 + x) + cur_dx;
                        const double sy = static_cast<double>(py0 + y) + cur_dy;
                        if (sx < 1.0 || sy < 1.0 || sx >= tgt.width - 2.0 || sy >= tgt.height - 2.0) {
                            grad_ok = false;
                            break;
                        }
                        const double rval = ref.luma[rrow + static_cast<std::size_t>(px0 + x)];
                        const double tval = sample_bilinear(tgt, sx, sy);
                        const double ix = 0.5 * (sample_bilinear(tgt, sx + 1.0, sy) - sample_bilinear(tgt, sx - 1.0, sy));
                        const double iy = 0.5 * (sample_bilinear(tgt, sx, sy + 1.0) - sample_bilinear(tgt, sx, sy - 1.0));
                        const double it = tval - rval;
                        sxx += ix * ix;
                        sxy += ix * iy;
                        syy += iy * iy;
                        sxt += ix * it;
                        syt += iy * it;
                        diff_sq += it * it;
                    }
                    if (!grad_ok) break;
                }
                if (!grad_ok) break;
                final_rms = std::sqrt(diff_sq * inv_n);
                const double det = sxx * syy - sxy * sxy;
                const double trace = sxx + syy;
                if (!(det > params.min_grad_det) || !(trace > 0.0)) {
                    grad_ok = false;
                    break;
                }
                const double disc = std::sqrt(std::max(0.0, (sxx - syy) * (sxx - syy) + 4.0 * sxy * sxy));
                const double lmax = 0.5 * (trace + disc);
                const double lmin = 0.5 * (trace - disc);
                if (!(lmin > 0.0) || (lmax / lmin) > params.max_grad_cond) {
                    grad_ok = false;
                    break;
                }
                const double ux = -(syy * sxt - sxy * syt) / det;
                const double uy = -(-sxy * sxt + sxx * syt) / det;
                if (!std::isfinite(ux) || !std::isfinite(uy)) {
                    grad_ok = false;
                    break;
                }
                cur_dx += ux;
                cur_dy += uy;
                if (std::abs(ux) < 1e-4 && std::abs(uy) < 1e-4) break;
            }
            if (!grad_ok) {
                pr.status = PatchStatus::ill_conditioned_grad;
                continue;
            }
            if (std::abs(cur_dx - best_dx) > params.max_subpixel_step ||
                std::abs(cur_dy - best_dy) > params.max_subpixel_step) {
                pr.status = PatchStatus::subpixel_out_of_range;
                continue;
            }
            if (final_rms > params.max_subpixel_rms) {
                pr.status = PatchStatus::high_residual;
                continue;
            }
            pr.dx = cur_dx;
            pr.dy = cur_dy;
            pr.status = PatchStatus::valid;
        }
    }

    // Robust shared affine motion fit on outer two patch rings (104 patches).
    struct BorderObs {
        int gx, gy;
        int pidx;
        double nx, ny; // normalized coordinates in [-1, 1] for conditioning
        double dx, dy;
        double w;
    };
    const double cx0 = 0.5 * static_cast<double>(ref.width - 1);
    const double cy0 = 0.5 * static_cast<double>(ref.height - 1);
    const double sx0 = std::max(1.0, cx0);
    const double sy0 = std::max(1.0, cy0);

    std::vector<BorderObs> bobs;
    bobs.reserve(border_patch_count);
    for (int gy = 0; gy < grid_n; ++gy) {
        for (int gx = 0; gx < grid_n; ++gx) {
            const int pidx = gy * grid_n + gx;
            const auto& pr = out.patches[static_cast<std::size_t>(pidx)];
            if (pr.is_border && pr.status == PatchStatus::valid) {
                bobs.push_back({gx, gy, pidx, (pr.center_x - cx0) / sx0, (pr.center_y - cy0) / sy0, pr.dx, pr.dy, 1.0});
            }
        }
    }
    if (static_cast<int>(bobs.size()) < min_border_inliers) {
        out.status = ComparisonStatus::insufficient_border_inliers;
        return out;
    }

    // Initialize weights with component-wise median distance so outliers cannot hijack iter 0.
    std::vector<double> dxs, dys;
    dxs.reserve(bobs.size());
    dys.reserve(bobs.size());
    for (const auto& b : bobs) {
        dxs.push_back(b.dx);
        dys.push_back(b.dy);
    }
    const double med_dx = quantile_vec(dxs, 0.5);
    const double med_dy = quantile_vec(dys, 0.5);
    std::array<double, 3> ax{med_dx, 0.0, 0.0};
    std::array<double, 3> ay{med_dy, 0.0, 0.0};
    for (auto& b : bobs) {
        const double r = std::hypot(b.dx - med_dx, b.dy - med_dy);
        b.w = (r <= 1e-6) ? 1.0 : std::min(1.0, params.affine_inlier_px / r);
    }

    for (int iter = 0; iter < params.irls_iters; ++iter) {
        std::array<std::array<double, 3>, 3> xtx{};
        std::array<double, 3> xty_x{}, xty_y{};
        for (const auto& b : bobs) {
            const double phi[3] = {1.0, b.nx, b.ny};
            for (int r = 0; r < 3; ++r) {
                for (int c = 0; c < 3; ++c) xtx[r][c] += b.w * phi[r] * phi[c];
                xty_x[r] += b.w * phi[r] * b.dx;
                xty_y[r] += b.w * phi[r] * b.dy;
            }
        }
        std::array<double, 3> next_x{}, next_y{};
        if (!solve3x3(xtx, xty_x, next_x) || !solve3x3(xtx, xty_y, next_y)) {
            out.status = ComparisonStatus::ill_conditioned_affine;
            return out;
        }
        ax = next_x;
        ay = next_y;
        for (auto& b : bobs) {
            const double px = ax[0] + ax[1] * b.nx + ax[2] * b.ny;
            const double py = ay[0] + ay[1] * b.nx + ay[2] * b.ny;
            const double r = std::hypot(b.dx - px, b.dy - py);
            // Tukey-style suppression beyond 2 * affine_inlier_px for robust outlier rejection.
            b.w = (r <= params.affine_inlier_px) ? 1.0 : (params.affine_inlier_px / (r * r / params.affine_inlier_px));
        }
    }

    out.affine = {ax[0], ax[1], ax[2], ay[0], ay[1], ay[2]};
    std::vector<double> edge_res;
    for (const auto& b : bobs) {
        const double px = ax[0] + ax[1] * b.nx + ax[2] * b.ny;
        const double py = ay[0] + ay[1] * b.nx + ay[2] * b.ny;
        const double r = std::hypot(b.dx - px, b.dy - py);
        if (r <= params.affine_inlier_px) {
            out.patches[static_cast<std::size_t>(b.pidx)].affine_inlier = true;
            out.border_inliers++;
            edge_res.push_back(r);
            if (b.gy < border_ring_width) out.border_sides_ok[0] = true;
            if (b.gy >= grid_n - border_ring_width) out.border_sides_ok[1] = true;
            if (b.gx < border_ring_width) out.border_sides_ok[2] = true;
            if (b.gx >= grid_n - border_ring_width) out.border_sides_ok[3] = true;
        }
    }

    if (out.border_inliers < min_border_inliers) {
        out.status = ComparisonStatus::insufficient_border_inliers;
        return out;
    }
    if (!out.border_sides_ok[0] || !out.border_sides_ok[1] || !out.border_sides_ok[2] || !out.border_sides_ok[3]) {
        out.status = ComparisonStatus::missing_border_side;
        return out;
    }
    out.edge_p90_px = quantile_vec(edge_res, 0.9);
    if (out.edge_p90_px > params.max_edge_p90_px) {
        out.status = ComparisonStatus::disturbed_border;
        return out;
    }

    // Subtract affine prediction from every valid patch.
    int central_valid = 0;
    for (auto& pr : out.patches) {
        if (pr.status == PatchStatus::valid) {
            const double nx = (pr.center_x - cx0) / sx0;
            const double ny = (pr.center_y - cy0) / sy0;
            const double px = ax[0] + ax[1] * nx + ax[2] * ny;
            const double py = ay[0] + ay[1] * nx + ay[2] * ny;
            pr.res_x = pr.dx - px;
            pr.res_y = pr.dy - py;
            if (!pr.is_border) central_valid++;
        }
    }
    out.valid_central_count = central_valid;
    out.rejected_fraction = 1.0 - (static_cast<double>(central_valid) / static_cast<double>(central_patch_count));
    if (central_valid < min_matched_central) {
        out.status = ComparisonStatus::insufficient_central_patches;
        return out;
    }
    out.status = ComparisonStatus::ok;
    return out;
}

inline PairedOpticsResult compare_pair(const GrayCrop& ref, const GrayCrop& quiet, const GrayCrop& test,
                                       const OpticsParams& params = {}) {
    PairedOpticsResult res;
    res.ref_luma = compute_luma_stats(ref);
    res.quiet_luma = compute_luma_stats(quiet);
    res.test_luma = compute_luma_stats(test);
    res.quiet = match_frame(ref, quiet, params);
    if (res.quiet.status != ComparisonStatus::ok) {
        res.status = res.quiet.status;
        return res;
    }
    res.test = match_frame(ref, test, params);
    if (res.test.status != ComparisonStatus::ok) {
        res.status = res.test.status;
        return res;
    }

    std::vector<double> q_lens, t_lens;
    q_lens.reserve(central_patch_count);
    t_lens.reserve(central_patch_count);
    for (int i = 0; i < total_patches; ++i) {
        const auto& qp = res.quiet.patches[static_cast<std::size_t>(i)];
        const auto& tp = res.test.patches[static_cast<std::size_t>(i)];
        if (!qp.is_border && qp.status == PatchStatus::valid && tp.status == PatchStatus::valid) {
            res.paired_valid[static_cast<std::size_t>(i)] = true;
            q_lens.push_back(std::hypot(qp.res_x, qp.res_y));
            t_lens.push_back(std::hypot(tp.res_x, tp.res_y));
        }
    }
    res.matched_central_count = static_cast<int>(q_lens.size());
    res.central_rejected_fraction = 1.0 - (static_cast<double>(res.matched_central_count) / static_cast<double>(central_patch_count));
    if (res.matched_central_count < min_matched_central) {
        res.status = ComparisonStatus::insufficient_central_patches;
        return res;
    }
    res.quiet_p90_px = quantile_vec(q_lens, 0.9);
    res.test_p90_px = quantile_vec(t_lens, 0.9);
    res.delta_p90_px = res.test_p90_px - res.quiet_p90_px;
    res.status = ComparisonStatus::ok;
    return res;
}

} // namespace fieldlab::optics
