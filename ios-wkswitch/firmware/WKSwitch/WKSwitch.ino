#include <bluefruit.h>
#include <Adafruit_LittleFS.h>
#include <InternalFileSystem.h>
#include <atomic>
#include "SwitchLogic.h"

using namespace Adafruit_LittleFS_Namespace;
using namespace wkswitch;

constexpr uint8_t pinA = 5, pinB = 6, pinConfig = 9;
constexpr char path[] = "/wkswitch.cfg", tempPath[] = "/wkswitch.tmp";
BLEHidAdafruit hid;
BLEDis deviceInfo;
BLEService config("B535690F-4EBD-49B3-A3E5-813B81011100");
BLECharacteristic saved("B535690F-4EBD-49B3-A3E5-813B81011101");
BLECharacteristic request("B535690F-4EBD-49B3-A3E5-813B81011102");
Button buttonA, buttonB;
bool fsReady;
std::atomic<uint16_t> packedKeys{uint16_t(defaults.a | (defaults.b << 8))};

Mapping readMapping() {
    Mapping result = defaults;
    if (!fsReady) return result;
    File file(InternalFS);
    uint8_t bytes[wireSize];
    if (file.open(path, FILE_O_READ)) {
        if (file.size() == wireSize && file.read(bytes, wireSize) == wireSize)
            decode(bytes, wireSize, result);
        file.close();
    }
    return result;
}
bool persist(const uint8_t* bytes) {
    if (!fsReady) return false;
    File file(InternalFS);
    InternalFS.remove(tempPath);
    if (!file.open(tempPath, FILE_O_WRITE)) return false;
    bool ok = file.write(bytes, wireSize) == wireSize;
    if (ok) file.flush();
    file.close();
    uint8_t check[wireSize];
    if (!ok || !file.open(tempPath, FILE_O_READ)) return false;
    ok = file.size() == wireSize && file.read(check, wireSize) == wireSize;
    file.close();
    for (size_t i = 0; ok && i < wireSize; ++i) ok = check[i] == bytes[i];
    return ok && InternalFS.rename(tempPath, path);
}
void publishMapping(Mapping mapping) {
    packedKeys.store(uint16_t(mapping.a | (mapping.b << 8)));
    uint8_t bytes[wireSize];
    encode(mapping, bytes);
    saved.write(bytes, wireSize);
}
void onConfigWrite(uint16_t handle, BLECharacteristic*, uint8_t* data, uint16_t n) {
    auto* connection = Bluefruit.Connection(handle);
    Mapping next;
    if (connection == nullptr || !connection->secured() || !connection->bonded() ||
        digitalRead(pinConfig) != LOW || !decode(data, n, next) || !persist(data)) return;
    publishMapping(next);
}
void setup() {
    pinMode(pinA, INPUT_PULLUP);
    pinMode(pinB, INPUT_PULLUP);
    pinMode(pinConfig, INPUT_PULLUP);
    fsReady = InternalFS.begin();

    Bluefruit.begin(1, 0);
    Bluefruit.setName("WKSwitch");
    deviceInfo.setManufacturer("WKAppBot");
    deviceInfo.setModel("WKSwitch prototype");
    deviceInfo.begin();
    hid.begin();
    Bluefruit.Periph.setConnIntervalMS(20, 30);
    config.begin();
    saved.setProperties(CHR_PROPS_READ);
    saved.setPermission(SECMODE_ENC_NO_MITM, SECMODE_NO_ACCESS);
    saved.setFixedLen(wireSize);
    saved.begin();

    request.setProperties(CHR_PROPS_WRITE);
    request.setPermission(SECMODE_NO_ACCESS, SECMODE_ENC_NO_MITM);
    request.setFixedLen(wireSize);
    request.setWriteCallback(onConfigWrite);
    request.begin();
    publishMapping(readMapping());

    Bluefruit.Advertising.addFlags(BLE_GAP_ADV_FLAGS_LE_ONLY_GENERAL_DISC_MODE);
    Bluefruit.Advertising.addAppearance(BLE_APPEARANCE_HID_KEYBOARD);
    Bluefruit.Advertising.addService(hid);
    Bluefruit.Advertising.addService(config);
    Bluefruit.ScanResponse.addName();
    Bluefruit.Advertising.restartOnDisconnect(true);
    Bluefruit.Advertising.setInterval(32, 244);
    Bluefruit.Advertising.setFastTimeout(30);
    Bluefruit.Advertising.start(0);
}

void loop() {
    static uint16_t lastHandle = BLE_CONN_HANDLE_INVALID;
    static bool releaseNeeded = false;
    static uint32_t pressedAt = 0;
    const uint16_t handle = Bluefruit.connHandle();
    auto* connection = Bluefruit.Connection(handle);
    const bool ready = Bluefruit.connected() && connection && connection->secured() && connection->bonded();
    const uint32_t now = millis();
    if (!ready || handle != lastHandle) {
        lastHandle = ready ? handle : BLE_CONN_HANDLE_INVALID;
        releaseNeeded = false;
        buttonA.poll(digitalRead(pinA) == LOW, now, false);
        buttonB.poll(digitalRead(pinB) == LOW, now, false);
        delay(5);
        return;
    }
    if (releaseNeeded && uint32_t(now - pressedAt) >= 30 && hid.keyRelease(handle))
        releaseNeeded = false;
    const bool input = digitalRead(pinConfig) != LOW;
    const bool a = buttonA.poll(digitalRead(pinA) == LOW, now, input);
    const bool b = buttonB.poll(digitalRead(pinB) == LOW, now, input);
    // Drop overlaps rather than replaying unexpected input after a screen changes.
    if (!releaseNeeded && (a != b)) {
        const uint16_t keys = packedKeys.load();
        uint8_t report[6] = {uint8_t(a ? keys & 0xff : keys >> 8)};
        if (hid.keyboardReport(handle, 0, report)) {
            releaseNeeded = true;
            pressedAt = now;
        }
    }
    delay(5);
}
