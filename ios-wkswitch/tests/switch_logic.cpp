#include "../firmware/WKSwitch/SwitchLogic.h"
#include <assert.h>
#include <stdint.h>

using namespace wkswitch;

int main() {
    Mapping m = defaults;
    uint8_t bytes[wireSize]{};
    encode(m, bytes);
    assert(bytes[0] == 1 && bytes[1] == 0x1e && bytes[2] == 0x1f);
    assert(decode(bytes, sizeof bytes, m));
    assert(!decode(bytes, 2, m));
    const uint8_t bad[][3] = {{2, 0x1e, 0x1f}, {1, 0x1f, 0x1f}, {1, 0x20, 0x28}};
    for (const auto& frame : bad) assert(!decode(frame, wireSize, m));
    assert(m.a == defaults.a && m.b == defaults.b);
    const uint8_t good[] = {1, 0x27, 0x22};
    assert(decode(good, wireSize, m) && m.a == 0x27 && m.b == 0x22);
    Button b;
    assert(!b.poll(true, 0, false));    // held at power-on
    assert(!b.poll(true, 40, true));    // no pulse on reconnect
    assert(!b.poll(false, 45, true));
    assert(!b.poll(false, 70, true));
    assert(!b.poll(true, 75, true));    // bounce
    assert(!b.poll(false, 80, true));
    assert(!b.poll(true, 90, true));
    assert(!b.poll(true, 114, true));
    assert(b.poll(true, 115, true));
    assert(!b.poll(true, 200, true));   // long hold does not repeat
    assert(!b.poll(true, 250, false));  // suppress while configuring
    assert(!b.poll(true, 280, true));
    assert(!b.poll(false, 290, true));
    assert(!b.poll(false, 315, true));
    assert(!b.poll(true, 320, true));
    assert(b.poll(true, 345, true));
    Button wrap;
    assert(!wrap.poll(false, UINT32_MAX - 40, true));
    assert(!wrap.poll(true, UINT32_MAX - 10, true));
    assert(wrap.poll(true, 15, true)); // debounce after millis rollover
}
