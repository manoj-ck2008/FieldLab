#!/usr/bin/env python3
"""Independent Python 3 + NumPy reference implementation for core/optics.hpp (W12).

Matches core/optics.hpp exactly:
- Canonical Y-plane crop extraction (row_stride, pixel_stride, limited/full range, 0/90/180/270 CW)
- 15x15 patch grid, mean-centered normalized cross-correlation over [-3, +3] px
- Ambiguity check (Chebyshev distance >= 2), boundary peak, texture SD, clipping checks
- Two-axis Gauss-Newton subpixel refinement (up to 3 iterations with bilinear interpolation,
  matching core/optics.hpp's exact subpixel solver rather than a quadratic score fit)
- IRLS border affine fit on the outer two rings (104 patches, 4-sided support, min 52 inliers)
- Paired central mask intersection (121 central patches, min 75 matched) and P90 residual delta
- Luma row/col first-difference variance and clipping fractions

When g++ is available (default), compiles a temporary C++ comparison runner against
core/optics.hpp in a temp directory and verifies exact agreement on status, masks,
matched counts, affine coefficients, P90 residuals, and luma stats across all fixtures.
"""

from __future__ import annotations

import argparse
import json
import math
import shutil
import subprocess
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

import numpy as np

GRID_N = 15
TOTAL_PATCHES = GRID_N * GRID_N  # 225
BORDER_RING_WIDTH = 2
BORDER_PATCH_COUNT = 104
CENTRAL_PATCH_COUNT = 121
MIN_MATCHED_CENTRAL = 75
MIN_BORDER_INLIERS = 52


@dataclass
class OpticsParams:
    search_radius: int = 3
    min_ncc: float = 0.83
    min_texture_std: float = 2.0
    max_clipped_frac: float = 0.15
    min_peak_margin: float = 0.015
    min_grad_det: float = 1e-2
    max_grad_cond: float = 200.0
    max_subpixel_step: float = 1.0
    max_subpixel_rms: float = 25.0
    affine_inlier_px: float = 0.5
    max_edge_p90_px: float = 0.75
    irls_iters: int = 8


STATUS_OK = "ok"
STATUS_INVALID_INPUT = "invalid_input"
STATUS_GEOMETRY_MISMATCH = "geometry_mismatch"
STATUS_INSUFFICIENT_BORDER_INLIERS = "insufficient_border_inliers"
STATUS_MISSING_BORDER_SIDE = "missing_border_side"
STATUS_ILL_CONDITIONED_AFFINE = "ill_conditioned_affine"
STATUS_DISTURBED_BORDER = "disturbed_border"
STATUS_INSUFFICIENT_CENTRAL = "insufficient_central_patches"

PATCH_VALID = 0
PATCH_OOB = 1
PATCH_LOW_TEXTURE = 2
PATCH_CLIPPED = 3
PATCH_LOW_NCC = 4
PATCH_BOUNDARY_PEAK = 5
PATCH_AMBIGUOUS_PEAK = 6
PATCH_ILL_COND_GRAD = 7
PATCH_SUBPIXEL_OOR = 8
PATCH_HIGH_RESIDUAL = 9


def is_border_patch(gx: int, gy: int) -> bool:
    return (
        gx < BORDER_RING_WIDTH
        or gx >= GRID_N - BORDER_RING_WIDTH
        or gy < BORDER_RING_WIDTH
        or gy >= GRID_N - BORDER_RING_WIDTH
    )


def quantile_vec(values: list[float] | np.ndarray, p: float) -> float:
    arr = np.asarray(values, dtype=np.float64)
    if arr.size == 0:
        return 0.0
    arr = np.sort(arr)
    pos = p * float(arr.size - 1)
    j = int(pos)
    lo = float(arr[j])
    if j + 1 == arr.size or pos == float(j):
        return lo
    hi = float(arr[j + 1])
    return lo + (hi - lo) * (pos - float(j))


def extract_y_crop(
    data: np.ndarray,
    width: int,
    height: int,
    row_stride: int,
    pixel_stride: int,
    crop_x: int,
    crop_y: int,
    crop_w: int,
    crop_h: int,
    rotation_deg: int = 0,
    full_range: bool = True,
) -> np.ndarray | None:
    if width <= 0 or height <= 0 or row_stride <= 0 or pixel_stride <= 0:
        return None
    if crop_w <= 0 or crop_h <= 0 or crop_x < 0 or crop_y < 0:
        return None
    if crop_x + crop_w > width or crop_y + crop_h > height:
        return None
    if rotation_deg not in (0, 90, 180, 270):
        return None
    last_row = crop_y + crop_h - 1
    last_col = crop_x + crop_w - 1
    if last_row * row_stride + last_col * pixel_stride >= data.size:
        return None

    swap = rotation_deg in (90, 270)
    out_w = crop_h if swap else crop_w
    out_h = crop_w if swap else crop_h
    out = np.zeros((out_h, out_w), dtype=np.float32)

    for sy in range(crop_h):
        row_off = (crop_y + sy) * row_stride
        for sx in range(crop_w):
            idx = row_off + (crop_x + sx) * pixel_stride
            val = float(data[idx])
            if not full_range:
                val = min(255.0, max(0.0, (val - 16.0) * (255.0 / 219.0)))
            if rotation_deg == 90:
                dx, dy = crop_h - 1 - sy, sx
            elif rotation_deg == 180:
                dx, dy = crop_w - 1 - sx, crop_h - 1 - sy
            elif rotation_deg == 270:
                dx, dy = sy, crop_w - 1 - sx
            else:
                dx, dy = sx, sy
            out[dy, dx] = np.float32(val)
    return out


def compute_luma_stats(crop: np.ndarray) -> dict:
    h, w = crop.shape
    if w < 2 or h < 2 or not np.all(np.isfinite(crop)):
        return {"valid": False}
    arr = crop.astype(np.float64)
    mean_luma = float(np.mean(arr))
    clipped_low = float(np.mean(crop <= 1.0))
    clipped_high = float(np.mean(crop >= 254.0))
    rmeans = np.mean(arr, axis=1)
    rdiffs = np.diff(rmeans)
    row_diff_var = float(np.mean((rdiffs - np.mean(rdiffs)) ** 2))
    cmeans = np.mean(arr, axis=0)
    cdiffs = np.diff(cmeans)
    col_diff_var = float(np.mean((cdiffs - np.mean(cdiffs)) ** 2))
    return {
        "valid": True,
        "mean_luma": mean_luma,
        "row_diff_var": row_diff_var,
        "col_diff_var": col_diff_var,
        "clipped_low_frac": clipped_low,
        "clipped_high_frac": clipped_high,
    }


def sample_bilinear_grid(img: np.ndarray, x: np.ndarray, y: np.ndarray) -> np.ndarray:
    x0 = np.floor(x).astype(np.int64)
    y0 = np.floor(y).astype(np.int64)
    fx = x - x0
    fy = y - y0
    v00 = img[y0, x0]
    v10 = img[y0, x0 + 1]
    v01 = img[y0 + 1, x0]
    v11 = img[y0 + 1, x0 + 1]
    return (v00 * (1.0 - fx) + v10 * fx) * (1.0 - fy) + (v01 * (1.0 - fx) + v11 * fx) * fy


def match_frame(ref: np.ndarray, tgt: np.ndarray, params: OpticsParams = OpticsParams()) -> dict:
    rh, rw = ref.shape
    th, tw = tgt.shape
    if rw < 60 or rh < 60:
        return {"status": STATUS_INVALID_INPUT}
    if tw != rw or th != rh:
        return {"status": STATUS_GEOMETRY_MISMATCH}

    r_search = params.search_radius
    usable_w = rw - 2 * (r_search + 2)
    usable_h = rh - 2 * (r_search + 2)
    if usable_w < GRID_N * 3 or usable_h < GRID_N * 3:
        return {"status": STATUS_INVALID_INPUT}

    patch_w = usable_w // GRID_N
    patch_h = usable_h // GRID_N
    start_x0 = (rw - patch_w * GRID_N) // 2
    start_y0 = (rh - patch_h * GRID_N) // 2
    inv_n = 1.0 / float(patch_w * patch_h)

    ref64 = ref.astype(np.float64)
    tgt64 = tgt.astype(np.float64)

    xs_grid, ys_grid = np.meshgrid(np.arange(patch_w, dtype=np.float64), np.arange(patch_h, dtype=np.float64))

    patch_status = [PATCH_OOB] * TOTAL_PATCHES
    patch_dx = [0.0] * TOTAL_PATCHES
    patch_dy = [0.0] * TOTAL_PATCHES
    patch_res_x = [0.0] * TOTAL_PATCHES
    patch_res_y = [0.0] * TOTAL_PATCHES
    patch_cx = [0.0] * TOTAL_PATCHES
    patch_cy = [0.0] * TOTAL_PATCHES
    patch_border = [False] * TOTAL_PATCHES

    for gy in range(GRID_N):
        for gx in range(GRID_N):
            pidx = gy * GRID_N + gx
            is_b = is_border_patch(gx, gy)
            patch_border[pidx] = is_b
            px0 = start_x0 + gx * patch_w
            py0 = start_y0 + gy * patch_h
            patch_cx[pidx] = float(px0) + 0.5 * float(patch_w - 1)
            patch_cy[pidx] = float(py0) + 0.5 * float(patch_h - 1)

            if (
                px0 - r_search - 1 < 0
                or py0 - r_search - 1 < 0
                or px0 + patch_w + r_search + 1 >= rw
                or py0 + patch_h + r_search + 1 >= rh
            ):
                patch_status[pidx] = PATCH_OOB
                continue

            rpatch = ref64[py0 : py0 + patch_h, px0 : px0 + patch_w]
            clipped = np.sum((rpatch <= 1.0) | (rpatch >= 254.0))
            if float(clipped) * inv_n > params.max_clipped_frac:
                patch_status[pidx] = PATCH_CLIPPED
                continue

            rmean = float(np.mean(rpatch))
            rcent = rpatch - rmean
            renergy = float(np.sum(rcent * rcent))
            if math.sqrt(renergy * inv_n) < params.min_texture_std or not (renergy > 1e-9):
                patch_status[pidx] = PATCH_LOW_TEXTURE
                continue
            rnorm = math.sqrt(renergy)

            best_ncc = -2.0
            best_dx = 0
            best_dy = 0
            scores: list[tuple[int, int, float]] = []
            tgt_clipped = False

            for dy in range(-r_search, r_search + 1):
                for dx in range(-r_search, r_search + 1):
                    tpatch = tgt64[py0 + dy : py0 + dy + patch_h, px0 + dx : px0 + dx + patch_w]
                    if dx == 0 and dy == 0:
                        tclip = np.sum((tpatch <= 1.0) | (tpatch >= 254.0))
                        if float(tclip) * inv_n > params.max_clipped_frac:
                            tgt_clipped = True
                    tcent = tpatch - float(np.mean(tpatch))
                    tenergy = float(np.sum(tcent * tcent))
                    if tenergy > 1e-9:
                        score = float(np.sum(rcent * tcent)) / (rnorm * math.sqrt(tenergy))
                    else:
                        score = -2.0
                    scores.append((dx, dy, score))
                    if score > best_ncc:
                        best_ncc = score
                        best_dx = dx
                        best_dy = dy

            if tgt_clipped:
                patch_status[pidx] = PATCH_CLIPPED
                continue
            if best_ncc < params.min_ncc:
                patch_status[pidx] = PATCH_LOW_NCC
                continue
            if abs(best_dx) == r_search or abs(best_dy) == r_search:
                patch_status[pidx] = PATCH_BOUNDARY_PEAK
                continue

            second_ncc = -2.0
            for dx, dy, sc in scores:
                if max(abs(dx - best_dx), abs(dy - best_dy)) >= 2 and sc > second_ncc:
                    second_ncc = sc
            if second_ncc > -1.0 and (best_ncc - second_ncc) < params.min_peak_margin:
                patch_status[pidx] = PATCH_AMBIGUOUS_PEAK
                continue

            # Gauss-Newton subpixel refinement (up to 3 iterations with bilinear interpolation)
            cur_dx = float(best_dx)
            cur_dy = float(best_dy)
            grad_ok = True
            final_rms = 0.0
            for _ in range(3):
                sx = float(px0) + xs_grid + cur_dx
                sy = float(py0) + ys_grid + cur_dy
                if (
                    float(np.min(sx)) < 1.0
                    or float(np.min(sy)) < 1.0
                    or float(np.max(sx)) >= tw - 2.0
                    or float(np.max(sy)) >= th - 2.0
                ):
                    grad_ok = False
                    break
                tval = sample_bilinear_grid(tgt64, sx, sy)
                ix = 0.5 * (sample_bilinear_grid(tgt64, sx + 1.0, sy) - sample_bilinear_grid(tgt64, sx - 1.0, sy))
                iy = 0.5 * (sample_bilinear_grid(tgt64, sx, sy + 1.0) - sample_bilinear_grid(tgt64, sx, sy - 1.0))
                it = tval - rpatch
                sxx = float(np.sum(ix * ix))
                sxy = float(np.sum(ix * iy))
                syy = float(np.sum(iy * iy))
                sxt = float(np.sum(ix * it))
                syt = float(np.sum(iy * it))
                final_rms = math.sqrt(float(np.sum(it * it)) * inv_n)
                det = sxx * syy - sxy * sxy
                trace = sxx + syy
                if not (det > params.min_grad_det) or not (trace > 0.0):
                    grad_ok = False
                    break
                disc = math.sqrt(max(0.0, (sxx - syy) ** 2 + 4.0 * sxy * sxy))
                lmax = 0.5 * (trace + disc)
                lmin = 0.5 * (trace - disc)
                if not (lmin > 0.0) or (lmax / lmin) > params.max_grad_cond:
                    grad_ok = False
                    break
                ux = -(syy * sxt - sxy * syt) / det
                uy = -(-sxy * sxt + sxx * syt) / det
                if not (math.isfinite(ux) and math.isfinite(uy)):
                    grad_ok = False
                    break
                cur_dx += ux
                cur_dy += uy
                if abs(ux) < 1e-4 and abs(uy) < 1e-4:
                    break

            if not grad_ok:
                patch_status[pidx] = PATCH_ILL_COND_GRAD
                continue
            if abs(cur_dx - best_dx) > params.max_subpixel_step or abs(cur_dy - best_dy) > params.max_subpixel_step:
                patch_status[pidx] = PATCH_SUBPIXEL_OOR
                continue
            if final_rms > params.max_subpixel_rms:
                patch_status[pidx] = PATCH_HIGH_RESIDUAL
                continue

            patch_dx[pidx] = cur_dx
            patch_dy[pidx] = cur_dy
            patch_status[pidx] = PATCH_VALID

    cx0 = 0.5 * float(rw - 1)
    cy0 = 0.5 * float(rh - 1)
    sx0 = max(1.0, cx0)
    sy0 = max(1.0, cy0)

    bobs = []
    for gy in range(GRID_N):
        for gx in range(GRID_N):
            pidx = gy * GRID_N + gx
            if patch_border[pidx] and patch_status[pidx] == PATCH_VALID:
                bobs.append(
                    {
                        "gx": gx,
                        "gy": gy,
                        "pidx": pidx,
                        "nx": (patch_cx[pidx] - cx0) / sx0,
                        "ny": (patch_cy[pidx] - cy0) / sy0,
                        "dx": patch_dx[pidx],
                        "dy": patch_dy[pidx],
                        "w": 1.0,
                    }
                )

    if len(bobs) < MIN_BORDER_INLIERS:
        return {"status": STATUS_INSUFFICIENT_BORDER_INLIERS, "patch_status": patch_status}

    med_dx = quantile_vec([b["dx"] for b in bobs], 0.5)
    med_dy = quantile_vec([b["dy"] for b in bobs], 0.5)
    ax = np.array([med_dx, 0.0, 0.0], dtype=np.float64)
    ay = np.array([med_dy, 0.0, 0.0], dtype=np.float64)
    for b in bobs:
        r = math.hypot(b["dx"] - med_dx, b["dy"] - med_dy)
        b["w"] = 1.0 if r <= 1e-6 else min(1.0, params.affine_inlier_px / r)

    for _ in range(params.irls_iters):
        xtx = np.zeros((3, 3), dtype=np.float64)
        xty_x = np.zeros(3, dtype=np.float64)
        xty_y = np.zeros(3, dtype=np.float64)
        for b in bobs:
            phi = np.array([1.0, b["nx"], b["ny"]], dtype=np.float64)
            xtx += b["w"] * np.outer(phi, phi)
            xty_x += b["w"] * phi * b["dx"]
            xty_y += b["w"] * phi * b["dy"]
        try:
            if abs(float(np.linalg.det(xtx))) <= 1e-18:
                return {"status": STATUS_ILL_CONDITIONED_AFFINE, "patch_status": patch_status}
            next_x = np.linalg.solve(xtx, xty_x)
            next_y = np.linalg.solve(xtx, xty_y)
        except np.linalg.LinAlgError:
            return {"status": STATUS_ILL_CONDITIONED_AFFINE, "patch_status": patch_status}
        if not (np.all(np.isfinite(next_x)) and np.all(np.isfinite(next_y))):
            return {"status": STATUS_ILL_CONDITIONED_AFFINE, "patch_status": patch_status}
        ax = next_x
        ay = next_y
        for b in bobs:
            px = ax[0] + ax[1] * b["nx"] + ax[2] * b["ny"]
            py = ay[0] + ay[1] * b["nx"] + ay[2] * b["ny"]
            r = math.hypot(b["dx"] - px, b["dy"] - py)
            b["w"] = 1.0 if r <= params.affine_inlier_px else (params.affine_inlier_px / (r * r / params.affine_inlier_px))

    border_inliers = 0
    sides = [False, False, False, False]
    edge_res = []
    for b in bobs:
        px = ax[0] + ax[1] * b["nx"] + ax[2] * b["ny"]
        py = ay[0] + ay[1] * b["nx"] + ay[2] * b["ny"]
        r = math.hypot(b["dx"] - px, b["dy"] - py)
        if r <= params.affine_inlier_px:
            border_inliers += 1
            edge_res.append(r)
            if b["gy"] < BORDER_RING_WIDTH:
                sides[0] = True
            if b["gy"] >= GRID_N - BORDER_RING_WIDTH:
                sides[1] = True
            if b["gx"] < BORDER_RING_WIDTH:
                sides[2] = True
            if b["gx"] >= GRID_N - BORDER_RING_WIDTH:
                sides[3] = True

    if border_inliers < MIN_BORDER_INLIERS:
        return {"status": STATUS_INSUFFICIENT_BORDER_INLIERS, "patch_status": patch_status, "border_inliers": border_inliers}
    if not all(sides):
        return {"status": STATUS_MISSING_BORDER_SIDE, "patch_status": patch_status, "border_inliers": border_inliers, "border_sides_ok": sides}

    edge_p90 = quantile_vec(edge_res, 0.9)
    if edge_p90 > params.max_edge_p90_px:
        return {"status": STATUS_DISTURBED_BORDER, "patch_status": patch_status, "border_inliers": border_inliers, "edge_p90_px": edge_p90}

    central_valid = 0
    for pidx in range(TOTAL_PATCHES):
        if patch_status[pidx] == PATCH_VALID:
            nx = (patch_cx[pidx] - cx0) / sx0
            ny = (patch_cy[pidx] - cy0) / sy0
            patch_res_x[pidx] = patch_dx[pidx] - (ax[0] + ax[1] * nx + ax[2] * ny)
            patch_res_y[pidx] = patch_dy[pidx] - (ay[0] + ay[1] * nx + ay[2] * ny)
            if not patch_border[pidx]:
                central_valid += 1

    if central_valid < MIN_MATCHED_CENTRAL:
        return {
            "status": STATUS_INSUFFICIENT_CENTRAL,
            "patch_status": patch_status,
            "border_inliers": border_inliers,
            "border_sides_ok": sides,
            "edge_p90_px": edge_p90,
            "valid_central_count": central_valid,
            "affine": [float(v) for v in (*ax, *ay)],
        }

    return {
        "status": STATUS_OK,
        "patch_status": patch_status,
        "patch_border": patch_border,
        "patch_res_x": patch_res_x,
        "patch_res_y": patch_res_y,
        "border_inliers": border_inliers,
        "border_sides_ok": sides,
        "edge_p90_px": edge_p90,
        "valid_central_count": central_valid,
        "affine": [float(v) for v in (*ax, *ay)],
    }


def compare_pair(ref: np.ndarray, quiet: np.ndarray, test: np.ndarray, params: OpticsParams = OpticsParams()) -> dict:
    q_res = match_frame(ref, quiet, params)
    if q_res["status"] != STATUS_OK:
        return {"status": q_res["status"], "quiet": q_res, "ref_luma": compute_luma_stats(ref), "quiet_luma": compute_luma_stats(quiet), "test_luma": compute_luma_stats(test)}
    t_res = match_frame(ref, test, params)
    if t_res["status"] != STATUS_OK:
        return {"status": t_res["status"], "quiet": q_res, "test": t_res, "ref_luma": compute_luma_stats(ref), "quiet_luma": compute_luma_stats(quiet), "test_luma": compute_luma_stats(test)}

    paired_valid = [False] * TOTAL_PATCHES
    q_lens = []
    t_lens = []
    for i in range(TOTAL_PATCHES):
        if (
            not q_res["patch_border"][i]
            and q_res["patch_status"][i] == PATCH_VALID
            and t_res["patch_status"][i] == PATCH_VALID
        ):
            paired_valid[i] = True
            q_lens.append(math.hypot(q_res["patch_res_x"][i], q_res["patch_res_y"][i]))
            t_lens.append(math.hypot(t_res["patch_res_x"][i], t_res["patch_res_y"][i]))

    if len(q_lens) < MIN_MATCHED_CENTRAL:
        return {
            "status": STATUS_INSUFFICIENT_CENTRAL,
            "matched_central_count": len(q_lens),
            "paired_valid": paired_valid,
            "quiet": q_res,
            "test": t_res,
        }

    q_p90 = quantile_vec(q_lens, 0.9)
    t_p90 = quantile_vec(t_lens, 0.9)
    return {
        "status": STATUS_OK,
        "matched_central_count": len(q_lens),
        "quiet_p90_px": q_p90,
        "test_p90_px": t_p90,
        "delta_p90_px": t_p90 - q_p90,
        "paired_valid": paired_valid,
        "quiet": q_res,
        "test": t_res,
        "ref_luma": compute_luma_stats(ref),
        "quiet_luma": compute_luma_stats(quiet),
        "test_luma": compute_luma_stats(test),
    }


def tex(x: np.ndarray, y: np.ndarray) -> np.ndarray:
    v = (
        128.0
        + 28.0 * np.sin(0.57 * x + 0.19 * y)
        + 24.0 * np.cos(0.41 * y - 0.31 * x)
        + 18.0 * np.sin(0.93 * x - 0.77 * y)
        + 15.0 * np.cos(1.13 * x + 0.89 * y)
    )
    return np.clip(v, 5.0, 250.0).astype(np.float32)


def make_crop(w: int, h: int, warp_fn: Callable[[np.ndarray, np.ndarray], tuple[np.ndarray, np.ndarray]]) -> np.ndarray:
    xs, ys = np.meshgrid(np.arange(w, dtype=np.float64), np.arange(h, dtype=np.float64))
    sx, sy = warp_fn(xs, ys)
    return tex(sx, sy)


def wipe_central(ref: np.ndarray, count: int) -> np.ndarray:
    out = ref.copy()
    h, w = out.shape
    r_search = 3
    pw = (w - 2 * (r_search + 2)) // GRID_N
    ph = (h - 2 * (r_search + 2)) // GRID_N
    sx0 = (w - pw * GRID_N) // 2
    sy0 = (h - ph * GRID_N) // 2
    wiped = 0
    for gy in range(2, GRID_N - 2):
        for gx in range(2, GRID_N - 2):
            if wiped >= count:
                return out
            out[sy0 + gy * ph : sy0 + (gy + 1) * ph, sx0 + gx * pw : sx0 + (gx + 1) * pw] = 128.0
            wiped += 1
    return out


def compression_noise_crop(ref: np.ndarray, quant_step: float = 4.0) -> np.ndarray:
    h, w = ref.shape
    yy, xx = np.meshgrid(np.arange(h), np.arange(w), indexing="ij")
    noise = (((xx * 37 + yy * 17) % 5) - 2).astype(np.float32)
    q = np.round((ref + noise) / quant_step) * quant_step
    return np.clip(q, 0.0, 255.0).astype(np.float32)


def build_fixtures(w: int = 320, h: int = 320) -> dict[str, tuple[np.ndarray, np.ndarray, np.ndarray]]:
    ref = make_crop(w, h, lambda x, y: (x, y))
    shifted = make_crop(w, h, lambda x, y: (x + 0.35, y - 0.42))
    affine = make_crop(
        w,
        h,
        lambda x, y: (
            x + 0.4 + 0.5 * ((y - 159.5) / 159.5),
            y - 0.3 - 0.5 * ((x - 159.5) / 159.5),
        ),
    )
    local_warp = make_crop(
        w,
        h,
        lambda x, y: (
            x + 0.9 * np.exp(-(((x - 160.0) ** 2 + (y - 160.0) ** 2) / (2.0 * 35.0 * 35.0))),
            y + 0.6 * np.exp(-(((x - 160.0) ** 2 + (y - 160.0) ** 2) / (2.0 * 35.0 * 35.0))),
        ),
    )
    flat = np.full((h, w), 120.0, dtype=np.float32)
    clipped = np.full((h, w), 255.0, dtype=np.float32)
    exp_small = np.clip(ref + 4.0, 0.0, 255.0).astype(np.float32)
    exp_large = np.clip(ref + 60.0, 0.0, 255.0).astype(np.float32)
    comp_mild = compression_noise_crop(ref, quant_step=4.0)
    wipe74 = wipe_central(ref, 47)
    wipe75 = wipe_central(ref, 46)

    return {
        "identical": (ref, ref, ref),
        "subpixel_translation": (ref, ref, shifted),
        "pure_affine": (ref, ref, affine),
        "local_gaussian_warp": (ref, ref, local_warp),
        "flat": (flat, flat, flat),
        "clipped": (clipped, clipped, clipped),
        "exposure_small": (ref, ref, exp_small),
        "exposure_large": (ref, ref, exp_large),
        "compression_mild": (ref, ref, comp_mild),
        "central_74": (ref, ref, wipe74),
        "central_75": (ref, ref, wipe75),
    }


CPP_RUNNER_SOURCE = r"""
#include "optics.hpp"
#include <cstdio>
#include <cstdlib>
#include <iostream>
#include <string>
#include <vector>

using namespace fieldlab::optics;

GrayCrop read_crop(const std::string& path, int w, int h) {
    GrayCrop c;
    c.width = w;
    c.height = h;
    c.luma.resize(static_cast<std::size_t>(w) * static_cast<std::size_t>(h));
    FILE* f = std::fopen(path.c_str(), "rb");
    if (!f) { std::cerr << "cannot open " << path << "\n"; std::exit(2); }
    const std::size_t n = std::fread(c.luma.data(), sizeof(float), c.luma.size(), f);
    std::fclose(f);
    if (n != c.luma.size()) { std::cerr << "short read " << path << "\n"; std::exit(2); }
    return c;
}

int main(int argc, char** argv) {
    if (argc != 6) return 2;
    const int w = std::atoi(argv[1]);
    const int h = std::atoi(argv[2]);
    GrayCrop ref = read_crop(argv[3], w, h);
    GrayCrop quiet = read_crop(argv[4], w, h);
    GrayCrop test = read_crop(argv[5], w, h);
    auto r = compare_pair(ref, quiet, test);
    std::printf("{\"status\":\"%s\",\"matched_central_count\":%d,\"quiet_p90_px\":%.12g,\"test_p90_px\":%.12g,\"delta_p90_px\":%.12g,",
        status_name(r.status), r.matched_central_count, r.quiet_p90_px, r.test_p90_px, r.delta_p90_px);
    std::printf("\"test_border_inliers\":%d,\"test_edge_p90_px\":%.12g,",
        r.test.border_inliers, r.test.edge_p90_px);
    std::printf("\"test_affine\":[%.12g,%.12g,%.12g,%.12g,%.12g,%.12g],",
        r.test.affine[0], r.test.affine[1], r.test.affine[2],
        r.test.affine[3], r.test.affine[4], r.test.affine[5]);
    std::printf("\"test_luma\":{\"mean_luma\":%.12g,\"row_diff_var\":%.12g,\"col_diff_var\":%.12g},",
        r.test_luma.mean_luma, r.test_luma.row_diff_var, r.test_luma.col_diff_var);
    std::printf("\"paired_valid\":[");
    for (int i = 0; i < total_patches; ++i) {
        if (i) std::printf(",");
        std::printf("%s", r.paired_valid[static_cast<std::size_t>(i)] ? "true" : "false");
    }
    std::printf("],\"test_patch_status\":[");
    for (int i = 0; i < total_patches; ++i) {
        if (i) std::printf(",");
        std::printf("%d", static_cast<int>(r.test.patches[static_cast<std::size_t>(i)].status));
    }
    std::printf("]}\n");
    return 0;
}
"""


def verify_against_cpp(fixtures: dict[str, tuple[np.ndarray, np.ndarray, np.ndarray]], core_dir: Path) -> None:
    compiler = shutil.which("g++") or shutil.which("clang++-19") or shutil.which("clang++")
    if compiler is None:
        raise RuntimeError("No C++ compiler found for cross-check")

    with tempfile.TemporaryDirectory(prefix="fieldlab_optics_ref_") as tmp:
        tmp_path = Path(tmp)
        runner_cpp = tmp_path / "runner.cpp"
        runner_bin = tmp_path / "runner"
        runner_cpp.write_text(CPP_RUNNER_SOURCE, encoding="utf-8")
        subprocess.run(
            [compiler, "-std=c++20", "-O2", "-I", str(core_dir), str(runner_cpp), "-o", str(runner_bin)],
            check=True,
        )

        for name, (ref, quiet, test) in fixtures.items():
            py_res = compare_pair(ref, quiet, test)
            ref_p = tmp_path / "ref.f32"
            quiet_p = tmp_path / "quiet.f32"
            test_p = tmp_path / "test.f32"
            ref.astype(np.float32).tofile(ref_p)
            quiet.astype(np.float32).tofile(quiet_p)
            test.astype(np.float32).tofile(test_p)
            h, w = ref.shape
            proc = subprocess.run(
                [str(runner_bin), str(w), str(h), str(ref_p), str(quiet_p), str(test_p)],
                check=True,
                capture_output=True,
                text=True,
            )
            cpp_res = json.loads(proc.stdout)

            assert py_res["status"] == cpp_res["status"], f"{name}: status mismatch py={py_res['status']} cpp={cpp_res['status']}"
            if py_res["status"] == STATUS_OK:
                assert py_res["matched_central_count"] == cpp_res["matched_central_count"], (
                    f"{name}: matched count mismatch py={py_res['matched_central_count']} cpp={cpp_res['matched_central_count']}"
                )
                assert py_res["paired_valid"] == cpp_res["paired_valid"], f"{name}: paired_valid mask mismatch"
                assert py_res["test"]["patch_status"] == cpp_res["test_patch_status"], f"{name}: patch_status mask mismatch"
                assert py_res["test"]["border_inliers"] == cpp_res["test_border_inliers"], f"{name}: border_inliers mismatch"
                assert math.isclose(py_res["quiet_p90_px"], cpp_res["quiet_p90_px"], abs_tol=1e-9), f"{name}: quiet_p90_px mismatch"
                assert math.isclose(py_res["test_p90_px"], cpp_res["test_p90_px"], abs_tol=1e-9), f"{name}: test_p90_px mismatch"
                assert math.isclose(py_res["delta_p90_px"], cpp_res["delta_p90_px"], abs_tol=1e-9), f"{name}: delta_p90_px mismatch"
                assert math.isclose(py_res["test"]["edge_p90_px"], cpp_res["test_edge_p90_px"], abs_tol=1e-9), f"{name}: edge_p90_px mismatch"
                for a, b in zip(py_res["test"]["affine"], cpp_res["test_affine"]):
                    assert math.isclose(a, b, abs_tol=1e-9), f"{name}: affine coeff mismatch {a} vs {b}"
                for k in ("mean_luma", "row_diff_var", "col_diff_var"):
                    assert math.isclose(py_res["test_luma"][k], cpp_res["test_luma"][k], rel_tol=1e-9, abs_tol=1e-9), (
                        f"{name}: luma.{k} mismatch {py_res['test_luma'][k]} vs {cpp_res['test_luma'][k]}"
                    )
            print(f"OK cross-check {name}: status={py_res['status']} matched={py_res.get('matched_central_count', 0)} delta_p90={py_res.get('delta_p90_px', 0.0):.6g}")


def run_standalone_assertions(fixtures: dict[str, tuple[np.ndarray, np.ndarray, np.ndarray]]) -> None:
    same = compare_pair(*fixtures["identical"])
    assert same["status"] == STATUS_OK and same["matched_central_count"] == CENTRAL_PATCH_COUNT
    assert same["delta_p90_px"] < 1e-9

    tr = compare_pair(*fixtures["subpixel_translation"])
    assert tr["status"] == STATUS_OK
    assert abs(tr["test"]["affine"][0] - (-0.35)) < 0.05
    assert abs(tr["test"]["affine"][3] - 0.42) < 0.05
    assert tr["test_p90_px"] < 0.06

    aff = compare_pair(*fixtures["pure_affine"])
    assert aff["status"] == STATUS_OK and aff["test_p90_px"] < 0.08

    loc = compare_pair(*fixtures["local_gaussian_warp"])
    assert loc["status"] == STATUS_OK and loc["delta_p90_px"] > 0.25

    assert compare_pair(*fixtures["flat"])["status"] == STATUS_INSUFFICIENT_BORDER_INLIERS
    assert compare_pair(*fixtures["clipped"])["status"] == STATUS_INSUFFICIENT_BORDER_INLIERS
    assert compare_pair(*fixtures["exposure_small"])["status"] == STATUS_OK
    assert compare_pair(*fixtures["exposure_large"])["status"] == STATUS_INSUFFICIENT_BORDER_INLIERS
    assert compare_pair(*fixtures["compression_mild"])["status"] == STATUS_OK
    assert compare_pair(*fixtures["central_74"])["status"] == STATUS_INSUFFICIENT_CENTRAL
    c75 = compare_pair(*fixtures["central_75"])
    assert c75["status"] == STATUS_OK and c75["matched_central_count"] == 75

    # Y-plane extraction check (pixel_stride=2, padded row_stride, 90 deg CW, limited range)
    sw, sh, pstride, rstride = 10, 8, 2, 28
    raw = np.zeros(sh * rstride, dtype=np.uint8)
    for y in range(sh):
        for x in range(sw):
            raw[y * rstride + x * pstride] = np.uint8(16 + (y * 10 + x))
    ext = extract_y_crop(raw, sw, sh, rstride, pstride, 2, 1, 4, 3, 90, False)
    assert ext is not None and ext.shape == (4, 3)
    expected_v = (28.0 - 16.0) * (255.0 / 219.0)
    assert abs(float(ext[0, 2]) - expected_v) < 1e-3
    assert extract_y_crop(raw[:10], sw, sh, rstride, pstride, 2, 1, 4, 3, 90, False) is None

    # Luma row/col diff variance check
    striped = np.zeros((64, 64), dtype=np.float32)
    striped[0::2, :] = 100.0
    striped[1::2, :] = 150.0
    lst = compute_luma_stats(striped)
    assert lst["valid"] and abs(lst["mean_luma"] - 125.0) < 1e-4
    assert lst["row_diff_var"] > 2000.0 and lst["col_diff_var"] < 1e-6


def main() -> None:
    parser = argparse.ArgumentParser(description="Independent Python/NumPy reference for core/optics.hpp")
    parser.add_argument("--no-cpp", action="store_true", help="Skip compiling and cross-checking C++ core/optics.hpp")
    args = parser.parse_args()

    fixtures = build_fixtures()
    run_standalone_assertions(fixtures)
    print(f"OK standalone Python/NumPy assertions passed ({len(fixtures)} fixtures)")

    if not args.no_cpp:
        core_dir = Path(__file__).resolve().parent.parent / "core"
        verify_against_cpp(fixtures, core_dir)
        print("OK exact C++ vs Python/NumPy parity verified")


if __name__ == "__main__":
    main()
