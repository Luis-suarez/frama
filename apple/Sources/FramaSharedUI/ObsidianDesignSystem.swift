import Foundation
import FramaCoreKit
import FramaPlayerKit
import ImageIO
import SwiftUI

#if os(macOS)
import AppKit
#elseif canImport(UIKit)
import UIKit
#endif

// MARK: - Obsidian Cinema Design Tokens (100% Locked to DESIGN_SYSTEM.md)

public enum ObsidianPalette {
    /// `#070709` — Main cinema abyss canvas
    public static let bgDeep = Color(red: 0x07 / 255.0, green: 0x07 / 255.0, blue: 0x09 / 255.0)
    /// `#111116` — Sidebar / elevated modal base
    public static let bgElevated = Color(red: 0x11 / 255.0, green: 0x11 / 255.0, blue: 0x16 / 255.0)
    /// `#1A1A22` — Poster placeholder / secondary grouped cell
    public static let bgCard = Color(red: 0x1A / 255.0, green: 0x1A / 255.0, blue: 0x22 / 255.0)
    /// `#22222D` — Interactive hover / subtle surface fill
    public static let bgSurface = Color(red: 0x22 / 255.0, green: 0x22 / 255.0, blue: 0x2D / 255.0)

    /// `#FFFFFF` & `#08080A` — Primary CTA fill & text per DESIGN_SYSTEM.md (`--cta-fill` / `--cta-text`)
    public static let ctaFill = Color.white
    public static let ctaText = Color(red: 0x08 / 255.0, green: 0x08 / 255.0, blue: 0x0A / 255.0)

    /// `#F4F4F8` — Primary crisp readable foreground
    public static let textPrimary = Color(red: 0xF4 / 255.0, green: 0xF4 / 255.0, blue: 0xF8 / 255.0)
    /// `#A8A8B8` — Secondary body / metadata foreground (WCAG AA > 7.5:1 on bgDeep)
    public static let textSecondary = Color(red: 0xA8 / 255.0, green: 0xA8 / 255.0, blue: 0xB8 / 255.0)
    /// `#8E8EA0` — Tertiary caption foreground locked to DESIGN_SYSTEM.md (`--text-muted`, WCAG AA >= 5.1:1)
    public static let textMuted = Color(red: 0x8E / 255.0, green: 0x8E / 255.0, blue: 0xA0 / 255.0)

    /// `#F5C542` — Cinema amber gold (reserved strictly for star rating, progress bar & subtle active accents)
    public static let accentGold = Color(red: 0xF5 / 255.0, green: 0xC5 / 255.0, blue: 0x42 / 255.0)
    /// `#E8A938` — Warm amber secondary gradient stop
    public static let accentWarm = Color(red: 0xE8 / 255.0, green: 0xA9 / 255.0, blue: 0x38 / 255.0)
    /// `#FF5B6E` — Favorite coral-rose heart & destructive alert accent
    public static let favoriteRose = Color(red: 0xFF / 255.0, green: 0x5B / 255.0, blue: 0x6E / 255.0)
    public static let dangerRose = favoriteRose
    /// `#28B963` — Toggle switch on & healthy latency emerald
    public static let switchOn = Color(red: 0x28 / 255.0, green: 0xB9 / 255.0, blue: 0x63 / 255.0)
    public static let successEmerald = switchOn
    /// `#4ADE80` — Crisp watched checkmark mint
    public static let watchedMint = Color(red: 0x4A / 255.0, green: 0xDE / 255.0, blue: 0x80 / 255.0)

    /// Hairline specular border (`rgba(255,255,255,0.11)`)
    public static let borderHairline = Color.white.opacity(0.11)
    /// Highlighted glass border (`rgba(255,255,255,0.20)`)
    public static let borderGlassHighlight = Color.white.opacity(0.20)

    /// Server identity dot color locked to DESIGN_SYSTEM.md:
    /// `Emby #52B54B`, `Jellyfin #A47DFB`, `Plex #F0AD14`, `fnOS #5CA4FF`
    public static func serverDotColor(for kind: ServerKind) -> Color {
        switch kind {
        case .emby:
            return Color(red: 0x52 / 255.0, green: 0xB5 / 255.0, blue: 0x4B / 255.0)
        case .jellyfin:
            return Color(red: 0xA4 / 255.0, green: 0x7D / 255.0, blue: 0xFB / 255.0)
        case .plex:
            return Color(red: 0xF0 / 255.0, green: 0xAD / 255.0, blue: 0x14 / 255.0)
        case .fnOs:
            return Color(red: 0x5C / 255.0, green: 0xA4 / 255.0, blue: 0xFF / 255.0)
        }
    }

    public static func serverKindDisplayName(_ kind: ServerKind) -> String {
        switch kind {
        case .emby: return "Emby"
        case .jellyfin: return "Jellyfin"
        case .plex: return "Plex"
        case .fnOs: return "飞牛影视"
        }
    }
}

public enum ObsidianMetrics {
    /// Minimum interactive touch target mandated by Apple HIG (`44 × 44 pt`)
    public static let minTouchTarget: CGFloat = 44
    public static let posterCornerRadius: CGFloat = 12
    public static let cardCornerRadius: CGFloat = 14
    public static let floatingGlassRadius: CGFloat = 18
    public static let mobileFloatingDrawerWidth: CGFloat = 304
    public static let desktopInspectorWidth: CGFloat = 336
    public static let desktopHudDockMaxWidth: CGFloat = 780
}

// MARK: - Dual-Layer High-Luminance Text Shadow & Light-Transparent Scrims

public struct CinemaDualTextShadowModifier: ViewModifier {
    let intensity: Double

    public init(intensity: Double = 1.0) {
        self.intensity = intensity
    }

    public func body(content: Content) -> some View {
        content
            .shadow(color: Color.black.opacity(0.94 * intensity), radius: 1.5, x: 0, y: 1)
            .shadow(color: Color.black.opacity(0.76 * intensity), radius: 8.5, x: 0, y: 2)
    }
}

public extension View {
    func cinemaDualTextShadow(intensity: Double = 1.0) -> some View {
        modifier(CinemaDualTextShadowModifier(intensity: intensity))
    }

    func higTouchTarget(
        minWidth: CGFloat = ObsidianMetrics.minTouchTarget,
        minHeight: CGFloat = ObsidianMetrics.minTouchTarget
    ) -> some View {
        frame(minWidth: minWidth, minHeight: minHeight)
            .contentShape(Rectangle())
    }

    /// System-style interactive left-edge swipe-back gesture (`<= 28pt` leading edge, horizontal dominant)
    /// driven by cancellation-safe `@GestureState` so system interruptions NEVER freeze half-screen (`[C9-P1-03]`, `[B9-P3-01]`).
    func cinemaInteractiveEdgePop(
        isEnabled: Bool = true,
        identity: String? = nil,
        onPop: @escaping () -> Void
    ) -> some View {
        modifier(CinemaInteractiveEdgePopModifier(isEnabled: isEnabled, identity: identity, onPop: onPop))
    }

    /// Dynamic Type-aware scaled typography (`[B9-P1-01]`, `[C9-P1-06]`):
    /// scales smoothly with system Dynamic Type up to `maxScale` so accessibility font sizes are honored
    /// without overflowing compact HUD capsules or 304pt drawers.
    func obsidianFont(
        size: CGFloat,
        weight: Font.Weight = .regular,
        design: Font.Design = .default,
        relativeTo textStyle: Font.TextStyle = .body,
        maxScale: CGFloat = 1.38
    ) -> some View {
        modifier(
            ObsidianScaledFontModifier(
                baseSize: size,
                weight: weight,
                design: design,
                textStyle: textStyle,
                maxScale: maxScale
            )
        )
    }

    func obsidianPrimaryCTAButton() -> some View {
        buttonStyle(ObsidianPrimaryCTAButtonStyle())
    }

    func obsidianGlassButton() -> some View {
        buttonStyle(ObsidianGlassControlButtonStyle())
    }

    func obsidianRowButton() -> some View {
        buttonStyle(ObsidianListRowButtonStyle())
    }
}

public struct ObsidianScaledFontModifier: ViewModifier {
    let baseSize: CGFloat
    let weight: Font.Weight
    let design: Font.Design
    let maxScale: CGFloat
    @ScaledMetric private var scaledReference: CGFloat
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize

    public init(
        baseSize: CGFloat,
        weight: Font.Weight = .regular,
        design: Font.Design = .default,
        textStyle: Font.TextStyle = .body,
        maxScale: CGFloat = 1.38
    ) {
        self.baseSize = baseSize
        self.weight = weight
        self.design = design
        self.maxScale = max(1.0, maxScale)
        self._scaledReference = ScaledMetric(wrappedValue: 100.0, relativeTo: textStyle)
    }

    private var environmentDynamicFactor: CGFloat {
        switch dynamicTypeSize {
        case .xSmall: return 0.88
        case .small: return 0.92
        case .medium: return 0.96
        case .large: return 1.00
        case .xLarge: return 1.08
        case .xxLarge: return 1.15
        case .xxxLarge: return 1.22
        case .accessibility1: return 1.30
        case .accessibility2: return 1.34
        case .accessibility3, .accessibility4, .accessibility5: return 1.38
        @unknown default: return 1.00
        }
    }

    public func body(content: Content) -> some View {
        let metricFactor = scaledReference / 100.0
        let rawFactor = max(0.86, abs(metricFactor - 1.0) > 0.01 ? metricFactor : environmentDynamicFactor)
        let clampedFactor = min(maxScale, rawFactor)
        content.font(.system(size: (baseSize * clampedFactor).rounded(.toNearestOrEven), weight: weight, design: design))
    }
}

// MARK: - Native Tactile Press, Hover & Pointer Lift ButtonStyles (`[B9-P1-02]`)

public struct ObsidianPrimaryCTAButtonStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isHovered = false

    public init() {}

    public func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .brightness(configuration.isPressed ? -0.07 : (isHovered ? -0.025 : 0))
            .scaleEffect((configuration.isPressed && !reduceMotion) ? 0.968 : ((isHovered && !reduceMotion) ? 1.012 : 1.0))
            .animation(reduceMotion ? nil : .spring(response: 0.20, dampingFraction: 0.80), value: configuration.isPressed)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: isHovered)
            .onHover { isHovered = $0 }
            #if os(iOS)
            .hoverEffect(.lift)
            #endif
    }
}

public struct ObsidianGlassControlButtonStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isHovered = false

    public init() {}

    public func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .brightness(configuration.isPressed ? -0.04 : (isHovered ? 0.08 : 0))
            .opacity(configuration.isPressed ? 0.88 : 1.0)
            .scaleEffect((configuration.isPressed && !reduceMotion) ? 0.945 : 1.0)
            .animation(reduceMotion ? nil : .spring(response: 0.18, dampingFraction: 0.82), value: configuration.isPressed)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: isHovered)
            .onHover { isHovered = $0 }
            #if os(iOS)
            .hoverEffect(.highlight)
            #endif
    }
}

public struct ObsidianListRowButtonStyle: ButtonStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var isHovered = false

    public init() {}

    public func makeBody(configuration: Configuration) -> some View {
        configuration.label
            .background(
                RoundedRectangle(cornerRadius: 10, style: .continuous)
                    .fill(Color.white.opacity(configuration.isPressed ? 0.09 : (isHovered ? 0.045 : 0.0)))
            )
            .scaleEffect((configuration.isPressed && !reduceMotion) ? 0.992 : 1.0)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: configuration.isPressed)
            .animation(reduceMotion ? nil : .easeOut(duration: 0.14), value: isHovered)
            .onHover { isHovered = $0 }
            #if os(iOS)
            .hoverEffect(.highlight)
            #endif
    }
}

private struct CinemaInteractiveEdgePopModifier: ViewModifier {
    let isEnabled: Bool
    let identity: String?
    let onPop: () -> Void
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @GestureState private var gestureDragX: CGFloat? = nil
    @State private var commitSlideOutX: CGFloat? = nil
    @State private var didFireThresholdHaptic = false
    @State private var commitTask: Task<Void, Never>?

    func body(content: Content) -> some View {
        GeometryReader { geo in
            let width = max(320, geo.size.width)
            let commitThreshold = min(96, width * 0.24)
            let activeOffsetX = commitSlideOutX ?? (gestureDragX ?? 0)
            let isDragging = (gestureDragX != nil) || (commitSlideOutX != nil)
            let progress = min(1.0, max(0.0, activeOffsetX / width))
            let thresholdProgress = min(1.0, max(0.0, activeOffsetX / max(1, commitThreshold)))

            ZStack(alignment: .leading) {
                if activeOffsetX > 4 {
                    HStack(spacing: 4) {
                        Image(systemName: "chevron.compact.left")
                            .font(.system(size: 20, weight: .bold))
                            .foregroundStyle(
                                thresholdProgress >= 1.0
                                    ? ObsidianPalette.textPrimary
                                    : ObsidianPalette.textSecondary.opacity(Double(thresholdProgress))
                            )
                            .scaleEffect(0.85 + 0.20 * thresholdProgress)
                    }
                    .padding(.leading, min(18, max(6, activeOffsetX * 0.22)))
                    .allowsHitTesting(false)
                    .accessibilityHidden(true)
                }

                content
                    .frame(width: geo.size.width, height: geo.size.height)
                    .offset(x: activeOffsetX)
                    .shadow(
                        color: Color.black.opacity(isDragging ? Double(0.45 * (1.0 - progress)) : 0.0),
                        radius: 18,
                        x: -6,
                        y: 0
                    )
            }
            .animation(
                reduceMotion ? nil : (gestureDragX == nil && commitSlideOutX == nil ? .spring(response: 0.26, dampingFraction: 0.86) : nil),
                value: activeOffsetX
            )
            .overlay(alignment: .leading) {
                if isEnabled {
                    Color.clear
                        .frame(width: 26)
                        .frame(maxHeight: .infinity)
                        .contentShape(Rectangle())
                        .highPriorityGesture(
                            DragGesture(minimumDistance: 14, coordinateSpace: .global)
                                .updating($gestureDragX) { value, state, _ in
                                    let dx = value.translation.width
                                    let dy = value.translation.height
                                    if state == nil {
                                        guard dx > 10 && abs(dx) > abs(dy) * 1.2 else { return }
                                    }
                                    state = max(0, dx)
                                }
                                .onChanged { value in
                                    let dx = value.translation.width
                                    let crossed = dx > commitThreshold
                                    if crossed && !didFireThresholdHaptic {
                                        didFireThresholdHaptic = true
                                        #if os(iOS)
                                        UIImpactFeedbackGenerator(style: .light).impactOccurred()
                                        #endif
                                    } else if !crossed && didFireThresholdHaptic {
                                        didFireThresholdHaptic = false
                                    }
                                }
                                .onEnded { value in
                                    didFireThresholdHaptic = false
                                    let dx = value.translation.width
                                    let dy = value.translation.height
                                    guard dx > 10 && abs(dx) > abs(dy) * 1.1 else { return }
                                    let predicted = value.predictedEndTranslation.width
                                    let shouldCommit = dx > commitThreshold || predicted > 190
                                    guard shouldCommit else { return }
                                    let capturedIdentity = identity
                                    if reduceMotion {
                                        commitSlideOutX = nil
                                        onPop()
                                    } else {
                                        commitSlideOutX = max(0, dx)
                                        withAnimation(.easeOut(duration: 0.16)) {
                                            commitSlideOutX = width
                                        }
                                        commitTask?.cancel()
                                        commitTask = Task { @MainActor in
                                            try? await Task.sleep(nanoseconds: 165_000_000)
                                            guard !Task.isCancelled else { return }
                                            commitSlideOutX = nil
                                            if capturedIdentity == identity {
                                                onPop()
                                            }
                                        }
                                    }
                                }
                        )
                        .accessibilityHidden(true)
                }
            }
            .onChange(of: identity) { _, _ in
                commitTask?.cancel()
                commitSlideOutX = nil
                didFireThresholdHaptic = false
            }
            .onDisappear {
                commitTask?.cancel()
                commitSlideOutX = nil
                didFireThresholdHaptic = false
            }
        }
    }
}

public struct ObsidianSettingsSlider: View {
    @Binding public var value: Double
    public let range: ClosedRange<Double>
    public let step: Double
    public let accessibilityTitle: String
    public let valueFormatter: ((Double) -> String)?

    public init(
        value: Binding<Double>,
        in range: ClosedRange<Double>,
        step: Double = 0.05,
        accessibilityTitle: String,
        valueFormatter: ((Double) -> String)? = nil
    ) {
        self._value = value
        self.range = range
        self.step = max(0.001, step)
        self.accessibilityTitle = accessibilityTitle
        self.valueFormatter = valueFormatter
    }

    public var body: some View {
        GeometryReader { geo in
            let w = max(1, geo.size.width)
            let span = max(0.0001, range.upperBound - range.lowerBound)
            let clamped = min(range.upperBound, max(range.lowerBound, value))
            let ratio = (clamped - range.lowerBound) / span
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(Color.white.opacity(0.18))
                    .frame(height: 5)
                Capsule()
                    .fill(Color.white.opacity(0.92))
                    .frame(width: max(6, w * CGFloat(ratio)), height: 5)
                Circle()
                    .fill(Color.white)
                    .frame(width: 15, height: 15)
                    .overlay(Circle().strokeBorder(Color.black.opacity(0.32), lineWidth: 0.8))
                    .shadow(color: Color.black.opacity(0.45), radius: 2.5, x: 0, y: 1)
                    .offset(x: max(0, min(w - 15, w * CGFloat(ratio) - 7.5)))
            }
            .frame(maxHeight: .infinity)
            .contentShape(Rectangle())
            .gesture(
                DragGesture(minimumDistance: 0)
                    .onChanged { drag in
                        let r = min(1.0, max(0.0, Double(drag.location.x / w)))
                        let raw = range.lowerBound + r * span
                        let stepped = (raw / step).rounded() * step
                        value = min(range.upperBound, max(range.lowerBound, stepped))
                    }
            )
        }
        .frame(minHeight: ObsidianMetrics.minTouchTarget)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(accessibilityTitle)
        .accessibilityValue(valueFormatter?(value) ?? "\(Int((value * 100).rounded()))%")
        .accessibilityAdjustableAction { dir in
            switch dir {
            case .increment:
                value = min(range.upperBound, value + step)
            case .decrement:
                value = max(range.lowerBound, value - step)
            @unknown default:
                break
            }
        }
    }
}

/// Top edge exponential scrim (`<= 0.48` peak alpha) leaving the center 66% completely clear (`0%` mask).
public struct CinemaTopEdgeScrim: View {
    public init() {}

    public var body: some View {
        LinearGradient(
            stops: [
                .init(color: Color.black.opacity(0.48), location: 0.0),
                .init(color: Color.black.opacity(0.24), location: 0.42),
                .init(color: Color.black.opacity(0.06), location: 0.78),
                .init(color: Color.clear, location: 1.0),
            ],
            startPoint: .top,
            endPoint: .bottom
        )
        .allowsHitTesting(false)
    }
}

/// Bottom edge exponential scrim (`<= 0.58` peak alpha) leaving the center 66% completely clear (`0%` mask).
public struct CinemaBottomEdgeScrim: View {
    public init() {}

    public var body: some View {
        LinearGradient(
            stops: [
                .init(color: Color.clear, location: 0.0),
                .init(color: Color.black.opacity(0.14), location: 0.18),
                .init(color: Color.black.opacity(0.38), location: 0.52),
                .init(color: Color.black.opacity(0.58), location: 1.0),
            ],
            startPoint: .top,
            endPoint: .bottom
        )
        .allowsHitTesting(false)
    }
}

// MARK: - Liquid Glass Floating Container (True Within-Window Vibrancy on macOS + UltraThinMaterial on iOS)

#if os(macOS)
private struct MacWithinWindowVibrancyBackground: NSViewRepresentable {
    let cornerRadius: CGFloat

    func makeNSView(context: Context) -> NSVisualEffectView {
        let effect = NSVisualEffectView()
        effect.material = .popover
        effect.blendingMode = .withinWindow
        effect.state = .active
        effect.appearance = NSAppearance(named: .vibrantDark)
        effect.alphaValue = 0.56
        effect.wantsLayer = true
        effect.layer?.cornerRadius = cornerRadius
        effect.layer?.cornerCurve = .continuous
        effect.layer?.masksToBounds = true
        return effect
    }

    func updateNSView(_ nsView: NSVisualEffectView, context: Context) {
        nsView.layer?.cornerRadius = cornerRadius
        nsView.layer?.cornerCurve = .continuous
    }
}
#endif

public struct LiquidGlassPanel<Content: View>: View {
    private let cornerRadius: CGFloat
    private let padding: CGFloat
    private let tintOpacity: Double
    private let content: Content

    public init(
        cornerRadius: CGFloat = ObsidianMetrics.floatingGlassRadius,
        padding: CGFloat = 14,
        tintOpacity: Double = 0.16,
        @ViewBuilder content: () -> Content
    ) {
        self.cornerRadius = cornerRadius
        self.padding = padding
        self.tintOpacity = tintOpacity
        self.content = content()
    }

    public var body: some View {
        content
            .padding(padding)
            .background(
                ZStack {
                    #if os(macOS)
                    MacWithinWindowVibrancyBackground(cornerRadius: cornerRadius)
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .fill(Color(red: 14 / 255.0, green: 16 / 255.0, blue: 24 / 255.0).opacity(0.44 + tintOpacity * 0.35))
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .fill(
                            LinearGradient(
                                colors: [Color.white.opacity(0.09), Color.clear],
                                startPoint: .top,
                                endPoint: .center
                            )
                        )
                    #else
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .fill(.ultraThinMaterial)
                    RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                        .fill(Color(red: 14 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(tintOpacity))
                    #endif
                }
            )
            .overlay(
                RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                    .strokeBorder(
                        LinearGradient(
                            colors: [
                                Color.white.opacity(0.28),
                                Color.white.opacity(0.10),
                            ],
                            startPoint: .topLeading,
                            endPoint: .bottomTrailing
                        ),
                        lineWidth: 0.85
                    )
            )
            .shadow(color: Color.black.opacity(0.34), radius: 18, x: 0, y: 7)
    }
}

/// Reusable capsule/circle within-window vibrancy glass background (`[B7-P2-01]`):
/// guarantees authentic window-sampling blur on macOS & offscreen Retina snapshots and `.ultraThinMaterial` on iOS.
public struct LiquidGlassCapsuleBackground: View {
    private let cornerRadius: CGFloat
    private let tintOpacity: Double

    public init(cornerRadius: CGFloat = 999, tintOpacity: Double = 0.48) {
        self.cornerRadius = cornerRadius
        self.tintOpacity = tintOpacity
    }

    public var body: some View {
        ZStack {
            #if os(macOS)
            MacWithinWindowVibrancyBackground(cornerRadius: cornerRadius)
            RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                .fill(Color(red: 12 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(tintOpacity))
            #else
            RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                .fill(.ultraThinMaterial)
            RoundedRectangle(cornerRadius: cornerRadius, style: .continuous)
                .fill(Color(red: 12 / 255.0, green: 14 / 255.0, blue: 20 / 255.0).opacity(tintOpacity))
            #endif
        }
    }
}

// MARK: - Unified Obsidian Emerald Switch ToggleStyle (Right-Aligned, Focus-Independent #28B963, >= 44pt)

public struct ObsidianSwitchToggleStyle: ToggleStyle {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    public init() {}

    #if os(iOS)
    private let trackWidth: CGFloat = 51
    private let trackHeight: CGFloat = 31
    private let knobDiameter: CGFloat = 27
    #else
    private let trackWidth: CGFloat = 44
    private let trackHeight: CGFloat = 25
    private let knobDiameter: CGFloat = 21
    #endif

    public func makeBody(configuration: Configuration) -> some View {
        Button {
            if reduceMotion {
                configuration.isOn.toggle()
            } else {
                withAnimation(.spring(response: 0.22, dampingFraction: 0.84)) {
                    configuration.isOn.toggle()
                }
            }
        } label: {
            HStack(alignment: .center, spacing: 12) {
                configuration.label
                    .frame(maxWidth: .infinity, alignment: .leading)

                ZStack(alignment: configuration.isOn ? .trailing : .leading) {
                    Capsule(style: .continuous)
                        .fill(configuration.isOn ? ObsidianPalette.switchOn : Color.white.opacity(0.16))
                        .frame(width: trackWidth, height: trackHeight)
                        .overlay(
                            Capsule(style: .continuous)
                                .strokeBorder(
                                    configuration.isOn ? Color.white.opacity(0.18) : ObsidianPalette.borderHairline,
                                    lineWidth: 0.8
                                )
                        )

                    Circle()
                        .fill(Color.white)
                        .frame(width: knobDiameter, height: knobDiameter)
                        .shadow(color: Color.black.opacity(0.32), radius: 2.5, x: 0, y: 1)
                        .padding(2)
                }
            }
            .frame(minHeight: ObsidianMetrics.minTouchTarget)
            .contentShape(Rectangle())
        }
        .buttonStyle(.plain)
        .focusEffectDisabled()
        .accessibilityElement(children: .combine)
        .accessibilityValue(configuration.isOn ? "已开启" : "已关闭")
        .accessibilityAddTraits(configuration.isOn ? [.isButton, .isSelected] : [.isButton])
    }
}

// MARK: - Vector Brand Mark (Canonical assets/icons/frama-concept-c.svg Continuous Ribbon 'F' + Play Triangle) & 4-Bar Latency

public struct FramaBrandMark: View {
    private let size: CGFloat

    public init(size: CGFloat = 28) {
        self.size = size
    }

    public var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: size * 0.225, style: .continuous)
                .fill(
                    LinearGradient(
                        colors: [
                            Color(red: 0x1E / 255.0, green: 0x1D / 255.0, blue: 0x1E / 255.0),
                            Color(red: 0x12 / 255.0, green: 0x11 / 255.0, blue: 0x12 / 255.0),
                        ],
                        startPoint: .topLeading,
                        endPoint: .bottomTrailing
                    )
                )
                .overlay(
                    RoundedRectangle(cornerRadius: size * 0.225, style: .continuous)
                        .fill(
                            RadialGradient(
                                stops: [
                                    .init(color: Color(red: 1.0, green: 0x6B / 255.0, blue: 0x2B / 255.0).opacity(0.18), location: 0.0),
                                    .init(color: Color(red: 0xD9 / 255.0, green: 0x26 / 255.0, blue: 0x4E / 255.0).opacity(0.06), location: 0.6),
                                    .init(color: .clear, location: 1.0),
                                ],
                                center: UnitPoint(x: 0.53, y: 0.50),
                                startRadius: 0,
                                endRadius: size * 0.46
                            )
                        )
                )
                .overlay(
                    RoundedRectangle(cornerRadius: size * 0.225, style: .continuous)
                        .strokeBorder(Color.white.opacity(0.14), lineWidth: 0.75)
                )

            // Exact vector geometry from `assets/icons/frama-concept-c.svg` (1024x1024 coordinate space):
            // M 260 755 L 260 308 A 68 68 0 0 1 328 240 L 444 240 Q 496 240 536 273.2
            // L 777.8 473.7 Q 824 512 777.8 550.3 L 554.5 735.5 Q 496 784 496 708
            // L 496 558 Q 496 512 450 512 L 416 512
            Canvas { ctx, canvasSize in
                let sx = canvasSize.width / 1024.0
                let sy = canvasSize.height / 1024.0
                func pt(_ x: CGFloat, _ y: CGFloat) -> CGPoint {
                    CGPoint(x: x * sx, y: y * sy)
                }

                var ribbon = Path()
                ribbon.move(to: pt(260, 755))
                ribbon.addLine(to: pt(260, 308))
                ribbon.addArc(
                    center: pt(328, 308),
                    radius: 68 * min(sx, sy),
                    startAngle: .degrees(180),
                    endAngle: .degrees(270),
                    clockwise: false
                )
                ribbon.addLine(to: pt(444, 240))
                ribbon.addQuadCurve(to: pt(536, 273.2), control: pt(496, 240))
                ribbon.addLine(to: pt(777.8, 473.7))
                ribbon.addQuadCurve(to: pt(777.8, 550.3), control: pt(824, 512))
                ribbon.addLine(to: pt(554.5, 735.5))
                ribbon.addQuadCurve(to: pt(496, 708), control: pt(496, 784))
                ribbon.addLine(to: pt(496, 558))
                ribbon.addQuadCurve(to: pt(450, 512), control: pt(496, 512))
                ribbon.addLine(to: pt(416, 512))

                let strokeWidth = max(2.2, 110.0 * min(sx, sy))
                let style = StrokeStyle(lineWidth: strokeWidth, lineCap: .round, lineJoin: .round)

                // Soft elevation shadow matching SVG filter `#elev-c`
                ctx.drawLayer { layerCtx in
                    layerCtx.addFilter(.shadow(color: Color(red: 0x0D / 255.0, green: 0x05 / 255.0, blue: 0x05 / 255.0).opacity(0.55), radius: max(1.0, 18.0 * sy), x: 0, y: max(0.5, 14.0 * sy)))
                    layerCtx.stroke(
                        ribbon,
                        with: .linearGradient(
                            Gradient(stops: [
                                .init(color: Color(red: 0xFF / 255.0, green: 0xD1 / 255.0, blue: 0x66 / 255.0), location: 0.0),
                                .init(color: Color(red: 0xFF / 255.0, green: 0x8C / 255.0, blue: 0x32 / 255.0), location: 0.32),
                                .init(color: Color(red: 0xFF / 255.0, green: 0x4B / 255.0, blue: 0x3E / 255.0), location: 0.66),
                                .init(color: Color(red: 0xB9 / 255.0, green: 0x1C / 255.0, blue: 0x4A / 255.0), location: 1.0),
                            ]),
                            startPoint: pt(164, 143),
                            endPoint: pt(860, 880)
                        ),
                        style: style
                    )
                }
            }
        }
        .frame(width: size, height: size)
        .accessibilityHidden(true)
    }
}

public struct LatencySignalBarsView: View {
    public let latencyMs: Int?

    public init(latencyMs: Int?) {
        self.latencyMs = latencyMs
    }

    private var activeBars: Int {
        guard let ms = latencyMs else { return 0 }
        if ms <= 45 { return 4 }
        if ms <= 110 { return 3 }
        if ms <= 240 { return 2 }
        return 1
    }

    private var barColor: Color {
        guard let ms = latencyMs else { return ObsidianPalette.textMuted.opacity(0.45) }
        if ms <= 110 { return ObsidianPalette.successEmerald }
        if ms <= 240 { return ObsidianPalette.accentGold }
        return ObsidianPalette.dangerRose
    }

    private var accessibilityDescription: String {
        guard let ms = latencyMs else { return "线路未测速" }
        if ms <= 45 { return "线路极佳，延迟 \(ms) 毫秒" }
        if ms <= 110 { return "线路良好，延迟 \(ms) 毫秒" }
        if ms <= 240 { return "线路一般，延迟 \(ms) 毫秒" }
        return "线路较慢，延迟 \(ms) 毫秒"
    }

    public var body: some View {
        HStack(alignment: .bottom, spacing: 2.5) {
            ForEach(1...4, id: \.self) { index in
                RoundedRectangle(cornerRadius: 1.2, style: .continuous)
                    .fill(index <= activeBars ? barColor : Color.white.opacity(0.16))
                    .frame(width: 3.2, height: CGFloat(4 + index * 3))
            }
        }
        .frame(height: 17)
        .accessibilityElement(children: .ignore)
        .accessibilityLabel(accessibilityDescription)
    }
}

// MARK: - Bundled + Origin-Safe Remote Artwork Renderer

public enum SyntheticArtworkPreset: String, Sendable, Equatable {
    case extremeSunsetSnow = "synthetic://sunset-snow-hdr"
    case deepSpaceObservatory = "synthetic://deep-space-observatory"
    case kidsMeadowAdventure = "synthetic://kids-meadow-adventure"
    case midnightJazzHarbor = "synthetic://midnight-jazz-harbor"
    case alpineGlacierExpress = "synthetic://alpine-glacier-express"
}

public struct FramaArtworkView: View {
    public let artworkSource: String?
    public let role: FramaImageScaleRole
    public let authContext: ServerAuthContext?
    public let expectedServerID: String?
    public let fallbackTitle: String
    public let focalAlignment: Alignment
    /// Optional vertical focal ratio in source image (`0.0` = top, `0.5` = center, `1.0` = bottom).
    /// When set on widescreen Hero containers displaying portrait poster fallbacks, aligns the upper-third
    /// visual landmark (`~0.28`) cleanly into the upper golden viewport with zero letterbox gaps.
    public let focalVerticalUnit: CGFloat?

    #if os(macOS)
    @State private var decodedRemoteImage: NSImage?
    #elseif canImport(UIKit)
    @State private var decodedRemoteImage: UIImage?
    #endif
    @State private var loadFailed = false

    private var remoteArtworkCacheKey: String {
        "\(role.maxWidth)|\(expectedServerID ?? authContext?.serverId ?? "anon")|\(artworkSource ?? "")"
    }

    public init(
        artworkSource: String?,
        role: FramaImageScaleRole,
        authContext: ServerAuthContext? = nil,
        expectedServerID: String? = nil,
        fallbackTitle: String = "",
        focalAlignment: Alignment = .center,
        focalVerticalUnit: CGFloat? = nil
    ) {
        self.artworkSource = artworkSource
        self.role = role
        self.authContext = authContext
        self.expectedServerID = expectedServerID
        self.fallbackTitle = fallbackTitle
        self.focalAlignment = focalAlignment
        self.focalVerticalUnit = focalVerticalUnit
    }

    public var body: some View {
        GeometryReader { proxy in
            Group {
                if let source = artworkSource, let synthetic = SyntheticArtworkPreset(rawValue: source) {
                    syntheticCanvas(for: synthetic)
                } else if let source = artworkSource, source.hasPrefix("bundle://") {
                    let fileName = String(source.dropFirst("bundle://".count))
                    if let platformImage = BundledArtworkCache.shared.image(named: fileName) {
                        positionedPlatformImage(platformImage, containerSize: proxy.size)
                    } else {
                        placeholderGradient
                    }
                } else if let preCached = decodedRemoteImage ?? BundledArtworkCache.shared.cachedRemoteImage(forKey: remoteArtworkCacheKey) {
                    positionedPlatformImage(preCached, containerSize: proxy.size)
                } else {
                    placeholderGradient
                }
            }
            .frame(width: proxy.size.width, height: proxy.size.height, alignment: focalVerticalUnit == nil ? focalAlignment : .center)
            .clipped()
        }
        .task(id: remoteArtworkCacheKey) {
            let cacheKey = remoteArtworkCacheKey
            if let alreadyDecoded = BundledArtworkCache.shared.cachedRemoteImage(forKey: cacheKey) {
                decodedRemoteImage = alreadyDecoded
                loadFailed = false
                return
            }
            decodedRemoteImage = nil
            loadFailed = false
            guard let source = artworkSource,
                  source.hasPrefix("http://") || source.hasPrefix("https://")
            else {
                return
            }
            let bytes = await OriginSafeImageLoader.shared.loadImageData(
                rawURL: source,
                role: role,
                authContext: authContext,
                expectedServerID: expectedServerID
            )
            guard !Task.isCancelled else { return }
            if let bytes {
                let targetMaxPx = max(240, role.maxWidth * 2)
                let decoded = await BundledArtworkCache.shared.decodeRemoteAsync(
                    data: bytes,
                    forKey: cacheKey,
                    maxPixelSize: targetMaxPx
                )
                guard !Task.isCancelled else { return }
                if let decoded {
                    decodedRemoteImage = decoded
                } else {
                    loadFailed = true
                }
            } else {
                loadFailed = true
            }
        }
    }

    @ViewBuilder
    private func syntheticCanvas(for preset: SyntheticArtworkPreset) -> some View {
        switch preset {
        case .extremeSunsetSnow:
            Canvas { ctx, size in
                let w = size.width
                let h = size.height
                let fullRect = CGRect(origin: .zero, size: size)

                // High-luminance Arctic midnight-sun sky & sunlit snowfield (>= 0.90 luminance stress canvas)
                ctx.fill(
                    Path(fullRect),
                    with: .linearGradient(
                        Gradient(stops: [
                            .init(color: Color(red: 0.99, green: 0.97, blue: 0.91), location: 0.0),
                            .init(color: Color(red: 1.00, green: 0.91, blue: 0.72), location: 0.34),
                            .init(color: Color(red: 0.94, green: 0.97, blue: 1.00), location: 0.62),
                            .init(color: Color(red: 0.88, green: 0.94, blue: 0.99), location: 1.0),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: 0),
                        endPoint: CGPoint(x: w * 0.5, y: h)
                    )
                )

                // Svalbard midnight sun halo
                let sunCenter = CGPoint(x: w * 0.62, y: h * 0.28)
                let sunRadius = max(w, h) * 0.28
                let haloRect = CGRect(
                    x: sunCenter.x - sunRadius,
                    y: sunCenter.y - sunRadius,
                    width: sunRadius * 2,
                    height: sunRadius * 2
                )
                ctx.fill(
                    Path(ellipseIn: haloRect),
                    with: .radialGradient(
                        Gradient(colors: [
                            Color.white,
                            Color(red: 1.0, green: 0.96, blue: 0.82).opacity(0.88),
                            Color.clear,
                        ]),
                        center: sunCenter,
                        startRadius: 4,
                        endRadius: sunRadius
                    )
                )

                // Soft atmospheric mist bands & layered Svalbard glacier ranges
                var mistHorizon = Path()
                mistHorizon.addRect(CGRect(x: 0, y: h * 0.34, width: w, height: h * 0.20))
                ctx.fill(
                    mistHorizon,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color.white.opacity(0.0),
                            Color(red: 0.99, green: 0.96, blue: 0.89).opacity(0.55),
                            Color.white.opacity(0.0),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: h * 0.34),
                        endPoint: CGPoint(x: w * 0.5, y: h * 0.54)
                    )
                )

                var farRidge = Path()
                farRidge.move(to: CGPoint(x: 0, y: h * 0.57))
                farRidge.addCurve(
                    to: CGPoint(x: w * 0.36, y: h * 0.44),
                    control1: CGPoint(x: w * 0.12, y: h * 0.48),
                    control2: CGPoint(x: w * 0.25, y: h * 0.50)
                )
                farRidge.addCurve(
                    to: CGPoint(x: w * 0.74, y: h * 0.46),
                    control1: CGPoint(x: w * 0.48, y: h * 0.38),
                    control2: CGPoint(x: w * 0.61, y: h * 0.51)
                )
                farRidge.addCurve(
                    to: CGPoint(x: w, y: h * 0.53),
                    control1: CGPoint(x: w * 0.84, y: h * 0.41),
                    control2: CGPoint(x: w * 0.93, y: h * 0.49)
                )
                farRidge.addLine(to: CGPoint(x: w, y: h * 0.68))
                farRidge.addLine(to: CGPoint(x: 0, y: h * 0.68))
                farRidge.closeSubpath()
                ctx.fill(
                    farRidge,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 0.80, green: 0.87, blue: 0.95),
                            Color(red: 0.94, green: 0.97, blue: 1.00),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: h * 0.38),
                        endPoint: CGPoint(x: w * 0.5, y: h * 0.68)
                    )
                )

                var midGlacier = Path()
                midGlacier.move(to: CGPoint(x: 0, y: h * 0.63))
                midGlacier.addCurve(
                    to: CGPoint(x: w * 0.52, y: h * 0.55),
                    control1: CGPoint(x: w * 0.18, y: h * 0.56),
                    control2: CGPoint(x: w * 0.36, y: h * 0.62)
                )
                midGlacier.addCurve(
                    to: CGPoint(x: w, y: h * 0.59),
                    control1: CGPoint(x: w * 0.69, y: h * 0.49),
                    control2: CGPoint(x: w * 0.86, y: h * 0.56)
                )
                midGlacier.addLine(to: CGPoint(x: w, y: h * 0.74))
                midGlacier.addLine(to: CGPoint(x: 0, y: h * 0.74))
                midGlacier.closeSubpath()
                ctx.fill(
                    midGlacier,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 0.88, green: 0.93, blue: 0.98),
                            Color(red: 0.97, green: 0.98, blue: 1.00),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: h * 0.50),
                        endPoint: CGPoint(x: w * 0.5, y: h * 0.74)
                    )
                )

                // Sunlit snowfield & Barents sea-ice lead reflection (>= 0.90 luminance stress canvas)
                var foregroundSnow = Path()
                foregroundSnow.move(to: CGPoint(x: 0, y: h * 0.68))
                foregroundSnow.addCurve(
                    to: CGPoint(x: w, y: h * 0.64),
                    control1: CGPoint(x: w * 0.34, y: h * 0.61),
                    control2: CGPoint(x: w * 0.70, y: h * 0.71)
                )
                foregroundSnow.addLine(to: CGPoint(x: w, y: h))
                foregroundSnow.addLine(to: CGPoint(x: 0, y: h))
                foregroundSnow.closeSubpath()
                ctx.fill(
                    foregroundSnow,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 0.98, green: 0.99, blue: 1.00),
                            Color(red: 0.90, green: 0.95, blue: 0.99),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: h * 0.62),
                        endPoint: CGPoint(x: w * 0.5, y: h)
                    )
                )

                var iceLead = Path()
                iceLead.move(to: CGPoint(x: w * 0.24, y: h * 0.78))
                iceLead.addCurve(
                    to: CGPoint(x: w * 0.86, y: h * 0.72),
                    control1: CGPoint(x: w * 0.44, y: h * 0.73),
                    control2: CGPoint(x: w * 0.66, y: h * 0.77)
                )
                iceLead.addCurve(
                    to: CGPoint(x: w * 0.20, y: h * 0.83),
                    control1: CGPoint(x: w * 0.64, y: h * 0.82),
                    control2: CGPoint(x: w * 0.40, y: h * 0.80)
                )
                iceLead.closeSubpath()
                ctx.fill(
                    iceLead,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 1.00, green: 0.94, blue: 0.78).opacity(0.82),
                            Color(red: 0.78, green: 0.88, blue: 0.97).opacity(0.72),
                        ]),
                        startPoint: CGPoint(x: w * 0.62, y: h * 0.72),
                        endPoint: CGPoint(x: w * 0.24, y: h * 0.83)
                    )
                )
            }
        case .deepSpaceObservatory:
            ZStack {
                LinearGradient(
                    colors: [
                        Color(red: 0.06, green: 0.11, blue: 0.22),
                        Color(red: 0.11, green: 0.20, blue: 0.36),
                        Color(red: 0.04, green: 0.05, blue: 0.09),
                    ],
                    startPoint: .topLeading,
                    endPoint: .bottomTrailing
                )
                Circle()
                    .strokeBorder(Color.white.opacity(0.22), lineWidth: 1.2)
                    .padding(22)
            }
        case .kidsMeadowAdventure:
            LinearGradient(
                colors: [
                    Color(red: 0.18, green: 0.52, blue: 0.66),
                    Color(red: 0.26, green: 0.66, blue: 0.54),
                    Color(red: 0.92, green: 0.74, blue: 0.36),
                ],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
        case .midnightJazzHarbor:
            LinearGradient(
                colors: [
                    Color(red: 0.16, green: 0.10, blue: 0.24),
                    Color(red: 0.32, green: 0.17, blue: 0.22),
                    Color(red: 0.06, green: 0.07, blue: 0.11),
                ],
                startPoint: .top,
                endPoint: .bottom
            )
        case .alpineGlacierExpress:
            Canvas { ctx, size in
                let w = size.width
                let h = size.height
                ctx.fill(
                    Path(CGRect(origin: .zero, size: size)),
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 0.14, green: 0.27, blue: 0.42),
                            Color(red: 0.38, green: 0.58, blue: 0.74),
                            Color(red: 0.78, green: 0.88, blue: 0.96),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: 0),
                        endPoint: CGPoint(x: w * 0.5, y: h)
                    )
                )

                var snowPeaks = Path()
                snowPeaks.move(to: CGPoint(x: 0, y: h * 0.66))
                snowPeaks.addCurve(
                    to: CGPoint(x: w * 0.45, y: h * 0.32),
                    control1: CGPoint(x: w * 0.16, y: h * 0.46),
                    control2: CGPoint(x: w * 0.31, y: h * 0.40)
                )
                snowPeaks.addCurve(
                    to: CGPoint(x: w, y: h * 0.52),
                    control1: CGPoint(x: w * 0.62, y: h * 0.26),
                    control2: CGPoint(x: w * 0.82, y: h * 0.44)
                )
                snowPeaks.addLine(to: CGPoint(x: w, y: h))
                snowPeaks.addLine(to: CGPoint(x: 0, y: h))
                snowPeaks.closeSubpath()
                ctx.fill(
                    snowPeaks,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 0.93, green: 0.96, blue: 1.00),
                            Color(red: 0.54, green: 0.69, blue: 0.84),
                        ]),
                        startPoint: CGPoint(x: w * 0.48, y: h * 0.28),
                        endPoint: CGPoint(x: w * 0.48, y: h * 0.86)
                    )
                )

                var fjordWater = Path()
                fjordWater.move(to: CGPoint(x: 0, y: h * 0.72))
                fjordWater.addCurve(
                    to: CGPoint(x: w, y: h * 0.68),
                    control1: CGPoint(x: w * 0.36, y: h * 0.66),
                    control2: CGPoint(x: w * 0.72, y: h * 0.75)
                )
                fjordWater.addLine(to: CGPoint(x: w, y: h))
                fjordWater.addLine(to: CGPoint(x: 0, y: h))
                fjordWater.closeSubpath()
                ctx.fill(
                    fjordWater,
                    with: .linearGradient(
                        Gradient(colors: [
                            Color(red: 0.16, green: 0.31, blue: 0.46),
                            Color(red: 0.08, green: 0.15, blue: 0.24),
                        ]),
                        startPoint: CGPoint(x: w * 0.5, y: h * 0.68),
                        endPoint: CGPoint(x: w * 0.5, y: h)
                    )
                )
            }
        }
    }

    private var placeholderGradient: some View {
        ZStack {
            LinearGradient(
                colors: [ObsidianPalette.bgSurface, ObsidianPalette.bgCard],
                startPoint: .topLeading,
                endPoint: .bottomTrailing
            )
            VStack(spacing: 6) {
                Image(systemName: "film")
                    .font(.system(size: 20, weight: .medium))
                    .foregroundStyle(ObsidianPalette.textMuted.opacity(0.65))
                if !fallbackTitle.isEmpty {
                    Text(fallbackTitle)
                        .font(.caption.weight(.medium))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .multilineTextAlignment(.center)
                        .lineLimit(2)
                        .padding(.horizontal, 10)
                }
            }
        }
    }

    #if os(macOS)
    private func platformImageView(_ image: NSImage) -> some View {
        Image(nsImage: image)
            .resizable()
            .interpolation(.high)
            .scaledToFill()
    }

    @ViewBuilder
    private func positionedPlatformImage(_ image: NSImage, containerSize: CGSize) -> some View {
        let offsetY = computeFocalVerticalOffset(imageSize: image.size, containerSize: containerSize)
        platformImageView(image)
            .offset(y: offsetY)
    }
    #elseif canImport(UIKit)
    private func platformImageView(_ image: UIImage) -> some View {
        Image(uiImage: image)
            .resizable()
            .interpolation(.high)
            .scaledToFill()
    }

    @ViewBuilder
    private func positionedPlatformImage(_ image: UIImage, containerSize: CGSize) -> some View {
        let offsetY = computeFocalVerticalOffset(imageSize: image.size, containerSize: containerSize)
        platformImageView(image)
            .offset(y: offsetY)
    }
    #endif

    private func computeFocalVerticalOffset(imageSize: CGSize, containerSize: CGSize) -> CGFloat {
        guard let focalY = focalVerticalUnit,
              imageSize.width > 1, imageSize.height > 1,
              containerSize.width > 1, containerSize.height > 1
        else {
            return 0
        }
        let scale = max(containerSize.width / imageSize.width, containerSize.height / imageSize.height)
        let scaledH = imageSize.height * scale
        let maxOffset = max(0, (scaledH - containerSize.height) * 0.5)
        guard maxOffset > 0.5 else { return 0 }
        // Place `focalY` of source image at 32% from container top (clear above Hero title block)
        let currentFocalInContainer = (containerSize.height - scaledH) * 0.5 + focalY * scaledH
        let targetInContainer = containerSize.height * 0.32
        let desiredShift = targetInContainer - currentFocalInContainer
        return min(maxOffset, max(-maxOffset, desiredShift))
    }
}

final class BundledArtworkCache: @unchecked Sendable {
    static let shared = BundledArtworkCache()
    private let lock = NSLock()
    #if os(macOS)
    typealias DecodedImage = NSImage
    #elseif canImport(UIKit)
    typealias DecodedImage = UIImage
    #endif

    private var cache: [String: DecodedImage] = [:]
    private let remoteDecodedCache: NSCache<NSString, DecodedImage> = {
        let c = NSCache<NSString, DecodedImage>()
        c.totalCostLimit = 96 * 1024 * 1024
        c.countLimit = 320
        return c
    }()

    func cachedRemoteImage(forKey key: String) -> DecodedImage? {
        remoteDecodedCache.object(forKey: key as NSString)
    }

    func decodeRemoteAsync(data: Data, forKey key: String, maxPixelSize: Int) async -> DecodedImage? {
        if let hit = remoteDecodedCache.object(forKey: key as NSString) {
            return hit
        }
        return await withCheckedContinuation { (cont: CheckedContinuation<DecodedImage?, Never>) in
            DispatchQueue.global(qos: .userInitiated).async { [weak self] in
                let sourceOpts: [CFString: Any] = [kCGImageSourceShouldCache: false]
                let thumbOpts: [CFString: Any] = [
                    kCGImageSourceCreateThumbnailFromImageAlways: true,
                    kCGImageSourceShouldCacheImmediately: true,
                    kCGImageSourceCreateThumbnailWithTransform: true,
                    kCGImageSourceThumbnailMaxPixelSize: max(160, maxPixelSize),
                ]
                var decodedImg: DecodedImage?
                var costBytes = max(4096, data.count * 4)
                if let src = CGImageSourceCreateWithData(data as CFData, sourceOpts as CFDictionary),
                   let cgThumb = CGImageSourceCreateThumbnailAtIndex(src, 0, thumbOpts as CFDictionary)
                {
                    costBytes = max(4096, cgThumb.width * cgThumb.height * 4)
                    #if os(macOS)
                    decodedImg = NSImage(cgImage: cgThumb, size: NSSize(width: cgThumb.width, height: cgThumb.height))
                    #elseif canImport(UIKit)
                    decodedImg = UIImage(cgImage: cgThumb)
                    #endif
                } else {
                    #if os(macOS)
                    decodedImg = NSImage(data: data)
                    #elseif canImport(UIKit)
                    decodedImg = UIImage(data: data)
                    #endif
                }
                if let decodedImg {
                    self?.remoteDecodedCache.setObject(decodedImg, forKey: key as NSString, cost: costBytes)
                }
                cont.resume(returning: decodedImg)
            }
        }
    }

    func image(named fileName: String) -> DecodedImage? {
        lock.lock()
        if let existing = cache[fileName] {
            lock.unlock()
            return existing
        }
        lock.unlock()

        let base = (fileName as NSString).deletingPathExtension
        let ext = (fileName as NSString).pathExtension.isEmpty ? "jpg" : (fileName as NSString).pathExtension
        guard let url = FramaSharedResources.bundle.url(forResource: base, withExtension: ext) else {
            return nil
        }
        #if os(macOS)
        guard let img = NSImage(contentsOf: url) else { return nil }
        #elseif canImport(UIKit)
        guard let data = try? Data(contentsOf: url), let img = UIImage(data: data) else { return nil }
        #endif
        lock.lock()
        cache[fileName] = img
        lock.unlock()
        return img
    }
}

/// Sandbox-safe resource bundle locator replacing SwiftPM's `Bundle.module`, which on macOS `.app` bundles
/// only checks `Bundle.main.bundleURL` (app root) and the hardcoded build-time path (blocked by App Sandbox),
/// crashing with `SIGTRAP` when resources live in the notarization-compliant `Contents/Resources/` directory.
public enum FramaSharedResources {
    public static let bundleName = "FramaApple_FramaSharedUI.bundle"

    private final class BundleFinderToken {}

    public static func resolveResourceBundle(
        searchRoots: [URL],
        bundleName: String = FramaSharedResources.bundleName
    ) -> Bundle? {
        for root in searchRoots {
            let candidate = root.appendingPathComponent(bundleName, isDirectory: true)
            if let loaded = Bundle(url: candidate) {
                return loaded
            }
        }
        return nil
    }

    public static let bundle: Bundle = {
        let tokenBundle = Bundle(for: BundleFinderToken.self)
        var roots: [URL] = []
        if let mainRes = Bundle.main.resourceURL {
            roots.append(mainRes)
        }
        roots.append(Bundle.main.bundleURL)
        roots.append(Bundle.main.bundleURL.deletingLastPathComponent())
        if let tokenRes = tokenBundle.resourceURL {
            roots.append(tokenRes)
        }
        roots.append(tokenBundle.bundleURL)
        roots.append(tokenBundle.bundleURL.deletingLastPathComponent())
        if let resolved = resolveResourceBundle(searchRoots: roots) {
            return resolved
        }
        return tokenBundle
    }()
}
