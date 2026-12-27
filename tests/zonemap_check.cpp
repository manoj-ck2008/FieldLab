#include "map.hpp"
#include <cmath>
#include <cstdlib>
#include <iostream>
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

    // Observed always wins.
    auto obs = zm.predict(1, 0);
    CHECK(obs.kind == Kind::observed && obs.mean == 10.0 && obs.model_sd == 0.0);

    // Value-only update reuses Cholesky factorization (factor_builds stays 1).
    std::vector<ZonePoint> updated = cross;
    updated[0].value = 20.0;
    CHECK(zm.fit(updated));
    CHECK(zm.factor_builds() == 1);
    auto est2 = zm.predict(1, 1);
    CHECK(est2.kind == Kind::estimated && est2.mean > 10.0 && est2.mean < 20.0);

    // Removing one neighbor causes directional support abstention.
    auto three = cross;
    three.pop_back();
    CHECK(zm.fit(three));
    CHECK(zm.factor_builds() == 2);
    CHECK(zm.predict(1, 1).kind == Kind::unavailable);

    // Inserting a wall between (1,1) and (2,1) blocks support at (1,1).
    ZoneMap walled;
    CHECK(walled.add_wall(1, 1, 2, 1));
    CHECK(walled.fit(cross));
    CHECK(walled.predict(1, 1).kind == Kind::unavailable);

    // Partition isolation: anchor value 1000 in zone 1 cannot affect zone 0 mean or estimate.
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

    // Full room wall isolation (columns 0..2 separated from column 3..8 by vertical wall at x=2|3).
    ZoneMap roomWall;
    for (int y = 0; y < 9; ++y) CHECK(roomWall.add_wall(2, y, 3, y));
    auto wboth = cross;
    wboth.push_back({5, 1, 0, 9999.0});
    CHECK(roomWall.fit(wboth));
    auto rw0 = roomWall.predict(1, 1);
    CHECK(rw0.kind == Kind::estimated && std::abs(rw0.mean - 10.0) < 1e-10 && rw0.support_count == 4);

    // Inaccessible cell abstains and rejects observations placed on it.
    ZoneMap inacc;
    inacc.set_inaccessible(1, 1, true);
    CHECK(inacc.fit(cross));
    CHECK(inacc.predict(1, 1).kind == Kind::unavailable);
    auto badObs = cross;
    badObs.push_back({1, 1, 0, 5.0});
    CHECK(!inacc.fit(badObs));

    // Epoch change invalidates cached factorization and triggers rebuild.
    zm.set_epoch(2);
    CHECK(zm.predict(1, 1).kind == Kind::unavailable);
    CHECK(zm.fit(cross));
    CHECK(zm.factor_builds() == 3);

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
