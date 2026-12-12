import Foundation

var failures = 0
func check(_ name: String, _ ok: Bool, _ detail: String = "") {
    print("\(ok ? "PASS" : "FAIL"): \(name) \(detail)")
    if !ok { failures += 1 }
}
let rows = Parity.rows
let families = rows.compactMap { $0["family"] as? String }
check("parity has one row per desktop family", families == ["a11y", "file", "skill", "speak", "screenshot", "clipboard", "notification", "app launch", "intent", "settings", "background"], "\(families)")
for r in rows {
    let f = r["family"] as? String ?? "?"
    let st = r["status"] as? String ?? ""
    let reason = r["reason"] as? String ?? ""
    check("\(f): status is full, partial or none", ["full", "partial", "none"].contains(st))
    check("\(f): every gap states its reason", st == "full" || reason.count >= 20, "reason=\(reason.count) chars")
}
check("full rows list at least one tool", rows.filter { ($0["status"] as? String) == "full" }.allSatisfy { (($0["tools"] as? [String]) ?? []).count > 0 })
print(failures == 0 ? "RESULT parity \(rows.count) rows OK" : "RESULT parity FAILED \(failures)")
exit(failures == 0 ? 0 : 1)
