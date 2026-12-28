import Foundation

/// Pure transport codec for an already-authorized, isolated preview seat.
/// This does not connect to a gateway, provision keys, authorize OAuth, or register phone-control tools.
struct BridgeMCPPreview {
    private struct Frame: Decodable {
        let type: String
        let id: String
        let method: String
        let path: String
        let headers: [String: String]
        let body: String
    }

    private struct Reply: Encodable {
        let type = "http_response"
        let id: String
        let status: Int
        let headers = ["content-type": "application/json", "cache-control": "no-store"]
        let body: String
    }

    static let maxBodyBytes = 1_048_576
    private static let protocolVersions = ["2024-11-05", "2025-03-26", "2025-06-18",
                                           "2025-11-25", "2026-07-28"]

    /// The caller supplies credential validation so an isolated fixture never needs a production key.
    static func response(to data: Data, authorize: (String) -> Bool) -> Data? {
        guard data.count <= maxBodyBytes * 2,
              let frame = try? JSONDecoder().decode(Frame.self, from: data),
              frame.type == "http_request", UUID(uuidString: frame.id) != nil else { return nil }

        func send(_ status: Int, _ object: [String: Any]? = nil) -> Data? {
            guard let object else {
                return try? JSONEncoder().encode(Reply(id: frame.id, status: status, body: ""))
            }
            guard let body = try? JSONSerialization.data(withJSONObject: object),
                  body.count <= maxBodyBytes else { return nil }
            return try? JSONEncoder().encode(Reply(id: frame.id, status: status,
                                                    body: String(decoding: body, as: UTF8.self)))
        }

        guard frame.path == "/mcp", frame.method == "POST" else { return send(404, ["error": "not_found"]) }
        guard frame.body.utf8.count <= maxBodyBytes else { return send(413, ["error": "body_too_large"]) }
        let authHeaders = frame.headers.filter { $0.key.lowercased() == "authorization" }
        // A duplicate with different casing is ambiguous, not a choice of credential.
        guard authHeaders.count == 1, let auth = authHeaders.values.first, authorize(auth) else {
            return send(401, ["error": "unauthorized"])
        }
        guard let req = (try? JSONSerialization.jsonObject(with: Data(frame.body.utf8))) as? [String: Any],
              req["jsonrpc"] as? String == "2.0", let method = req["method"] as? String else {
            return send(400, ["error": "invalid_request"])
        }
        // Notifications are accepted without dispatch or a JSON response.
        guard let id = req["id"] else { return send(202) }
        guard id is NSNumber || id is String else {
            return send(400, ["error": "request_id_required"])
        }
        let result: [String: Any]
        switch method {
        case "initialize":
            let params = req["params"] as? [String: Any]
            let offered = params?["protocolVersion"] as? String ?? ""
            let protocolVersion = protocolVersions.contains(offered) ? offered : "2025-11-25"
            result = ["protocolVersion": protocolVersion,
                      "serverInfo": ["name": "wkappbot-ios-preview", "version": "0.1.0"],
                      "capabilities": ["tools": [String: String]()]]
        case "ping":
            result = [:]
        case "tools/list":
            result = ["tools": [] as [String]]
        default:
            return send(200, ["jsonrpc": "2.0", "id": id,
                              "error": ["code": -32601, "message": "Method not available in preview"]])
        }
        return send(200, ["jsonrpc": "2.0", "id": id, "result": result])
    }
}
