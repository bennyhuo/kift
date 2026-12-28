import SwiftUI
import KiftShared

struct ContentView: View {
    @ObservedObject var viewModel: ShowcaseViewModel

    var body: some View {
        NavigationStack {
            List {
                Section {
                    VStack(alignment: .leading, spacing: 8) {
                        HStack {
                            Label("KMP Native Runtime", systemImage: "cpu")
                                .font(.caption.weight(.semibold))
                                .foregroundStyle(.indigo)
                            Spacer()
                            Text("Build #\(viewModel.snapshot.buildNumber)")
                                .font(.caption.monospacedDigit())
                                .padding(.horizontal, 8)
                                .padding(.vertical, 3)
                                .background(Color.indigo.opacity(0.14), in: Capsule())
                        }
                        Text(viewModel.snapshot.title)
                            .font(.title2.bold())
                        Text(viewModel.summaryLine)
                            .font(.footnote)
                            .foregroundStyle(.secondary)
                    }
                    .padding(.vertical, 4)
                }

                Section("Interactive Kift Probes") {
                    Button {
                        viewModel.runDebugProbe()
                    } label: {
                        Label("Run Kotlin/Native Debug Probe", systemImage: "ant.fill")
                    }
                    Button {
                        viewModel.emitStructuredLogs()
                    } label: {
                        Label("Emit OSLog & NSLog Telemetry", systemImage: "terminal.fill")
                    }
                    Button {
                        viewModel.syncSandboxFiles()
                    } label: {
                        Label("Sync Sandbox Binary Plists (\(viewModel.sandboxSyncedAt))", systemImage: "folder.fill")
                    }
                }

                Section("Capabilities") {
                    Picker("Category", selection: $viewModel.selectedCategory) {
                        ForEach(viewModel.categories, id: \.self) { category in
                            Text(category).tag(category)
                        }
                    }
                    .pickerStyle(.segmented)

                    ForEach(viewModel.visibleHighlights, id: \.id) { item in
                        HStack(spacing: 12) {
                            Image(systemName: item.verified ? "checkmark.seal.fill" : "clock")
                                .foregroundStyle(item.verified ? .green : .orange)
                            VStack(alignment: .leading, spacing: 2) {
                                Text(item.title)
                                    .font(.subheadline.weight(.medium))
                                Text(item.category)
                                    .font(.caption)
                                    .foregroundStyle(.secondary)
                            }
                            Spacer()
                            Text("\(item.latencyMs) ms")
                                .font(.caption.monospacedDigit())
                                .foregroundStyle(.secondary)
                        }
                    }
                }

                Section("Runtime Metrics & Bridge") {
                    ForEach(viewModel.sortedMetrics, id: \.key) { pair in
                        HStack {
                            Text(pair.key)
                                .foregroundStyle(.secondary)
                            Spacer()
                            Text(pair.value)
                                .font(.footnote.monospaced())
                        }
                    }
                    HStack {
                        Text("cinterop")
                            .foregroundStyle(.secondary)
                        Spacer()
                        Text(viewModel.lastTelemetryEvent)
                            .font(.caption.monospaced())
                            .lineLimit(1)
                    }
                    HStack {
                        Text("deepLink")
                            .foregroundStyle(.secondary)
                        Spacer()
                        Text(viewModel.lastDeepLink)
                            .font(.caption.monospaced())
                            .lineLimit(1)
                    }
                }
            }
            .navigationTitle("Kift Showcase")
        }
    }
}
