import PhotoBridgeCore
import SwiftUI

struct SyncView: View {
    let controller: SyncController
    @State private var confirmForget = false
    @State private var freeingSpace = false

    var body: some View {
        ScrollView {
            VStack(spacing: 24) {
                Image(systemName: symbol)
                    .font(.system(size: 64))
                    .foregroundStyle(tint)
                    .contentTransition(.symbolEffect(.replace))
                    .accessibilityHidden(true)

                VStack(spacing: 8) {
                    Text(title).font(.title.bold())
                    if let detail {
                        Text(detail).foregroundStyle(.secondary)
                    }
                }
                .multilineTextAlignment(.center)

                if case .syncing(let progress) = controller.phase {
                    SyncProgressView(progress: progress)
                }

                if controller.isRunning && !controller.continuesInBackground && controller.phase != .connecting {
                    Label("Deja PhotoBridge abierta. Si sales, el envío se corta a los 30 segundos.", systemImage: "iphone")
                        .font(.callout)
                }
                if controller.limitedAccess {
                    Label("Solo se envían las fotos que elegiste. Para enviar todas, dale acceso completo en Ajustes.", systemImage: "photo.badge.exclamationmark")
                        .font(.callout)
                }
            }
            .padding(24)
            .frame(maxWidth: .infinity)

            VStack(alignment: .leading, spacing: 8) {
                if controller.syncsWhileCharging { Label(chargingText, systemImage: "bolt.fill") }
                if controller.wantsBattery { Label(batteryText, systemImage: "battery.75percent") }
                if let last = controller.lastShortcut {
                    Label(summary(of: last, "Con Atajos"), systemImage: "gearshape.arrow.triangle.2.circlepath")
                }
            }
            .font(.footnote)
            .foregroundStyle(.secondary)
            .padding(.horizontal, 24)
        }
        .defaultScrollAnchor(.center, for: .alignment)
        .safeAreaInset(edge: .bottom) {
            Group {
                if controller.isRunning {
                    Button(action: controller.cancel) { Text("Detener").frame(maxWidth: .infinity) }
                        .buttonStyle(.glass)
                } else {
                    Button(action: controller.start) { Text("Sincronizar").frame(maxWidth: .infinity) }
                        .buttonStyle(.glassProminent)
                }
            }
            .controlSize(.extraLarge)
            .padding(24)
        }
        .navigationTitle(controller.tablet?.name ?? "")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            Menu("Opciones", systemImage: "ellipsis") {
                Button("Revisar todas las fotos", systemImage: "arrow.clockwise", action: controller.checkEverything)
                    .disabled(controller.isRunning)
                if AutomaticSync.battery.isAvailable {
                    Toggle(isOn: Binding(get: { controller.wantsBattery }, set: controller.setBattery)) {
                        Label("Enviar también sin cargador", systemImage: "battery.75percent")
                        Text("Gasta algo de batería")
                    }
                }
                Toggle(isOn: Binding(get: { controller.syncsAway }, set: controller.setAway)) {
                    Label("Enviar fuera de casa", systemImage: "globe")
                    Text(controller.tablet?.remote == nil
                        ? "Enciende Tailscale en los dos y sincroniza una vez en casa"
                        : "Con Tailscale encendido en los dos")
                }
                if controller.syncsAway {
                    Toggle(isOn: Binding(get: { controller.usesCellular }, set: controller.setCellular)) {
                        Label("Fuera de casa, usar datos móviles", systemImage: "antenna.radiowaves.left.and.right")
                    }
                }
                Button("Liberar espacio", systemImage: "externaldrive.badge.minus") { freeingSpace = true }
                    .disabled(controller.isRunning)
                Button("Olvidar esta tablet", systemImage: "trash", role: .destructive) { confirmForget = true }
                Section { Text("Versión \(Self.version)") }
            }
        }
        .sheet(isPresented: $freeingSpace) { FreeSpaceView(controller: controller) }
        #if DEBUG
        .task { freeingSpace = ProcessInfo.processInfo.environment["PB_FREE"] != nil }
        #endif
        .confirmationDialog("¿Olvidar esta tablet?", isPresented: $confirmForget, titleVisibility: .visible) {
            Button("Olvidar", role: .destructive, action: controller.forgetTablet)
        } message: {
            Text("Las fotos que ya están en la tablet no se borran.")
        }
    }

    private static let version = Bundle.main.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String ?? ""

    private var symbol: String {
        switch controller.phase {
        case .idle: "photo.on.rectangle.angled"
        case .connecting, .syncing: "arrow.up.circle"
        case .finished(let result): result.failedFiles == 0 ? "checkmark.circle.fill" : "exclamationmark.circle"
        case .interrupted: "pause.circle"
        case .failed: "exclamationmark.triangle"
        }
    }

    private var tint: Color {
        switch controller.phase {
        case .finished(let result): result.failedFiles == 0 ? .green : .orange
        case .failed, .interrupted: .orange
        default: .accentColor
        }
    }

    private var title: String {
        switch controller.phase {
        case .idle: "Listo para sincronizar"
        case .connecting: "Buscando la tablet…"
        case .syncing: "Enviando fotos"
        case .finished(let result): result.failedFiles == 0 ? "Todo está en la tablet" : "Faltaron algunas"
        case .interrupted: "Envío en pausa"
        case .failed: "No se pudo sincronizar"
        }
    }

    private var detail: String? {
        switch controller.phase {
        case .idle:
            controller.lastSync.map { "Última vez: \($0.formatted(.relative(presentation: .named)))" }
        case .connecting, .syncing:
            nil
        case .finished(let result):
            if result.failedFiles > 0 {
                "\(files(result.failedFiles)) sin enviar. Se vuelve a intentar la próxima vez."
            } else if result.sentFiles == 0 {
                "No había nada nuevo."
            } else {
                "\(files(result.sentFiles)) en esta sincronización."
            }
        case .interrupted: "Se cortó al salir de la app. Lo enviado ya está a salvo."
        case .failed(let reason): reason
        }
    }

    private var chargingText: String {
        guard let last = controller.lastAutomatic else {
            return "También se envía solo mientras el iPhone carga, casi siempre de noche."
        }
        return summary(of: last, "Mientras cargaba")
    }

    private var batteryText: String {
        guard controller.syncsOnBattery else {
            return "iOS no permite enviar sin cargador. Revisa «Actualización en segundo plano» en Ajustes."
        }
        guard let last = controller.lastOnBattery else {
            return "Sin cargador, cuando iOS lo permita. Deja PhotoBridge encendida en la tablet."
        }
        return summary(of: last, "Sin cargador")
    }

    private func summary(of last: SyncController.AutomaticRun, _ situation: String) -> String {
        let when = last.date.formatted(.relative(presentation: .named))
        if let problem = last.problem { return "\(situation), \(when): \(problem)" }
        return "\(situation), \(when): \(last.sentFiles == 0 ? "nada nuevo" : files(last.sentFiles))."
    }

    private func files(_ count: Int) -> String { count == 1 ? "1 archivo" : "\(count) archivos" }
}

private struct SyncProgressView: View {
    let progress: SyncProgress

    var body: some View {
        VStack(spacing: 8) {
            ProgressView(value: progress.fraction)
            HStack {
                Text("\(progress.checkedAssets) de \(progress.totalAssets)")
                Spacer()
                if let file = progress.currentFile { Text(file).lineLimit(1).truncationMode(.middle) }
            }
            .font(.footnote.monospacedDigit())
            .foregroundStyle(.secondary)
        }
        .accessibilityElement(children: .combine)
    }
}
