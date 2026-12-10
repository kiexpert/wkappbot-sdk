#pragma once
#include <stdint.h>
#include <stddef.h>

namespace wkswitch {
constexpr uint8_t version = 1;
constexpr size_t wireSize = 3;
struct Mapping { uint8_t a; uint8_t b; };
constexpr Mapping defaults{0x1e, 0x1f}; // USB HID keyboard usages for 1 and 2.
inline bool isDigit(uint8_t usage) { return usage >= 0x1e && usage <= 0x27; }
inline bool decode(const uint8_t* data, size_t size, Mapping& out) {
    if (!data || size != wireSize || data[0] != version || !isDigit(data[1]) ||
        !isDigit(data[2]) || data[1] == data[2]) return false;
    out = {data[1], data[2]};
    return true;
}
inline void encode(Mapping m, uint8_t (&out)[wireSize]) {
    out[0] = version;
    out[1] = m.a;
    out[2] = m.b;
}

// One event per stable press. A held switch on boot/reconnect cannot emit.
struct Button {
    bool seen = false, raw = false, stable = false, armed = false;
    uint32_t changedAt = 0;
    bool poll(bool pressed, uint32_t now, bool canEmit) {
        if (!canEmit) {
            seen = false;
            return false;
        }
        if (!seen) {
            seen = true;
            raw = stable = pressed;
            armed = false;
            changedAt = now;
            return false;
        }
        if (raw != pressed) {
            raw = pressed;
            changedAt = now;
        }
        if (stable != raw && uint32_t(now - changedAt) >= 25) {
            stable = raw;
            if (!stable) {
                armed = true;
            } else if (armed) {
                armed = false;
                return true;
            }
        } else if (!raw && !stable && uint32_t(now - changedAt) >= 25) {
            armed = true;
        }
        return false;
    }
};
}
