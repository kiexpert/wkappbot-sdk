import Foundation

@main
struct UTF8PreviewCheck {
    static func main() {
        let prefix = String(repeating: "a", count: 8191)
        let split = Data((prefix + "한글 🧪").utf8)
        precondition(UTF8Preview.make(split, maxBytes: 8192) == prefix + "\n…")
        precondition(UTF8Preview.make(split, maxBytes: 8194) == prefix + "한\n…")
        precondition(UTF8Preview.make(Data("🌏".utf8), maxBytes: 3) == "\n…")
        precondition(UTF8Preview.make(Data("한글".utf8), maxBytes: 6) == "한글")
        precondition(UTF8Preview.make(Data([0xC3, 0x28]), maxBytes: 12) == nil)
        print("PASS: iOS preview preserves exact UTF-8 boundaries")
    }
}
