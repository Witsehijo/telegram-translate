import Foundation
import SwiftUI
import UIKit

// TransGram's settings screens. Plain SwiftUI, shown on top of whatever screen is open.

public enum TransGramSettings {
    public static func present() {
        self.show(NavigationView { SettingsView() }.navigationViewStyle(.stack))
    }

    /// Lets you pick the language your own messages in one chat are translated into before sending.
    public static func presentOutgoing(chat: Int64, chatTitle: String?, changed: @escaping () -> Void) {
        self.show(NavigationView { OutgoingView(chat: chat, chatTitle: chatTitle, changed: changed) }.navigationViewStyle(.stack))
    }

    /// A problem while sending: send as typed, try again or go back to the text.
    public static func presentSendFailure(_ message: String, sendAsTyped: @escaping () -> Void, retry: @escaping () -> Void) {
        let alert = UIAlertController(title: "Couldn't translate your message", message: message, preferredStyle: .alert)
        alert.addAction(UIAlertAction(title: "Try again", style: .default) { _ in retry() })
        alert.addAction(UIAlertAction(title: "Send as typed", style: .default) { _ in sendAsTyped() })
        alert.addAction(UIAlertAction(title: "Cancel", style: .cancel))
        self.topController()?.present(alert, animated: true)
    }

    private static func show<V: View>(_ view: V) {
        self.topController()?.present(UIHostingController(rootView: view), animated: true)
    }

    private static func topController() -> UIViewController? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        let windows = scenes.flatMap { $0.windows }.filter { !$0.isHidden && $0.rootViewController != nil }
        let window = windows.first(where: { $0.isKeyWindow && $0.windowLevel == .normal }) ?? windows.first(where: { $0.windowLevel == .normal }) ?? windows.first
        var controller = window?.rootViewController
        while let next = controller?.presentedViewController, !next.isBeingDismissed {
            controller = next
        }
        return controller
    }
}

private func providerText(_ result: Result<[TransGramResult], TransGramError>) -> String {
    switch result {
    case let .success(list):
        return "✓ " + list.map { $0.text }.joined(separator: "\n")
    case let .failure(error):
        return "✗ " + error.message
    }
}

private struct CloseButton: View {
    @Environment(\.presentationMode) private var presentationMode

    var body: some View {
        Button("Done") { self.presentationMode.wrappedValue.dismiss() }
    }
}

// MARK: - Main screen

private struct SettingsView: View {
    @State private var order = TransGramTranslator.order
    @State private var refresh = 0
    @State private var labels = TransGramTranslator.showLabels
    @State private var trivial = TransGramTranslator.skipTrivial
    @State private var cacheSize = TransGramTranslator.cacheSize

    var body: some View {
        Form {
            Section {
                ForEach(self.order, id: \.self) { service in
                    NavigationLink(destination: self.destination(service)) {
                        ServiceRow(service: service, position: self.order.firstIndex(of: service).map { $0 + 1 } ?? 0)
                    }
                }
                .onMove { from, to in
                    self.order.move(fromOffsets: from, toOffset: to)
                    TransGramTranslator.order = self.order
                }
            } header: {
                Text("Translator order")
            } footer: {
                Text("The top one is tried first. If it doesn't answer, the next one is used. Tap Edit to change the order, tap a translator to set it up or switch it off.")
            }
            .id(self.refresh)

            Section {
                Toggle("Show the translator next to the time", isOn: self.$labels)
                    .onChange(of: self.labels) { TransGramTranslator.showLabels = $0 }
                Toggle("Skip emoji, links and “ok”, “lol”…", isOn: self.$trivial)
                    .onChange(of: self.trivial) { TransGramTranslator.skipTrivial = $0 }
            } header: {
                Text("Messages")
            }

            Section {
                Button("Default order") {
                    TransGramTranslator.resetOrder()
                    self.order = TransGramTranslator.order
                }
                Button("Forget \(self.cacheSize) saved translations", role: .destructive) {
                    TransGramTranslator.clearCache()
                    self.cacheSize = TransGramTranslator.cacheSize
                }
                .disabled(self.cacheSize == 0)
            } footer: {
                Text("Translate a chat with the bar at its top. To have your own messages translated before they are sent, hold a message (or tap ••• in that bar) and choose “Translate my messages”.\n\nMessages are sent to the translator you use. API keys stay in this iPhone's Keychain.")
            }
        }
        .navigationTitle("TransGram")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarLeading) { EditButton() }
            ToolbarItem(placement: .navigationBarTrailing) { CloseButton() }
        }
        .onAppear {
            self.order = TransGramTranslator.order
            self.cacheSize = TransGramTranslator.cacheSize
            self.refresh += 1
        }
    }

    @ViewBuilder private func destination(_ service: TransGramService) -> some View {
        if service == .ai {
            AIView()
        } else {
            ServiceView(service: service)
        }
    }
}

private struct ServiceRow: View {
    let service: TransGramService
    let position: Int

    var body: some View {
        let configured = TransGramTranslator.isConfigured(self.service)
        let enabled = TransGramTranslator.isEnabled(self.service)
        HStack(spacing: 12.0) {
            Text("\(self.position)").foregroundColor(.secondary).frame(minWidth: 20.0)
            VStack(alignment: .leading, spacing: 2.0) {
                Text(self.service.name)
                Text(!enabled ? "Off" : configured ? "On" : self.service == .device ? "Needs iOS 18" : self.service == .libre ? "Needs a server address" : "Needs a key")
                    .font(.footnote)
                    .foregroundColor(enabled && configured ? .green : .secondary)
            }
        }
    }
}

// MARK: - One translator

private struct SettingField: View {
    let title: String
    let key: String
    var secret = false
    @State private var value = ""

    var body: some View {
        Group {
            if self.secret {
                SecureField(self.title, text: self.$value)
            } else {
                TextField(self.title, text: self.$value).keyboardType(.URL)
            }
        }
        .autocapitalization(.none)
        .disableAutocorrection(true)
        .onAppear { self.value = TransGramTranslator.setting(self.key) }
        .onChange(of: self.value) { value in
            if value != TransGramTranslator.setting(self.key) {
                TransGramTranslator.setSetting(self.key, value)
            }
        }
    }
}

private struct ServiceView: View {
    let service: TransGramService
    @State private var enabled = false
    @State private var testing = false
    @State private var testResult = ""

    var body: some View {
        Form {
            Section {
                Toggle("Use this translator", isOn: self.$enabled)
                    .onChange(of: self.enabled) { TransGramTranslator.setEnabled(self.service, $0) }
            } footer: {
                Text(self.service.about)
            }
            self.fields
            Section {
                Button(self.testing ? "Testing…" : "Test") {
                    self.testing = true
                    self.testResult = ""
                    TransGramTranslator.test(self.service, ["Hello, how are you?"], to: "ru") { result in
                        self.testing = false
                        self.testResult = providerText(result)
                    }
                }
                .disabled(self.testing)
                if !self.testResult.isEmpty {
                    Text(self.testResult)
                }
            } footer: {
                Text("Translates “Hello, how are you?” into Russian.")
            }
        }
        .navigationTitle(self.service.name)
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { self.enabled = TransGramTranslator.isEnabled(self.service) }
    }

    @ViewBuilder private var fields: some View {
        switch self.service {
        case .deepl:
            Section("Key") {
                SettingField(title: "DeepL API key", key: "deepl_key", secret: true)
                Link("Get a free key", destination: URL(string: "https://www.deepl.com/your-account/keys")!)
            }
        case .azure:
            Section("Key") {
                SettingField(title: "Azure Translator key", key: "azure_key", secret: true)
                SettingField(title: "Region, for example westeurope", key: "azure_region")
                Link("Open the Azure portal", destination: URL(string: "https://portal.azure.com/#create/Microsoft.CognitiveServicesTextTranslation")!)
            }
        case .gcloud:
            Section("Key") {
                SettingField(title: "Google Cloud API key", key: "gcloud_key", secret: true)
                Link("Open Google Cloud", destination: URL(string: "https://console.cloud.google.com/apis/library/translate.googleapis.com")!)
            }
        case .libre:
            Section("Server") {
                SettingField(title: "https://libretranslate.com", key: "libre_url")
                SettingField(title: "API key (if the server needs one)", key: "libre_key", secret: true)
            }
        case .lingva:
            Section("Server") {
                SettingField(title: "Own server (optional)", key: "lingva_url")
            }
        default:
            EmptyView()
        }
    }
}

// MARK: - AI

private struct AIView: View {
    @State private var enabled = false
    @State private var kind = TransGramTranslator.aiKind
    @State private var model = TransGramTranslator.aiModel
    @State private var style = TransGramTranslator.aiStyle
    @State private var context = TransGramTranslator.aiContext
    @State private var first = TransGramTranslator.order.first == .ai
    @State private var models: [String] = []
    @State private var status = ""
    @State private var busy = false

    var body: some View {
        Form {
            Section {
                Toggle("Use the AI translator", isOn: self.$enabled)
                    .onChange(of: self.enabled) { TransGramTranslator.setEnabled(.ai, $0) }
                Toggle("Try it before the others", isOn: self.$first)
                    .onChange(of: self.first) { value in
                        if value != (TransGramTranslator.order.first == .ai) {
                            TransGramTranslator.moveAI(first: value)
                        }
                    }
            } footer: {
                Text("Better with short, informal messages and slang, because it can read the chat. Slower than the others.")
            }

            Section {
                Picker("Service", selection: self.$kind) {
                    ForEach(TransGramTranslator.aiPresets, id: \.kind) { preset in
                        Text(preset.name + (preset.isFree ? " (free)" : "")).tag(preset.kind)
                    }
                }
                .onChange(of: self.kind) { value in
                    if value != TransGramTranslator.aiKind {
                        TransGramTranslator.switchAI(to: value)
                        self.model = TransGramTranslator.aiModel
                        self.models = []
                        self.status = ""
                    }
                }
                if self.kind == "custom" {
                    SettingField(title: "Address, for example https://my-server/v1", key: "ai_base")
                }
                SettingField(title: "API key", key: "ai_key", secret: true).id(self.kind)
                if let url = URL(string: TransGramTranslator.aiPreset.keyUrl), !TransGramTranslator.aiPreset.keyUrl.isEmpty {
                    Link("Get a key", destination: url).id(self.kind)
                }
            } header: {
                Text("Service")
            }

            Section {
                TextField("Model", text: self.$model)
                    .autocapitalization(.none)
                    .disableAutocorrection(true)
                    .onChange(of: self.model) { value in
                        if value != TransGramTranslator.aiModel {
                            TransGramTranslator.setSetting("ai_model", value)
                        }
                    }
                ForEach(self.shownModels, id: \.self) { name in
                    Button { self.model = name } label: {
                        HStack {
                            Text(name).foregroundColor(.primary)
                            Spacer()
                            if name == self.model {
                                Image(systemName: "checkmark")
                            }
                        }
                    }
                }
                Button("Show all models of this key") {
                    self.busy = true
                    TransGramTranslator.listAIModels { result in
                        self.busy = false
                        switch result {
                        case let .success(list):
                            self.models = list
                            self.status = ""
                        case let .failure(error):
                            self.status = "✗ " + error.message
                        }
                    }
                }
                .disabled(self.busy)
            } header: {
                Text("Model")
            }

            Section {
                Picker("Style", selection: self.$style) {
                    ForEach(TransGramTranslator.aiStyles, id: \.id) { Text($0.name).tag($0.id) }
                }
                .onChange(of: self.style) { TransGramTranslator.setSetting("ai_style", $0) }
                Stepper(self.context == 0 ? "Don't read earlier messages" : "Reads the last \(self.context) messages", value: self.$context, in: 0 ... 30, step: 5)
                    .onChange(of: self.context) { TransGramTranslator.setSetting("ai_context", "\($0)") }
            } footer: {
                Text("Earlier messages of the chat are sent along to the AI service, so it knows what a short message is about.")
            }

            Section {
                Button(self.busy ? "Wait…" : "Try it") {
                    self.busy = true
                    self.status = ""
                    TransGramTranslator.test(.ai, ["omw, be there in 5", "ngl that was hilarious"], to: "ru", context: ["Anna: where are you??", "Me: sorry, overslept"]) { result in
                        self.busy = false
                        self.status = providerText(result)
                    }
                }
                .disabled(self.busy)
                if !self.status.isEmpty {
                    Text(self.status)
                }
            } footer: {
                Text("Translates “omw, be there in 5” and “ngl that was hilarious” into Russian.")
            }
        }
        .navigationTitle("AI translator")
        .navigationBarTitleDisplayMode(.inline)
        .onAppear { self.enabled = TransGramTranslator.isEnabled(.ai) }
    }

    private var shownModels: [String] {
        return self.models.isEmpty ? TransGramTranslator.aiPreset.models : self.models
    }
}

// MARK: - Language of your own messages

private struct OutgoingView: View {
    let chat: Int64
    let chatTitle: String?
    let changed: () -> Void
    @State private var search = ""
    @Environment(\.presentationMode) private var presentationMode

    private var languages: [(code: String, name: String)] {
        let common = TransGramTranslator.commonLanguages.map { ($0, TransGramTranslator.languageName($0)) }
        let rest = TransGramTranslator.languages.filter { !TransGramTranslator.commonLanguages.contains($0) }.map { ($0, TransGramTranslator.languageName($0)) }.sorted { $0.1 < $1.1 }
        return (common + rest).filter { self.search.isEmpty || $0.1.localizedCaseInsensitiveContains(self.search) || $0.0 == self.search.lowercased() }.map { (code: $0.0, name: $0.1) }
    }

    var body: some View {
        let current = TransGramTranslator.outgoing(chat: self.chat)
        List {
            Section {
                self.row("Off (send as typed)", selected: current == nil) { self.choose(nil) }
            } footer: {
                Text("Choose a language and everything you type in \(self.chatTitle ?? "this chat") is translated into it before it is sent.")
            }
            Section {
                ForEach(self.languages, id: \.code) { language in
                    self.row(language.name, selected: current == language.code) { self.choose(language.code) }
                }
            }
        }
        .searchable(text: self.$search, placement: .navigationBarDrawer(displayMode: .always))
        .navigationTitle("Translate my messages")
        .navigationBarTitleDisplayMode(.inline)
        .toolbar {
            ToolbarItem(placement: .navigationBarTrailing) { CloseButton() }
        }
    }

    private func row(_ title: String, selected: Bool, action: @escaping () -> Void) -> some View {
        Button(action: action) {
            HStack {
                Text(title).foregroundColor(.primary)
                Spacer()
                if selected {
                    Image(systemName: "checkmark")
                }
            }
        }
    }

    private func choose(_ language: String?) {
        TransGramTranslator.setOutgoing(chat: self.chat, language: language)
        self.changed()
        self.presentationMode.wrappedValue.dismiss()
    }
}
