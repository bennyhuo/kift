import SwiftUI

@main
struct KiftShowcaseApp: App {
    @StateObject private var viewModel = ShowcaseViewModel()

    var body: some Scene {
        WindowGroup {
            ContentView(viewModel: viewModel)
                .onOpenURL { url in
                    viewModel.handleDeepLink(url)
                }
        }
    }
}
