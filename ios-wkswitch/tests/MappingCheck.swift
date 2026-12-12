import Foundation

@main struct MappingCheck {
    static func main() {
        precondition(Mapping().data == Data([1, 0x1e, 0x1f]))
        precondition(Mapping(data: Data([1, 0x27, 0x22]))?.a == 0)
        for expected in [[2, 0x1e, 0x1f], [1, 0x1f, 0x1f], [1, 0x20, 0x28], [1, 0x1e]] {
            precondition(Mapping(data: Data(expected.map(UInt8.init))) == nil)
        }
        for a in 0...9 {
            for b in 0...9 where a != b {
                var mapping = Mapping()
                mapping.a = a
                mapping.b = b
                precondition(Mapping(data: mapping.data) == mapping)
            }
        }
    }
}
