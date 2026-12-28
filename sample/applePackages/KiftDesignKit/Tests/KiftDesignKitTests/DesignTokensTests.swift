import XCTest
@testable import KiftDesignKit

final class DesignTokensTests: XCTestCase {
    func testCompactMetricFormatterFormatsMillisAndSeconds() {
        let formatter = CompactMetricFormatter()
        XCTAssertEqual(formatter.formatLatency(milliseconds: 12), "12 ms")
        XCTAssertEqual(formatter.formatLatency(milliseconds: 1500), "1.50 s")
    }
}
