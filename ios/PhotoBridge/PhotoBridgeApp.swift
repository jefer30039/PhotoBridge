import PhotoBridgeCore
import SwiftUI

@main
struct PhotoBridgeApp: App {
    private let controller = SyncController.shared
    @Environment(\.scenePhase) private var scenePhase

    init() {
        ChargingSync.register { SyncController.shared.startWhileCharging($0) }
    }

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
                if phase == .active {
                    controller.startIfDue()
                    controller.scheduleWhileCharging()
                }
            }
        }
    }
}
