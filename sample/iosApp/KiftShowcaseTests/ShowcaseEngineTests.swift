import XCTest
import KiftShared
@testable import KiftShowcase

final class ShowcaseEngineTests: XCTestCase {
    func testCreateDefaultSnapshot() {
        let snapshot = ShowcaseEngineKt.createDefaultSnapshot()
        XCTAssertEqual(snapshot.buildNumber, 202612)
        XCTAssertEqual(snapshot.highlights.count, 5)
        XCTAssertEqual(snapshot.verifiedCount(), 5)
    }

    func testEvaluateDiagnosticsFilter() {
        let snapshot = ShowcaseEngineKt.createDefaultSnapshot()
        let debuggerItems = ShowcaseEngineKt.evaluateDiagnostics(snapshot: snapshot, categoryFilter: "Debugger")
        XCTAssertEqual(debuggerItems.count, 2)
        XCTAssertTrue(debuggerItems.allSatisfy { $0.category == "Debugger" })
    }

    func testTelemetryBridgeRoundTrip() {
        let session = NativeTelemetrySession()
        let ts = session.recordLaunchCheckpoint(label: "xctest_probe")
        XCTAssertGreaterThan(ts, 0)
        XCTAssertTrue(session.lastRecordedEvent().contains("xctest_probe"))
    }

    func testOptionalFailureFlag() {
        if ProcessInfo.processInfo.environment["KIFT_E2E_FORCE_FAIL"] == "1" {
            XCTFail("Intentional E2E failure assertion for test tree verification")
        }
    }
}
