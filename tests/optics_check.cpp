#include "optics.hpp"
#include <cmath>
#include <cstdlib>
#include <iostream>
#include <vector>

using namespace fieldlab::optics;
#define CHECK(x) do { if (!(x)) { std::cerr << "optics failure at " << __FILE__ << ":" << __LINE__ << " " << #x << "\n"; std::exit(1); } ++seen; } while (false)
int seen = 0;

// Deterministic high-texture synthetic field (no flat regions, non-periodic across search radius).
float tex(double x, double y) {
    const double v = 128.0
        + 28.0 * std::sin(0.57 * x + 0.19 * y)
        + 24.0 * std::cos(0.41 * y - 0.31 * x)
        + 18.0 * std::sin(0.93 * x - 0.77 * y)
        + 15.0 * std::cos(1.13 * x + 0.89 * y);
    return static_cast<float>(std::clamp(v, 5.0, 250.0));
}

GrayCrop make_crop(int w, int h, auto warp_fn) {
    GrayCrop c;
    c.width = w;
    c.height = h;
    c.luma.resize(static_cast<std::size_t>(w) * static_cast<std::size_t>(h));
    for (int y = 0; y < h; ++y) {
        for (int x = 0; x < w; ++x) {
            auto [sx, sy] = warp_fn(static_cast<double>(x), static_cast<double>(y));
            c.luma[static_cast<std::size_t>(y) * static_cast<std::size_t>(w) + static_cast<std::size_t>(x)] = tex(sx, sy);
        }
    }
    return c;
}

int main() {
    const int W = 320, H = 320;
    auto identity = [](double x, double y) { return std::pair<double, double>{x, y}; };
    GrayCrop ref = make_crop(W, H, identity);

    // 1. Identical frames -> zero P90 residual, all 121 central patches valid.
    auto same = compare_pair(ref, ref, ref);
    CHECK(same.status == ComparisonStatus::ok);
    CHECK(same.matched_central_count == central_patch_count);
    CHECK(same.quiet_p90_px < 1e-6);
    CHECK(same.test_p90_px < 1e-6);
    CHECK(std::abs(same.delta_p90_px) < 1e-6);

    // 2. Known subpixel uniform translation: tgt(x,y) = ref(x + 0.35, y - 0.42)
    //    so tgt(x - 0.35, y + 0.42) == ref(x, y), i.e., forward displacement (-0.35, +0.42).
    GrayCrop shifted = make_crop(W, H, [](double x, double y) { return std::pair<double, double>{x + 0.35, y - 0.42}; });
    auto tr = compare_pair(ref, ref, shifted);
    CHECK(tr.status == ComparisonStatus::ok);
    CHECK(std::abs(tr.test.affine[0] - (-0.35)) < 0.05);
    CHECK(std::abs(tr.test.affine[3] - 0.42) < 0.05);
    CHECK(tr.test_p90_px < 0.06);

    // 3. Affine-only small rotation/shift -> border fit absorbs it cleanly.
    GrayCrop aff = make_crop(W, H, [](double x, double y) {
        const double nx = (x - 159.5) / 159.5;
        const double ny = (y - 159.5) / 159.5;
        return std::pair<double, double>{x + 0.4 + 0.5 * ny, y - 0.3 - 0.5 * nx};
    });
    auto afr = compare_pair(ref, ref, aff);
    CHECK(afr.status == ComparisonStatus::ok);
    CHECK(afr.test_p90_px < 0.08);

    // 4. Local Gaussian warp inside central region (borders untouched) -> large delta P90!
    GrayCrop local = make_crop(W, H, [](double x, double y) {
        const double dx = x - 160.0, dy = y - 160.0;
        const double g = std::exp(-(dx * dx + dy * dy) / (2.0 * 35.0 * 35.0));
        return std::pair<double, double>{x + 0.9 * g, y + 0.6 * g};
    });
    auto loc = compare_pair(ref, ref, local);
    CHECK(loc.status == ComparisonStatus::ok);
    CHECK(loc.delta_p90_px > 0.25);

    // 5. Low texture frame rejected.
    GrayCrop flat;
    flat.width = W; flat.height = H;
    flat.luma.assign(static_cast<std::size_t>(W * H), 120.0f);
    CHECK(match_frame(flat, flat).status == ComparisonStatus::insufficient_border_inliers);

    // 6. Clipped frame rejected.
    GrayCrop clipped;
    clipped.width = W; clipped.height = H;
    clipped.luma.assign(static_cast<std::size_t>(W * H), 255.0f);
    CHECK(match_frame(clipped, clipped).status == ComparisonStatus::insufficient_border_inliers);

    // 7. Missing border side (blank out top 2 rows of patches) rejected.
    GrayCrop noTop = ref;
    for (int y = 0; y < 55; ++y)
        for (int x = 0; x < W; ++x)
            noTop.luma[static_cast<std::size_t>(y * W + x)] = 128.0f;
    CHECK(match_frame(ref, noTop).status == ComparisonStatus::missing_border_side);

    // 8. Geometry mismatch rejected.
    GrayCrop small = make_crop(200, 200, identity);
    CHECK(match_frame(ref, small).status == ComparisonStatus::geometry_mismatch);

    // 9. Stride/rotation Y-plane extraction (pixel_stride=2, row_stride padded, 90 deg rotation, limited range).
    const int sw = 10, sh = 8, pstride = 2, rstride = 28;
    std::vector<std::uint8_t> raw(static_cast<std::size_t>(sh * rstride), 0);
    for (int y = 0; y < sh; ++y)
        for (int x = 0; x < sw; ++x)
            raw[static_cast<std::size_t>(y * rstride + x * pstride)] = static_cast<std::uint8_t>(16 + (y * 10 + x));
    YPlaneView yv{raw.data(), raw.size(), sw, sh, rstride, pstride, 2, 1, 4, 3, 90, false};
    GrayCrop ext;
    CHECK(extract_y_crop(yv, ext));
    CHECK(ext.width == 3 && ext.height == 4);
    // Rotation 90 CW: (sx=0,sy=0)->(dx=2,dy=0), value = 16 + (1*10+2)=28 -> limited->full.
    const double expected_v = (28.0 - 16.0) * (255.0 / 219.0);
    CHECK(std::abs(ext.luma[0 * 3 + 2] - expected_v) < 1e-3);

    // Bad stride / out-of-bounds crop rejected.
    YPlaneView badv = yv;
    badv.size = 10;
    CHECK(!extract_y_crop(badv, ext));

    // 10. Luma stats detect stripe pattern (row_diff_var > col_diff_var).
    GrayCrop striped;
    striped.width = 64; striped.height = 64;
    striped.luma.resize(64 * 64);
    for (int y = 0; y < 64; ++y)
        for (int x = 0; x < 64; ++x)
            striped.luma[static_cast<std::size_t>(y * 64 + x)] = (y % 2 == 0) ? 100.0f : 150.0f;
    auto lst = compute_luma_stats(striped);
    CHECK(lst.valid);
    CHECK(std::abs(lst.mean_luma - 125.0) < 1e-4);
    CHECK(lst.row_diff_var > 2000.0);
    CHECK(lst.col_diff_var < 1e-6);

    // 11. 74 vs 75 central patch boundary test.
    // Wipe 47 central patches (121 - 47 = 74 valid) -> reject; wipe 46 (75 valid) -> accept.
    auto wipe_central = [&](int wipe_count) {
        GrayCrop c = ref;
        const int r_search = 3;
        const int usable_w = W - 2 * (r_search + 2);
        const int usable_h = H - 2 * (r_search + 2);
        const int pw = usable_w / grid_n;
        const int ph = usable_h / grid_n;
        const int sx0 = (W - pw * grid_n) / 2;
        const int sy0 = (H - ph * grid_n) / 2;
        int wiped = 0;
        for (int gy = 2; gy < grid_n - 2 && wiped < wipe_count; ++gy) {
            for (int gx = 2; gx < grid_n - 2 && wiped < wipe_count; ++gx) {
                for (int y = sy0 + gy * ph; y < sy0 + (gy + 1) * ph; ++y)
                    for (int x = sx0 + gx * pw; x < sx0 + (gx + 1) * pw; ++x)
                        c.luma[static_cast<std::size_t>(y * W + x)] = 128.0f;
                ++wiped;
            }
        }
        return c;
    };
    CHECK(compare_pair(ref, ref, wipe_central(47)).status == ComparisonStatus::insufficient_central_patches);
    auto ok75 = compare_pair(ref, ref, wipe_central(46));
    CHECK(ok75.status == ComparisonStatus::ok && ok75.matched_central_count == 75);

    std::cout << seen << " optics checks passed\n";
}
