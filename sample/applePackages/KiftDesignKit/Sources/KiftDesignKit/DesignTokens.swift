import Foundation
import SwiftUI

public protocol MetricFormatting {
    func formatLatency(milliseconds: Int) -> String
}

public struct CompactMetricFormatter: MetricFormatting {
    public init() {}

    public func formatLatency(milliseconds: Int) -> String {
        if milliseconds < 1_000 {
            return "\(milliseconds) ms"
        }
        let seconds = Double(milliseconds) / 1_000.0
        return String(format: "%.2f s", seconds)
    }
}

public struct KiftBadgePalette {
    public let title: String
    public let accentColor: Color

    public init(title: String, accentColor: Color) {
        self.title = title
        self.accentColor = accentColor
    }

    public static func forCategory(_ category: String) -> KiftBadgePalette {
        switch category.lowercased() {
        case "editor":
            return KiftBadgePalette(title: "Editor", accentColor: .blue)
        case "navigation":
            return KiftBadgePalette(title: "Navigation", accentColor: .indigo)
        case "debugger":
            return KiftBadgePalette(title: "Debugger", accentColor: .purple)
        default:
            return KiftBadgePalette(title: category, accentColor: .teal)
        }
    }
}
