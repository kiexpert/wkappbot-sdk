import Foundation

struct Mapping: Equatable {
    var a = 1
    var b = 2
    var valid: Bool { (0...9).contains(a) && (0...9).contains(b) && a != b }
    var data: Data { Data([1, Self.encode(a), Self.encode(b)]) }
    private static func encode(_ digit: Int) -> UInt8 { UInt8(digit == 0 ? 0x27 : 0x1d + digit) }
    init() {}
    init?(data: Data) {
        let bytes = Array(data)
        guard bytes.count == 3, bytes[0] == 1,
              (0x1e...0x27).contains(bytes[1]), (0x1e...0x27).contains(bytes[2]),
              bytes[1] != bytes[2] else { return nil }
        a = bytes[1] == 0x27 ? 0 : Int(bytes[1]) - 0x1d
        b = bytes[2] == 0x27 ? 0 : Int(bytes[2]) - 0x1d
    }
}
