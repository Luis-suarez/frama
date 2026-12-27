#if os(tvOS)
import FramaCoreKit
import SwiftUI

/// Reserved tvOS 17+ thin shell.
/// Per architectural spec (`docs/specs/apple-native-spec.md`), full tvOS Focus Engine & HDR/DV/AFR
/// playback UI is gated on physical Apple TV 4K hardware verification and intentionally not premature-expanded.
@main
struct FramaTVStubApp: App {
    var body: some Scene {
        WindowGroup {
            VStack(spacing: 12) {
                Text("Frama tvOS Core Bridge Ready")
                    .font(.headline)
                Text("Rust Core v\(coreVersion())")
                    .font(.subheadline)
            }
        }
    }
}
#endif
