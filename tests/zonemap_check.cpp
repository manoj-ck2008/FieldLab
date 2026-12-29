#include "map.hpp"
#include <cmath>
#include <cstdlib>
#include <cstring>
#include <iostream>
#include <limits>
#include <vector>

using namespace fieldlab;
#define CHECK(x) do { if (!(x)) { std::cerr << "zonemap failure at " << __FILE__ << ":" << __LINE__ << " " << #x << "\n"; std::exit(1); } ++seen; } while (false)
int seen = 0;

int main() {
    ZoneMap zm;
    std::vector<ZonePoint> cross = {
        {1, 0, 0, 10.0}, {1, 2, 0, 10.0}, {0, 1, 0, 10.0}, {2, 1, 0, 10.0}
    };
    CHECK(zm.fit(cross));
    CHECK(zm.factor_builds() == 1);
    auto est = zm.predict(1, 1);
    CHECK(est.kind == Kind::estimated);
    CHECK(std::abs(est.mean - 10.0) < 1e-10);
    CHECK(est.model_sd > 0.0);
    CHECK(est.obs_sd > est.model_sd);
    CHECK(est.support_count == 4);
    CHECK(est.partition_support_count == 4);
    CHECK(est.partition_support_ids[0] == 0);
    CHECK(est.partition_support_ids[1] == 1);
    CHECK(est.partition_support_ids[2] == 2);
    CHECK(est.partition_support_ids[3] == 3);
    CHECK(est.partition_support_ids[4] == -1);
    CHECK(std::strcmp(zm.last_fit_reason(), "ok") == 0);

    // Observed always wins and records its own source index.
    auto obs = zm.predict(1, 0);
    CHECK(obs.kind == Kind::observed && obs.mean == 10.0 && obs.model_sd == 0.0);
    CHECK(obs.partition_support_count == 1 && obs.partition_support_ids[0] == 0);

    // Value-only update reuses Cholesky factorization (factor_builds stays 1) and bumps revision.
    const auto rev_before = zm.revision();
    std::vector<ZonePoint> updated = cross;
    updated[0].value = 20.0;
    CHECK(zm.fit(updated));
    CHECK(zm.factor_builds() == 1);
    CHECK(zm.revision() > rev_before);
    auto est2 = zm.predict(1, 1);
    CHECK(est2.kind == Kind::estimated && est2.mean > 10.0 && est2.mean < 20.0);
    CHECK(est2.partition_support_count == 4);

    // Removing one neighbor causes directional support abstention.
    auto three = cross;
    three.pop_back();
    CHECK(zm.fit(three));
    CHECK(zm.factor_builds() == 2);
    auto ab3 = zm.predict(1, 1);
    CHECK(ab3.kind == Kind::unavailable);
    CHECK(std::strcmp(ab3.reason, "insufficient_directional_support") == 0);

    // Inserting a wall between (1,1) and (2,1) blocks support at (1,1).
    ZoneMap walled;
    CHECK(walled.add_wall(1, 1, 2, 1));
    CHECK(walled.fit(cross));
    CHECK(walled.predict(1, 1).kind == Kind::unavailable);

    // Partition isolation: anchor value 1000 in zone 1 cannot affect zone 0 mean, estimate, or support IDs.
    ZoneMap parted;
    parted.set_zone(4, 4, 1);
    parted.set_zone(5, 4, 1);
    std::vector<ZonePoint> both = cross;
    both.push_back({4, 4, 1, 1000.0});
    CHECK(parted.fit(both));
    auto z0 = parted.predict(1, 1);
    CHECK(z0.kind == Kind::estimated);
    CHECK(std::abs(z0.mean - 10.0) < 1e-10);
    CHECK(z0.support_count == 4);
    CHECK(z0.partition_support_count == 4);
    for (int i = 0; i < 4; ++i) CHECK(z0.partition_support_ids[i] == i);

    // Full room wall isolation (columns 0..2 separated from column 3..8 by vertical wall at x=2|3).
    // Also add an extra same-side anchor (2,2) to prove full partition support tracks ALL 5 contributors.
    ZoneMap roomWall;
    for (int y = 0; y < 9; ++y) CHECK(roomWall.add_wall(2, y, 3, y));
    auto wboth = cross;
    wboth.push_back({5, 1, 0, 9999.0}); // index 4, isolated behind wall
    wboth.push_back({2, 2, 0, 10.0});   // index 5, same partition, non-cardinal contributor
    CHECK(roomWall.fit(wboth));
    auto rw0 = roomWall.predict(1, 1);
    CHECK(rw0.kind == Kind::estimated && std::abs(rw0.mean - 10.0) < 1e-10);
    CHECK(rw0.support_count == 5 && rw0.partition_support_count == 5);
    CHECK(rw0.partition_support_ids[0] == 0);
    CHECK(rw0.partition_support_ids[1] == 1);
    CHECK(rw0.partition_support_ids[2] == 2);
    CHECK(rw0.partition_support_ids[3] == 3);
    CHECK(rw0.partition_support_ids[4] == 5); // index 4 (across wall) excluded!

    // Inaccessible cell abstains and rejects observations placed on it.
    ZoneMap inacc;
    inacc.set_inaccessible(1, 1, true);
    CHECK(inacc.fit(cross));
    CHECK(inacc.predict(1, 1).kind == Kind::unavailable);
    CHECK(std::strcmp(inacc.predict(1, 1).reason, "inaccessible") == 0);
    auto badObs = cross;
    badObs.push_back({1, 1, 0, 5.0});
    CHECK(!inacc.fit(badObs));
    CHECK(std::strcmp(inacc.last_fit_reason(), "inaccessible_point") == 0);

    // Mask change (blocking a neighbor cell) invalidates cached factorization and changes support IDs.
    ZoneMap maskZm;
    std::vector<ZonePoint> maskPts = {
        {1, 0, 0, 10.0}, {1, 2, 0, 10.0}, {0, 1, 0, 10.0}, {2, 1, 0, 10.0}, {0, 0, 0, 12.0}
    };
    CHECK(maskZm.fit(maskPts));
    CHECK(maskZm.factor_builds() == 1);
    CHECK(maskZm.predict(1, 1).partition_support_count == 5);
    maskZm.set_inaccessible(0, 0, true);
    CHECK(maskZm.predict(1, 1).kind == Kind::unavailable);
    maskPts.pop_back();
    CHECK(maskZm.fit(maskPts));
    CHECK(maskZm.factor_builds() == 2);
    CHECK(maskZm.predict(1, 1).partition_support_count == 4);

    // Epoch change invalidates cached factorization with explicit stale_epoch reason and triggers rebuild.
    zm.set_epoch(2);
    auto stalePred = zm.predict(1, 1);
    CHECK(stalePred.kind == Kind::unavailable);
    CHECK(std::strcmp(stalePred.reason, "stale_epoch") == 0);
    CHECK(zm.fit(cross));
    CHECK(zm.factor_builds() == 3);
    CHECK(zm.fitted_epoch() == 2);
    CHECK(std::strcmp(zm.predict_at_epoch(1, 1, 1).reason, "stale_epoch") == 0);
    CHECK(zm.predict_at_epoch(1, 1, 2).kind == Kind::estimated);

    // High local gradient abstention (configurable threshold).
    ZoneMap gradZm;
    CHECK(!gradZm.set_max_neighbor_gradient(-1.0));
    CHECK(!gradZm.set_max_neighbor_gradient(std::numeric_limits<double>::quiet_NaN()));
    CHECK(gradZm.set_max_neighbor_gradient(10.0));
    std::vector<ZonePoint> steep = {
        {1, 0, 0, 0.0}, {1, 2, 0, 0.0}, {0, 1, 0, 0.0}, {2, 1, 0, 50.0}
    };
    CHECK(gradZm.fit(steep));
    auto steepEst = gradZm.predict(1, 1);
    CHECK(steepEst.kind == Kind::unavailable);
    CHECK(std::strcmp(steepEst.reason, "high_local_gradient") == 0);
    CHECK(steepEst.partition_support_count == 4);
    // Raising threshold allows estimate again without Cholesky rebuild.
    const auto fb = gradZm.factor_builds();
    CHECK(gradZm.set_max_neighbor_gradient(50.0));
    CHECK(gradZm.predict(1, 1).kind == Kind::estimated);
    CHECK(gradZm.factor_builds() == fb);

    // Numerical stability check across dense 9x9 grid with steep correlation length & tight nugget.
    ZoneMap tightZm;
    std::vector<ZonePoint> full81;
    for (int y = 0; y < 9; ++y)
        for (int x = 0; x < 9; ++x)
            full81.push_back({x, y, 0, static_cast<double>((x + y) % 3)});
    Params extreme{30.0, 1e-5, 1.0, 2};
    bool okExt = tightZm.fit(full81, extreme);
    if (!okExt) {
        CHECK(std::strcmp(tightZm.last_fit_reason(), "non_psd_matrix") == 0 ||
              std::strcmp(tightZm.last_fit_reason(), "singular_norm") == 0);
    } else {
        auto obsExt = tightZm.predict(4, 4);
        CHECK(obsExt.kind == Kind::observed && std::isfinite(obsExt.mean));
    }
    // Invalid parameter rejection.
    CHECK(!zm.fit(cross, {0.0, 0.1, 1.0, 2}));
    CHECK(std::strcmp(zm.last_fit_reason(), "invalid_params") == 0);
    CHECK(!zm.fit(cross, {1.5, 0.0, 1.0, 2}));
    CHECK(std::strcmp(zm.last_fit_reason(), "invalid_params") == 0);

    // Grouping helper: quantity, unit, condition, epoch filtering & accepted repeat median aggregation.
    std::vector<ZoneObservation> obsList = {
        {10, 1, 0, 0, "mag_total", "uT", 7, 1, true, 10.0},
        {11, 1, 0, 0, "mag_total", "uT", 7, 1, true, 12.0}, // repeat -> median 11.0
        {12, 1, 0, 0, "mag_total", "uT", 7, 1, false, 999.0}, // rejected -> excluded
        {13, 1, 0, 0, "mag_total", "mT", 7, 1, true, 50.0},   // wrong unit -> excluded
        {14, 1, 0, 0, "lux", "lx", 7, 1, true, 200.0},        // wrong quantity -> excluded
        {15, 1, 0, 0, "mag_total", "uT", 8, 1, true, 88.0},   // wrong condition -> excluded
        {16, 1, 0, 0, "mag_total", "uT", 7, 2, true, 77.0},   // wrong epoch -> excluded
        {20, 1, 2, 0, "mag_total", "uT", 7, 1, true, 11.0},
        {21, 0, 1, 0, "mag_total", "uT", 7, 1, true, 11.0},
        {22, 2, 1, 0, "mag_total", "uT", 7, 1, true, 11.0},
    };
    std::vector<ZonePoint> groupedPts;
    std::vector<std::vector<int>> groupedIds;
    CHECK(group_and_aggregate(obsList, "mag_total", "uT", 7, 1, groupedPts, groupedIds));
    CHECK(groupedPts.size() == 4);
    CHECK(groupedIds[0].size() == 2 && groupedIds[0][0] == 10 && groupedIds[0][1] == 11);
    CHECK(std::abs(groupedPts[0].value - 11.0) < 1e-12);
    ZoneMap gzm;
    CHECK(gzm.fit(groupedPts));
    auto gest = gzm.predict(1, 1);
    CHECK(gest.kind == Kind::estimated && std::abs(gest.mean - 11.0) < 1e-10);
    CHECK(gest.partition_support_count == 4);

    // Conflicting zones at the same (x,y) inside one group are rejected.
    std::vector<ZoneObservation> conflict = obsList;
    conflict.push_back({99, 1, 0, 1, "mag_total", "uT", 7, 1, true, 10.0});
    CHECK(!group_and_aggregate(conflict, "mag_total", "uT", 7, 1, groupedPts, groupedIds));

    // Invalid inputs rejected.
    CHECK(!zm.fit({}));
    std::vector<ZonePoint> dup = {{1, 1, 0, 5.0}, {1, 1, 0, 6.0}};
    CHECK(!zm.fit(dup));
    std::vector<ZonePoint> huge = {{1, 1, 0, 2e9}};
    CHECK(!zm.fit(huge));
    std::vector<ZonePoint> nanp = {{1, 1, 0, std::numeric_limits<double>::quiet_NaN()}};
    CHECK(!zm.fit(nanp));

    std::cout << seen << " zonemap checks passed\n";
}
