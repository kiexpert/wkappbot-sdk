import Foundation

enum UTF8Preview {
    static func make(_ data: Data, maxBytes: Int) -> String? {
        guard String(data: data, encoding: .utf8) != nil else { return nil }
        var limit = min(max(0, maxBytes), data.count)
        if limit < data.count {
            while limit > 0, data[data.index(data.startIndex, offsetBy: limit)] & 0xC0 == 0x80 {
                limit -= 1
            }
        }
        let prefix = data.prefix(limit)
        return String(decoding: prefix, as: UTF8.self) + (limit < data.count ? "\n…" : "")
    }
}
