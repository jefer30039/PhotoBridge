import PhotoBridgeCore
import SwiftUI

/// Borra del iPhone lo que ya llegó a la tablet.
struct FreeSpaceView: View {
    let controller: SyncController
    @Environment(\.dismiss) private var dismiss
    @State private var age = Age.month
    @State private var phase = Phase.searching
    @State private var search = 0
    /// Apagado de entrada: puede que no quede otra copia.
    @State private var includesUnconfirmed = false

    enum Age: String, CaseIterable, Identifiable {
        case month = "1 mes", halfYear = "6 meses", year = "1 año"
        var id: Self { self }

        var limit: Date {
            let months = switch self { case .month: -1; case .halfYear: -6; case .year: -12 }
            return Calendar.current.date(byAdding: .month, value: months, to: .now) ?? .distantPast
        }
    }

    enum Phase: Equatable {
        case searching
        case found(Removable)
        case deleting(Removable)
        case done(Int)
        case failed(String)
    }

    var body: some View {
        NavigationStack {
            Form {
                Section {
                    Picker("Más antiguas de", selection: $age) {
                        ForEach(Age.allCases) { Text($0.rawValue).tag($0) }
                    }
                    .disabled(isDeleting)
                    result
                } footer: {
                    Text("Solo cuenta lo que llegó a la tablet hace al menos un día. Las favoritas no se borran.")
                }

                if case .found(let removable) = phase, !removable.unconfirmed.assetIDs.isEmpty {
                    Section {
                        Toggle("Incluir las que ya no están en la tablet", isOn: $includesUnconfirmed)
                        summary(removable.unconfirmed)
                    } footer: {
                        Label("No se pudo comprobar que estas fotos sigan en Android. Llegaron, pero ya no están en su galería. Si tampoco están en Google Fotos, las perderás.", systemImage: "exclamationmark.triangle.fill")
                            .foregroundStyle(.orange)
                    }
                }

                if case .found(let removable) = phase, !selection(of: removable).isEmpty {
                    Section("Antes de borrar") {
                        Label("Abre Google Fotos y comprueba que tus fotos están ahí. PhotoBridge no puede saberlo.", systemImage: "checkmark.icloud")
                        Label("Las capturas van a la carpeta «iPhone Capturas». Google Fotos solo las guarda si activas esa carpeta.", systemImage: "camera.viewfinder")
                        Label("Si usas iCloud Fotos, también se borran de iCloud.", systemImage: "icloud")
                        Label("Quedan 30 días en «Eliminado», salvo que tu iCloud esté lleno: entonces no se pueden recuperar.", systemImage: "trash")
                        Label("Los retratos y lo editado se guardaron como se ven. No podrás deshacer esos cambios.", systemImage: "slider.horizontal.3")
                    }
                    .font(.callout)

                    Section {
                        Button("Borrar \(items(selection(of: removable).count)) del iPhone", role: .destructive) { delete(removable) }
                            .frame(maxWidth: .infinity)
                    }
                }
            }
            .navigationTitle("Liberar espacio")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .confirmationAction) {
                    Button("Cerrar", systemImage: "xmark") { dismiss() }.disabled(isDeleting)
                }
            }
            .interactiveDismissDisabled(isDeleting)
            .task(id: "\(age.rawValue) \(search)") { await find() }
        }
    }

    @ViewBuilder private var result: some View {
        switch phase {
        case .searching:
            HStack(spacing: 12) {
                ProgressView()
                Text("Preguntando a la tablet…")
            }
        case .found(let removable) where removable == Removable():
            Text("No hay nada que se pueda borrar todavía.")
        case .found(let removable), .deleting(let removable):
            VStack(alignment: .leading, spacing: 4) {
                summary(removable.confirmed)
                Text("Comprobadas: siguen completas en la tablet.").font(.footnote).foregroundStyle(.secondary)
            }
        case .done(let count):
            Label("\(items(count)) menos en el iPhone", systemImage: "checkmark.circle.fill")
        case .failed(let reason):
            Text(reason)
            Button("Reintentar") { search += 1 }
        }
    }

    private func summary(_ group: Removable.Group) -> some View {
        LabeledContent(items(group.assetIDs.count), value: group.bytes.formatted(.byteCount(style: .file)))
    }

    private func selection(of removable: Removable) -> [String] {
        removable.confirmed.assetIDs + (includesUnconfirmed ? removable.unconfirmed.assetIDs : [])
    }

    private var isDeleting: Bool {
        if case .deleting = phase { true } else { false }
    }

    private func find() async {
        phase = .searching
        includesUnconfirmed = false
        do {
            let found = try await controller.findRemovable(takenBefore: age.limit)
            if !Task.isCancelled { phase = .found(found) }
        } catch {
            if !Task.isCancelled { phase = .failed(error.localizedDescription) }
        }
    }

    private func delete(_ shown: Removable) {
        let assetIDs = selection(of: shown)
        phase = .deleting(shown)
        Task {
            do {
                // La pantalla pudo quedarse abierta: si algo cambió, se enseña otra vez antes de borrar.
                let current = Set(selection(of: try await controller.findRemovable(takenBefore: age.limit)))
                guard current.isSuperset(of: assetIDs) else { return search += 1 }
                phase = try await SpaceCleaner.delete(assetIDs) ? .done(assetIDs.count) : .found(shown)
            } catch {
                phase = .failed(error.localizedDescription)
            }
        }
    }

    private func items(_ count: Int) -> String { count == 1 ? "1 foto o video" : "\(count.formatted()) fotos y videos" }
}
