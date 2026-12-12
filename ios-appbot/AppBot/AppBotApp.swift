import SwiftUI

@main
struct AppBotApp: App {
    init() { MCPServer.shared.start() }
    var body: some Scene {
        WindowGroup { ContentView() }
    }
}

struct ContentView: View {
    @State private var status = MCPServer.shared.statusLine
    var body: some View {
        VStack(spacing: 16) {
            Text("AppBot").font(.largeTitle).accessibilityIdentifier("title")
            Text("iPhone을 AI가 쓸 수 있게 해 주는 로컬 MCP 서버예요.").multilineTextAlignment(.center)
            Text(status).font(.footnote).accessibilityIdentifier("server-status")
        }
        .padding()
        .onReceive(Timer.publish(every: 1, on: .main, in: .common).autoconnect()) { _ in status = MCPServer.shared.statusLine }
    }
}
