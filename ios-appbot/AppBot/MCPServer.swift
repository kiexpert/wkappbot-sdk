import Foundation
import Network
import UIKit

/// A small MCP server on the loopback interface only (127.0.0.1): GET /health and POST /mcp (JSON-RPC 2.0).
/// It answers what iOS answers; it adds no refusal of its own.
final class MCPServer {
    static let shared = MCPServer()
    private let queue = DispatchQueue(label: "kr.kivilab.appbot.mcp")
    private var listener: NWListener?
    private(set) var statusLine = "MCP server starting"
    let port: UInt16 = {
        if let s = ProcessInfo.processInfo.environment["APPBOT_PORT"], let p = UInt16(s) { return p }
        return 8765
    }()

    func start() {
        guard listener == nil else { return }
        do {
            let params = NWParameters.tcp
            params.requiredLocalEndpoint = NWEndpoint.hostPort(host: "127.0.0.1", port: NWEndpoint.Port(rawValue: port)!)
            params.allowLocalEndpointReuse = true
            let l = try NWListener(using: params)
            l.newConnectionHandler = { [weak self] c in self?.accept(c) }
            l.stateUpdateHandler = { [weak self] st in
                switch st {
                case .ready: self?.statusLine = "MCP 127.0.0.1:\(self?.port ?? 0) ready"
                case .failed(let e): self?.statusLine = "MCP server failed: \(e)"
                default: break
                }
            }
            l.start(queue: queue)
            listener = l
        } catch {
            statusLine = "MCP server could not start: \(error)"
        }
    }

    private func accept(_ c: NWConnection) {
        c.start(queue: queue)
        receive(c, Data())
    }

    private func receive(_ c: NWConnection, _ buf: Data) {
        c.receive(minimumIncompleteLength: 1, maximumLength: 1 << 20) { [weak self] data, _, done, err in
            guard let self else { return }
            var b = buf
            if let d = data { b.append(d) }
            if let req = HTTPRequest.parse(b) { self.route(req, c); return }
            if done || err != nil { c.cancel(); return }
            self.receive(c, b)
        }
    }

    private func send(_ c: NWConnection, _ status: Int, _ body: Data) {
        let head = "HTTP/1.1 \(status) \(status == 200 ? "OK" : status == 202 ? "Accepted" : "Error")\r\nContent-Type: application/json\r\nContent-Length: \(body.count)\r\nConnection: close\r\n\r\n"
        var out = Data(head.utf8); out.append(body)
        c.send(content: out, completion: .contentProcessed { _ in c.cancel() })
    }

    private func json(_ obj: Any) -> Data {
        (try? JSONSerialization.data(withJSONObject: obj, options: [.sortedKeys])) ?? Data("{}".utf8)
    }

    private func route(_ req: HTTPRequest, _ c: NWConnection) {
        if req.method == "GET" && req.path == "/health" {
            DispatchQueue.main.async {
                let h: [String: Any] = ["ok": true, "app": "AppBot", "platform": "ios", "version": Tools.appVersion,
                                        "os": UIDevice.current.systemVersion, "server": "127.0.0.1:\(self.port)"]
                self.send(c, 200, self.json(h))
            }
            return
        }
        guard req.method == "POST" && (req.path == "/mcp" || req.path == "/"),
              let msg = (try? JSONSerialization.jsonObject(with: req.body)) as? [String: Any],
              let method = msg["method"] as? String else {
            send(c, 404, json(["error": "not_found", "message": "GET /health or POST /mcp (JSON-RPC 2.0)"]))
            return
        }
        let id = msg["id"] ?? NSNull()
        func reply(_ result: Any) { self.send(c, 200, self.json(["jsonrpc": "2.0", "id": id, "result": result])) }
        switch method {
        case "initialize":
            reply(["protocolVersion": "2025-03-26", "capabilities": ["tools": [String: Any]()],
                   "serverInfo": ["name": "wkappbot-ios", "version": Tools.appVersion]])
        case "notifications/initialized":
            send(c, 202, Data())
        case "tools/list":
            reply(["tools": Tools.list, "_meta": ["wkappbot/parity": Parity.rows]])
        case "tools/call":
            let params = msg["params"] as? [String: Any] ?? [:]
            let name = params["name"] as? String ?? ""
            let args = params["arguments"] as? [String: Any] ?? [:]
            DispatchQueue.main.async {
                Tools.call(name, args) { isError, payload in
                    let text = String(data: self.json(payload), encoding: .utf8) ?? "{}"
                    reply(["content": [["type": "text", "text": text]], "isError": isError])
                }
            }
        default:
            send(c, 200, json(["jsonrpc": "2.0", "id": id, "error": ["code": -32601, "message": "method not found: \(method)"]]))
        }
    }
}

struct HTTPRequest {
    let method: String, path: String, body: Data
    static func parse(_ data: Data) -> HTTPRequest? {
        guard let end = data.range(of: Data("\r\n\r\n".utf8)) else { return nil }
        let head = String(decoding: data[..<end.lowerBound], as: UTF8.self)
        let lines = head.components(separatedBy: "\r\n")
        let first = lines[0].split(separator: " ")
        guard first.count >= 2 else { return nil }
        var length = 0
        for l in lines.dropFirst() where l.lowercased().hasPrefix("content-length:") {
            length = Int(l.dropFirst("content-length:".count).trimmingCharacters(in: .whitespaces)) ?? 0
        }
        let body = data[end.upperBound...]
        if body.count < length { return nil }
        return HTTPRequest(method: String(first[0]), path: String(first[1]), body: Data(body.prefix(length)))
    }
}
