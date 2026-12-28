#pragma once
// Thin host substitutes for the Feather APIs. No radio, filesystem or clock is emulated by CI.
#include <stdint.h>
#include <stddef.h>
#include <map>
#include <string>
#include <vector>

constexpr int LOW=0, INPUT_PULLUP=2, FILE_O_READ=1, FILE_O_WRITE=2;
constexpr int CHR_PROPS_READ=1, CHR_PROPS_WRITE=2, SECMODE_ENC_NO_MITM=3, SECMODE_NO_ACCESS=4;
constexpr int BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE=6, BLE_APPEARANCE_HID_KEYBOARD=0x3c1;
constexpr uint16_t BLE_CONN_HANDLE_INVALID=0xffff;
namespace Adafruit_LittleFS_Namespace {}
inline void pinMode(int, int) {}
static bool active[32]{};
static uint32_t ticks;
inline int digitalRead(int pin) { return active[pin] ? 0 : 1; }
inline uint32_t millis() { return ticks; }
inline void delay(uint32_t ms) { ticks += ms; }

struct MockFS {
    bool ready=true, writeOK=true, flushOK=true, renameOK=true;
    std::map<std::string, std::vector<uint8_t>> files;
    bool begin() { return ready; }
    void remove(const char* p) { files.erase(p); }
    bool rename(const char* from, const char* to) {
        if (!renameOK || !files.count(from)) return false;
        files[to] = files.at(from);
        files.erase(from);
        return true;
    }
};
static MockFS InternalFS;
struct File {
    MockFS& fs;
    std::string path;
    explicit File(MockFS& f) : fs(f) {}
    bool open(const char* p, int mode) {
        path = p;
        if (mode == FILE_O_WRITE) return fs.writeOK;
        return fs.files.count(path) != 0;
    }
    size_t size() { return fs.files[path].size(); }
    size_t read(uint8_t* out, size_t n) {
        auto& src=fs.files[path];
        for (size_t i=0; i<n && i<src.size(); ++i) out[i]=src[i];
        return n<src.size() ? n : src.size();
    }
    size_t write(const uint8_t* data, size_t n) {
        fs.files[path] = {data, data+n};
        return n;
    }
    void flush() { if (!fs.flushOK) fs.files[path][0] ^= 1; }
    void close() {}
};
struct BLEHidAdafruit {
    bool pressOK=true, releaseOK=true;
    unsigned releaseAttempts=0;
    std::vector<uint8_t> reports;
    void begin() {}
    bool keyboardReport(uint16_t, uint8_t, uint8_t* report) {
        if (pressOK) reports.push_back(report[0]);
        return pressOK;
    }
    bool keyRelease(uint16_t) {
        ++releaseAttempts;
        if (releaseOK) reports.push_back(0);
        return releaseOK;
    }
};
struct BLEDis {
    void setManufacturer(const char*) {}
    void setModel(const char*) {}
    void begin() {}
};
struct BLEService {
    explicit BLEService(const char*) {}
    void begin() {}
};
struct BLECharacteristic {
    explicit BLECharacteristic(const char*) {}
    std::vector<uint8_t> value;
    void setProperties(int) {}
    void setPermission(int,int) {}
    void setFixedLen(size_t) {}
    void setWriteCallback(void(*)(uint16_t,BLECharacteristic*,uint8_t*,uint16_t)) {}
    void begin() {}
    void write(uint8_t* data, size_t n) { value = {data, data+n}; }
};
struct MockConnection {
    bool secure=false, bond=false;
    bool secured() { return secure; }
    bool bonded() { return bond; }
};
static struct MockBluefruit {
    uint16_t handle=BLE_CONN_HANDLE_INVALID;
    MockConnection link;
    uint16_t connHandle() { return handle; }
    bool connected() { return handle != BLE_CONN_HANDLE_INVALID; }
    MockConnection* Connection(uint16_t h) { return connected() && h == handle ? &link : nullptr; }
    void begin(int,int) {}
    void setName(const char*) {}
    struct { void setConnIntervalMS(int,int) {} } Periph;
    struct {
        void addFlags(int) {}
        void addAppearance(int) {}
        template<class T> void addService(const T&) {}
        void restartOnDisconnect(bool) {}
        void setInterval(int,int) {}
        void setFastTimeout(int) {}
        void start(int) {}
    } Advertising;
    struct { void addName() {} } ScanResponse;
} Bluefruit;
