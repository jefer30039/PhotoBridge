import PhotoBridgeCore
import SwiftUI

struct PairView: View {
    let controller: SyncController

    @State private var found: [FoundTablet] = []
    @State private var selected: TabletAddress?
    @State private var manualAddress = ""
    @State private var code = ""
    @State private var error: String?
    @State private var isPairing = false
    @FocusState private var codeFocused: Bool

    private var address: TabletAddress? { selected ?? TabletAddress(manualAddress) }
    private var canPair: Bool { address != nil && code.count == 6 && !isPairing }

    var body: some View {
        Form {
            Section {
                Text("Abre PhotoBridge en la tablet y toca «Recibir fotos». Si no ves el código, está en su menú, en «Conectar un iPhone».")
            }

            if !found.isEmpty {
                Section("En esta red") {
                    ForEach(found) { tablet in
                        Button {
                            selected = tablet.address
                            manualAddress = ""
                            codeFocused = true
                        } label: {
                            LabeledContent {
                                if selected == tablet.address { Image(systemName: "checkmark") }
                            } label: {
                                Text(tablet.name)
                                Text(tablet.address.host)
                            }
                        }
                        .foregroundStyle(.primary)
                        .accessibilityAddTraits(selected == tablet.address ? .isSelected : [])
                    }
                }
            }

            Section(found.isEmpty ? "Dirección" : "Otra dirección") {
                TextField("192.168.1.20", text: $manualAddress)
                    .keyboardType(.numbersAndPunctuation)
                    .textInputAutocapitalization(.never)
                    .autocorrectionDisabled()
                    .onChange(of: manualAddress) { _, text in
                        if !text.isEmpty { selected = nil }
                    }
            }

            Section {
                TextField("6 dígitos", text: $code)
                    .keyboardType(.numberPad)
                    .font(.title2.monospacedDigit())
                    .focused($codeFocused)
                    .onChange(of: code) { _, text in
                        code = String(text.filter(\.isNumber).prefix(6))
                    }
            } header: {
                Text("Código")
            } footer: {
                if let error { Text(error).foregroundStyle(.red) }
            }

            Section {
                Button(action: pair) {
                    if isPairing {
                        ProgressView().frame(maxWidth: .infinity)
                    } else {
                        Text("Conectar").frame(maxWidth: .infinity)
                    }
                }
                .disabled(!canPair)
            }
        }
        .navigationTitle("Conectar la tablet")
        .task {
            for await tablets in Discovery().tablets() {
                found = tablets
                if selected == nil, manualAddress.isEmpty, tablets.count == 1 { selected = tablets[0].address }
            }
        }
    }

    private func pair() {
        guard let address else { return }
        isPairing = true
        error = nil
        Task {
            defer { isPairing = false }
            do {
                try await controller.pair(with: address, code: code)
            } catch {
                self.error = error.localizedDescription
                code = ""
            }
        }
    }
}
