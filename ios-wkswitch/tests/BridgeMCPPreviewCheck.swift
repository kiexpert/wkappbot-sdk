import Foundation

@main
struct BridgeMCPPreviewCheck {
    static func main() throws {
        let frameID = "25078134-f789-42c4-84c7-393917dfb843"
        func frame(_ method: String, token: String = "fixture-seat-a", route: String = "/mcp",
                   transportMethod: String = "POST", body: String? = nil,
                   headers: [String: String]? = nil) throws -> Data {
            try JSONSerialization.data(withJSONObject: [
                "id": frameID, "type": "http_request", "method": transportMethod, "path": route,
                "headers": headers ?? ["authorization": token],
                "body": body ?? """
                {"jsonrpc":"2.0","id":7,"method":"\(method)","params":{"protocolVersion":"2025-06-18"}}
                """
            ])
        }
        func unpackRaw(_ request: Data, seat: String = "fixture-seat-a") throws -> (Int, String) {
            let bytes = BridgeMCPPreview.response(to: request) { $0 == seat }!
            let envelope = try JSONSerialization.jsonObject(with: bytes) as! [String: Any]
            precondition(envelope["type"] as? String == "http_response")
            precondition(envelope["id"] as? String == frameID)
            let h = envelope["headers"] as? [String: String]
            precondition(h?["cache-control"] == "no-store")
            return (envelope["status"] as! Int, envelope["body"] as! String)
        }
        func unpack(_ request: Data, seat: String = "fixture-seat-a") throws -> (Int, [String: Any]) {
            let (status, body) = try unpackRaw(request, seat: seat)
            return (status, try JSONSerialization.jsonObject(with: Data(body.utf8)) as! [String: Any])
        }
        let (initialized, hello) = try unpack(frame("initialize"))
        precondition(initialized == 200 && hello["id"] as? Int == 7)
        let info = hello["result"] as! [String: Any]
        precondition(info["protocolVersion"] as? String == "2025-06-18")
        let (ping, _) = try unpack(frame("ping"))
        precondition(ping == 200)
        let (_, discovery) = try unpack(frame("tools/list"))
        precondition(((discovery["result"] as? [String: Any])?["tools"] as? [String]) == [])
        let (_, call) = try unpack(frame("tools/call"))
        precondition((call["error"] as? [String: Any])?["code"] as? Int == -32601)

        let (wrongSeat, _) = try unpack(frame("initialize"), seat: "fixture-seat-b")
        precondition(wrongSeat == 401)
        let (rightSeat, _) = try unpack(frame("initialize", token: "fixture-seat-b"), seat: "fixture-seat-b")
        precondition(rightSeat == 200)
        let (mixedCase, _) = try unpack(frame("initialize", headers: ["Authorization": "fixture-seat-a"]))
        precondition(mixedCase == 200)
        let (ambiguous, _) = try unpack(frame("initialize", headers: ["authorization": "fixture-seat-a",
                                                                    "Authorization": "fixture-seat-b"]))
        precondition(ambiguous == 401)
        let notification = #"{"jsonrpc":"2.0","method":"notifications/initialized"}"#
        let (accepted, replyBody) = try unpackRaw(frame("notifications/initialized", body: notification))
        precondition(accepted == 202 && replyBody.isEmpty)
        let (unauthorizedNotice, _) = try unpack(frame("notifications/initialized", token: "wrong", body: notification))
        precondition(unauthorizedNotice == 401)
        let nullID = #"{"jsonrpc":"2.0","id":null,"method":"ping"}"#
        let (badID, _) = try unpack(frame("ping", body: nullID))
        precondition(badID == 400)
        let (wrongPath, _) = try unpack(frame("initialize", route: "/authorize"))
        precondition(wrongPath == 404)
        let (wrongTransport, _) = try unpack(frame("initialize", transportMethod: "GET"))
        precondition(wrongTransport == 404)
        let (badJSON, _) = try unpack(frame("initialize", body: "not json"))
        precondition(badJSON == 400)
        let (tooLarge, _) = try unpack(frame("initialize", body: String(repeating: "a", count: BridgeMCPPreview.maxBodyBytes + 1)))
        precondition(tooLarge == 413)
        precondition(BridgeMCPPreview.response(to: Data("bad envelope".utf8), authorize: { _ in true }) == nil)
        print("PASS: isolated iOS MCP frame discovery, wrong-seat rejection, method isolation and byte bounds")
    }
}
