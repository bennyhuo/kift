import Testing
import KiftShared

@Suite("Kift Showcase Swift Testing Suite")
struct SwiftTestingShowcaseSuite {
    @Test("formats summary with build number and verified count")
    func formatsSummaryCorrectly() {
        let snapshot = ShowcaseEngineKt.createDefaultSnapshot()
        let summary = ShowcaseEngineKt.formatSummary(snapshot: snapshot)
        #expect(summary.contains("Kift Showcase"))
        #expect(summary.contains("5/5 verified"))
    }

    @Test("live snapshot probe reports collection counts")
    func liveSnapshotProbeReportsCounts() {
        let snapshot = ShowcaseEngineKt.createDefaultSnapshot()
        let probe = ShowcaseEngineKt.inspectLiveSnapshot(snapshot: snapshot)
        #expect(probe.contains("5 items"))
        #expect(probe.contains("4 metrics"))
    }
}
