#include "../AquaMapper/MotionLease.h"
#include <cassert>
#include <cstdint>

int main() {
    MotionLease lease;
    const char *first = "00000000-0000-0000-0000-000000000001";
    const char *second = "00000000-0000-0000-0000-000000000002";
    assert(!lease.start(first, 701, 200));
    assert(lease.start(first, 900, 880));
    assert(!lease.start(second, 910, 905));
    assert(!lease.renew(second, 1000));
    assert(lease.renew(first, 1200));
    lease.expire(1849);
    assert(lease.moving());
    lease.expire(1850);
    assert(!lease.moving());
    assert(!lease.renew(first, 1851));
    assert(!lease.start(first, 1860, 1855));
    assert(!lease.start(second, 1860, 1849));
    assert(lease.start(second, 1860, 1855));
    lease.stop(first, 1900);
    assert(lease.moving());
    lease.stop(nullptr, 2000);
    assert(!lease.moving());
    assert(!lease.start(first, 2002, 1999));

    MotionLease wrapping;
    assert(wrapping.start(first, UINT32_MAX - 10, UINT32_MAX - 20));
    assert(wrapping.renew(first, 15));
    wrapping.expire(665);
    assert(!wrapping.moving());
    assert(!wrapping.start(second, 666, 664));
}
