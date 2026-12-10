// Exercise the shipping sketch's setup, loop and configuration callback against deterministic fakes.
#include "../firmware/WKSwitch/WKSwitch.ino"
#include <cassert>
#include <cstdio>

using Bytes = std::vector<uint8_t>;
static void polls(unsigned n) { while (n--) loop(); }
static void keys(const Bytes& expected) { assert(hid.reports == expected); hid.reports.clear(); }
static void expectConfig(const Bytes& expected) { assert(saved.value == expected); }

int main() {
    const Bytes initial{1,0x1e,0x1f}, updated{1,0x27,0x20};
    setup();
    expectConfig(initial);
    active[pinA] = true;
    polls(8);
    Bluefruit.handle = 0;
    polls(8); // unsecured
    Bluefruit.link.secure = true;
    polls(8); // not bonded
    Bluefruit.link.bond = true;
    polls(8); // held at first connection
    keys({});
    active[pinA] = false;
    polls(8);
    for (unsigned i=0;i<10000;++i) {
        const int pin = i%2 ? pinB : pinA;
        active[pin]=true;
        polls(2);
        active[pin]=false;
        polls(2);
        active[pin]=true;
        polls(15);
        active[pin]=false;
        polls(8);
        keys({uint8_t(i%2 ? 0x1f : 0x1e), 0});
    }

    // Same poll: drop both; no queued/replayed command.
    active[pinA] = active[pinB] = true;
    polls(25);
    keys({});
    active[pinA] = active[pinB] = false;
    polls(8);

    // Failed release must retry without firing B, even after B has stabilized.
    hid.releaseOK=false;
    active[pinA]=true;
    polls(7);
    keys({0x1e});
    active[pinB]=true;
    polls(12);
    assert(hid.releaseAttempts > 10000);
    keys({});
    hid.releaseOK=true;
    polls(9);
    keys({0});
    active[pinA]=active[pinB]=false;
    polls(8);

    // Hold across the first active sample after reconnect; do not treat it as a new press.
    Bluefruit.handle=BLE_CONN_HANDLE_INVALID;
    polls(8);
    Bluefruit.handle=0; // same numeric handle reused
    polls(6); // first 25 ms since reconnect, not since released sample
    active[pinA]=true;
    polls(30);
    keys({});
    active[pinA]=false;
    polls(8);

    uint8_t good[]{1,0x27,0x20}, bad[]{1,0x1f,0x1f};
    onConfigWrite(0,&request,good,3); // physical button absent
    expectConfig(initial);
    active[pinConfig]=true;
    Bluefruit.link.bond=false;
    onConfigWrite(0,&request,good,3);
    Bluefruit.link.bond=true;
    onConfigWrite(1,&request,good,3); // wrong connection
    onConfigWrite(0,&request,bad,3);
    onConfigWrite(0,&request,good,2);
    assert(InternalFS.files.empty());
    expectConfig(initial);
    onConfigWrite(0,&request,good,3);
    expectConfig(updated);
    assert(InternalFS.files[path]==updated);
    uint8_t other[]{1,0x21,0x22};
    for (auto flag : {&MockFS::writeOK,&MockFS::flushOK,&MockFS::renameOK}) {
        InternalFS.*flag=false;
        onConfigWrite(0,&request,other,3);
        expectConfig(updated);
        assert(InternalFS.files[path]==updated);
        InternalFS.*flag=true;
    }
    setup(); // invoke actual boot lookup on the fake file
    expectConfig(updated);
    active[pinA]=true;
    polls(20);
    active[pinConfig]=false; // still holding A
    polls(20);
    keys({});
    active[pinA]=false;
    polls(8);
    active[pinA]=true;
    polls(18);
    keys({0x27,0});

    // Combine a failed save, a dropped connection, boot lookup, and held controls:
    // after reconnect only a fresh press can use the last committed mapping.
    active[pinConfig]=true;
    InternalFS.renameOK=false;
    onConfigWrite(0,&request,other,3);
    expectConfig(updated);
    Bluefruit.handle=BLE_CONN_HANDLE_INVALID;
    active[pinB]=true;
    polls(8);
    setup();
    expectConfig(updated);
    InternalFS.renameOK=true;
    Bluefruit.handle=0;
    active[pinConfig]=false;
    polls(20);
    keys({});
    active[pinA]=active[pinB]=false;
    polls(8);
    active[pinB]=true;
    polls(18);
    keys({0x20,0});
    active[pinB]=false;
    polls(8);

    InternalFS.files[path]={1,0x22,0x22};
    setup();
    expectConfig(initial);
    std::puts("10000 debounced pulses, reconnect/overlap/retry, write guards, flash fault/restore and compound recovery checks passed");
}
