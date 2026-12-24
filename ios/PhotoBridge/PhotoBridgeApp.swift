import SwiftUI

@main
struct PhotoBridgeApp: App {
    @State private var controller = SyncController()
    @Environment(\.scenePhase) private var scenePhase

    var body: some Scene {
        WindowGroup {
            NavigationStack {
                if controller.tablet == nil {
                    PairView(controller: controller)
                } else {
                    SyncView(controller: controller)
                }
            }
            .task { await controller.pairFromEnvironment() }
            .onChange(of: scenePhase, initial: true) { _, phase in
                if phase == .active { controller.startIfDue() }
            }
        }
    }
}
