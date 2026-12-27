#if os(iOS)
import AVFoundation
import AVKit
import FramaCoreKit
import FramaPlayerKit
import FramaSharedUI
import SwiftUI
import UIKit

// MARK: - Subtle Tactile Haptics Helper

@MainActor
enum FramaMobileHaptics {
    static func lightImpact() {
        let gen = UIImpactFeedbackGenerator(style: .light)
        gen.impactOccurred()
    }
}

// MARK: - Native AirPlay Route Picker Wrapper (Centered 0pt Hit Layer + Route Active State `[A8-P1-03]`)

struct AirPlayRoutePickerButton: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        // Keep the native `AVRoutePickerView` transparent while `CinemaPlayerViews` renders a pixel-matched
        // centered SF Symbol `airplayaudio` (30x30 portrait / 36x36 landscape) with live gold active tint!
        picker.activeTintColor = .clear
        picker.tintColor = .clear
        picker.alpha = 0.02
        picker.prioritizesVideoDevices = false
        picker.accessibilityLabel = "音频输出设备（隔空播放音频 / 蓝牙）"
        return picker
    }

    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}

    static func hasActiveExternalAudioRoute() -> Bool {
        let externalTypes: Set<AVAudioSession.Port> = [
            .airPlay,
            .bluetoothA2DP,
            .bluetoothHFP,
            .bluetoothLE,
            .HDMI,
            .carAudio,
        ]
        return AVAudioSession.sharedInstance().currentRoute.outputs.contains { externalTypes.contains($0.portType) }
    }
}

// MARK: - Camera QR Scanner for Pushing Server Config TO Living-Room Android TV

struct LivingRoomTvQRScannerSheet: View {
    @ObservedObject var coordinator: FramaAppCoordinator
    let onScannedPairURL: (String) -> Void
    @Environment(\.dismiss) private var dismiss
    @State private var manualFallbackURL: String = ""
    @State private var errorHint: String?
    @State private var cameraAuthStatus: AVAuthorizationStatus = AVCaptureDevice.authorizationStatus(for: .video)
    @State private var focusToken = UUID()
    @FocusState private var isManualFieldFocused: Bool

    var body: some View {
        NavigationStack {
            VStack(spacing: 18) {
                if cameraAuthStatus == .denied || cameraAuthStatus == .restricted {
                    VStack(spacing: 12) {
                        Image(systemName: "camera.metering.unknown")
                            .font(.system(size: 32, weight: .light))
                            .foregroundStyle(ObsidianPalette.accentGold)
                        Text("未开启相机访问权限")
                            .obsidianFont(size: 15.5, weight: .bold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text("请在系统设置中允许 Frama 访问相机以扫描客厅电视配服二维码，或直接在下方输入配服地址。")
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 16)
                        Button {
                            if let settingsURL = URL(string: UIApplication.openSettingsURLString) {
                                UIApplication.shared.open(settingsURL)
                            }
                        } label: {
                            Label("前往系统设置开启相机", systemImage: "gear")
                                .obsidianFont(size: 13, weight: .bold, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.ctaText)
                                .padding(.horizontal, 18)
                                .frame(minHeight: 44)
                                .background(ObsidianPalette.ctaFill, in: Capsule())
                        }
                        .obsidianPrimaryCTAButton()
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 300)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 18, style: .continuous)
                            .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 1.0)
                    )
                } else if cameraAuthStatus == .notDetermined {
                    // Wait for explicit authorization before creating `AVCaptureDeviceInput` to avoid black viewfinder (`[C-P2-01]`)
                    VStack(spacing: 12) {
                        ProgressView()
                            .tint(ObsidianPalette.textSecondary)
                        Text("正在请求相机访问权限…")
                            .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text("允许访问相机即可扫描客厅电视上的局域网配服二维码。")
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .multilineTextAlignment(.center)
                            .padding(.horizontal, 16)
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 300)
                    .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 18, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 18, style: .continuous)
                            .strokeBorder(ObsidianPalette.borderHairline, lineWidth: 1.0)
                    )
                } else {
                    CameraQRPreviewRepresentable { code in
                        if code.hasPrefix("http://") || code.hasPrefix("https://") {
                            FramaMobileHaptics.lightImpact()
                            onScannedPairURL(code)
                            return true
                        } else {
                            errorHint = "识别到的二维码不是客厅电视局域网配服地址，请对准配服二维码重试"
                            return false
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 300)
                    .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 18, style: .continuous)
                            .strokeBorder(Color.white.opacity(0.28), lineWidth: 1.0)
                    )
                    .accessibilityLabel("二维码扫码取景框")
                }

                Text("将取景框对准客厅电视「局域网扫码配服」页面上的二维码，即可把手机已连接的服务器一键推送至电视。")
                    .obsidianFont(size: 13.5, relativeTo: .subheadline)
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .multilineTextAlignment(.center)

                if let errorHint {
                    Text(errorHint)
                        .obsidianFont(size: 12.5, weight: .medium, relativeTo: .footnote)
                        .foregroundStyle(ObsidianPalette.dangerRose)
                }

                HStack(spacing: 10) {
                    TextField(
                        "",
                        text: $manualFallbackURL,
                        prompt: Text("例如 http://192.168.1.88:18920/pair/...").foregroundColor(ObsidianPalette.textMuted)
                    )
                        .textFieldStyle(.plain)
                        .keyboardType(.URL)
                        .textContentType(.URL)
                        .textInputAutocapitalization(.never)
                        .autocorrectionDisabled(true)
                        .obsidianFont(size: 13, design: .monospaced, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .focused($isManualFieldFocused)
                        .padding(.horizontal, 12)
                        .frame(minHeight: 44)
                        .obsidianInputFieldChrome(isFocused: isManualFieldFocused, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)

                    Button {
                        let trimmed = manualFallbackURL.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !trimmed.isEmpty else { return }
                        onScannedPairURL(trimmed)
                    } label: {
                        Text("下一步")
                            .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.ctaText)
                            .padding(.horizontal, 16)
                            .frame(minHeight: 44)
                            .background(ObsidianPalette.ctaFill, in: Capsule())
                            .contentShape(Capsule())
                    }
                    .obsidianPrimaryCTAButton()
                }

                Spacer()
            }
            .padding(20)
            .background(ObsidianPalette.bgDeep)
            .navigationTitle("扫码推送至客厅电视")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }
                }
            }
            .onAppear {
                cameraAuthStatus = AVCaptureDevice.authorizationStatus(for: .video)
                if cameraAuthStatus == .notDetermined {
                    AVCaptureDevice.requestAccess(for: .video) { _ in
                        Task { @MainActor in
                            cameraAuthStatus = AVCaptureDevice.authorizationStatus(for: .video)
                        }
                    }
                }
            }
            .onChange(of: isManualFieldFocused) { _, focused in
                coordinator.setTextFocus(focused, token: focusToken)
            }
            .onDisappear {
                coordinator.setTextFocus(false, token: focusToken)
            }
        }
        .preferredColorScheme(.dark)
    }
}

struct CameraQRPreviewRepresentable: UIViewControllerRepresentable {
    /// Returns `true` when code was accepted (halts scanning); returns `false` for invalid QR codes
    /// so scanner recovers automatically after a 1.2s cooldown instead of permanently blinding (`[C-P1-4]`).
    let onDetected: (String) -> Bool

    func makeUIViewController(context: Context) -> ScannerVC {
        let vc = ScannerVC()
        vc.onDetected = onDetected
        return vc
    }

    func updateUIViewController(_ uiViewController: ScannerVC, context: Context) {}

    final class ScannerVC: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
        var onDetected: ((String) -> Bool)?
        private let session = AVCaptureSession()
        private var previewLayer: AVCaptureVideoPreviewLayer?
        private var didEmit = false

        override func viewDidLoad() {
            super.viewDidLoad()
            view.backgroundColor = .black
            guard let device = AVCaptureDevice.default(for: .video),
                  let input = try? AVCaptureDeviceInput(device: device),
                  session.canAddInput(input)
            else {
                return
            }
            session.addInput(input)
            let output = AVCaptureMetadataOutput()
            if session.canAddOutput(output) {
                session.addOutput(output)
                output.setMetadataObjectsDelegate(self, queue: .main)
                if output.availableMetadataObjectTypes.contains(.qr) {
                    output.metadataObjectTypes = [.qr]
                }
            }
            let layer = AVCaptureVideoPreviewLayer(session: session)
            layer.videoGravity = .resizeAspectFill
            layer.frame = view.bounds
            view.layer.addSublayer(layer)
            previewLayer = layer
            DispatchQueue.global(qos: .userInitiated).async { [session] in
                session.startRunning()
            }
        }

        override func viewDidLayoutSubviews() {
            super.viewDidLayoutSubviews()
            previewLayer?.frame = view.bounds
        }

        override func viewWillDisappear(_ animated: Bool) {
            super.viewWillDisappear(animated)
            let activeSession = session
            if activeSession.isRunning {
                DispatchQueue.global(qos: .utility).async {
                    activeSession.stopRunning()
                }
            }
        }

        func metadataOutput(
            _ output: AVCaptureMetadataOutput,
            didOutput metadataObjects: [AVMetadataObject],
            from connection: AVCaptureConnection
        ) {
            guard !didEmit,
                  let readable = metadataObjects.first as? AVMetadataMachineReadableCodeObject,
                  let value = readable.stringValue
            else {
                return
            }
            didEmit = true
            let accepted = onDetected?(value) ?? true
            if !accepted {
                // Recover camera recognition after 1.2s cooldown when user accidentally scans an unrelated QR (`[C-P1-4]`)
                DispatchQueue.main.asyncAfter(deadline: .now() + 1.2) { [weak self] in
                    self?.didEmit = false
                }
            }
        }
    }
}

// MARK: - iOS / iPadOS Orientation Lock AppDelegate (Zero Auto-Bounce Fullscreen!)

final class FramaIOSAppDelegate: NSObject, UIApplicationDelegate {
    @MainActor
    static var orientationLock: UIInterfaceOrientationMask = {
        UIDevice.current.userInterfaceIdiom == .pad ? .all : .portrait
    }()

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        MainActor.assumeIsolated {
            Self.orientationLock
        }
    }

    @MainActor
    static func activeForegroundWindowScene() -> UIWindowScene? {
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        return scenes.first(where: { $0.activationState == .foregroundActive })
            ?? scenes.first(where: { $0.activationState == .foregroundInactive })
            ?? scenes.first
    }

    @MainActor
    static func applyOrientationLock(
        _ mask: UIInterfaceOrientationMask,
        preferredGeometry: UIInterfaceOrientationMask? = nil
    ) {
        orientationLock = mask
        for scene in UIApplication.shared.connectedScenes {
            guard let windowScene = scene as? UIWindowScene else { continue }
            for window in windowScene.windows {
                window.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations()
            }
            // Only force a geometry transition when `preferredGeometry` is explicitly requested (fullscreen toggle,
            // entering/leaving player, or touch-lock) — NEVER cause unwanted rotation bounce when unlocking (`[A7-P2-5]`)!
            if let target = preferredGeometry, scene === activeForegroundWindowScene() || preferredGeometry != nil {
                windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: target)) { error in
                    FramaLog.warning(FramaLog.ui, "Orientation geometry update notice: \(error.localizedDescription)")
                }
            }
        }
    }
}

// MARK: - iOS / iPadOS Main Application Entry

@MainActor
private final class IOSBackgroundGraceTaskCoordinator: ObservableObject {
    private var bgTaskID: UIBackgroundTaskIdentifier = .invalid
    private var pendingTask: Task<Void, Never>?

    func beginBackgroundWork(
        name: String,
        operation: @escaping @MainActor () async -> Void
    ) {
        cancelAndEnd()
        var localID: UIBackgroundTaskIdentifier = .invalid
        localID = UIApplication.shared.beginBackgroundTask(withName: name) { [weak self] in
            Task { @MainActor in
                self?.endIfMatching(localID)
            }
        }
        bgTaskID = localID
        pendingTask = Task { @MainActor [weak self] in
            await operation()
            self?.endIfMatching(localID)
        }
    }

    func cancelAndEnd() {
        pendingTask?.cancel()
        pendingTask = nil
        if bgTaskID != .invalid {
            UIApplication.shared.endBackgroundTask(bgTaskID)
            bgTaskID = .invalid
        }
    }

    private func endIfMatching(_ id: UIBackgroundTaskIdentifier) {
        guard id != .invalid, bgTaskID == id else { return }
        UIApplication.shared.endBackgroundTask(id)
        bgTaskID = .invalid
        pendingTask = nil
    }
}

@main
struct FramaiOSApp: App {
    @UIApplicationDelegateAdaptor(FramaIOSAppDelegate.self) private var appDelegate
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var coordinator = FramaAppCoordinator()
    @StateObject private var bgGraceCoordinator = IOSBackgroundGraceTaskCoordinator()
    @State private var manuallyLockedLandscape = false
    @State private var manuallyLockedPortrait = false
    @State private var isGeneratingOrientationNotifications = false
    @State private var isBootstrapReady = false
    @State private var pendingOpenURLs: [URL] = []

    private var isPad: Bool {
        UIDevice.current.userInterfaceIdiom == .pad
    }

    var body: some Scene {
        WindowGroup {
            AdaptiveMobileExperienceView(
                coordinator: coordinator,
                onRequestCameraQRScan: {
                    coordinator.requestTvQRScanner()
                },
                onRequestLandscapeToggle: isPad ? nil : {
                    if let windowScene = FramaIOSAppDelegate.activeForegroundWindowScene() {
                        let currentlyLandscape = windowScene.interfaceOrientation.isLandscape
                        if currentlyLandscape {
                            // User explicitly tapped Exit Fullscreen -> stay in portrait cleanly until physically upright (`[A-R2-P1-4, C-P1-5]`)!
                            manuallyLockedLandscape = false
                            manuallyLockedPortrait = true
                            FramaIOSAppDelegate.applyOrientationLock(.portrait, preferredGeometry: .portrait)
                        } else {
                            // User explicitly tapped Enter Fullscreen -> honor current physical grip side,
                            // defaulting to `.landscapeRight`, and lock firmly in landscape (NEVER auto-bounce!).
                            manuallyLockedPortrait = false
                            manuallyLockedLandscape = true
                            let phys = UIDevice.current.orientation
                            let preferredSide: UIInterfaceOrientationMask = (phys == .landscapeRight) ? .landscapeLeft : .landscapeRight
                            FramaIOSAppDelegate.applyOrientationLock(.landscape, preferredGeometry: preferredSide)
                        }
                    } else {
                        manuallyLockedLandscape.toggle()
                    }
                },
                airPlayButtonBuilder: {
                    AnyView(AirPlayRoutePickerButton())
                }
            )
            .onAppear {
                coordinator.isExternalAudioRouteActive = AirPlayRoutePickerButton.hasActiveExternalAudioRoute()
            }
            .onReceive(NotificationCenter.default.publisher(for: AVAudioSession.routeChangeNotification)) { _ in
                let wasExternal = coordinator.isExternalAudioRouteActive
                let isExternal = AirPlayRoutePickerButton.hasActiveExternalAudioRoute()
                coordinator.isExternalAudioRouteActive = isExternal
                let isAirPlay = AVAudioSession.sharedInstance().currentRoute.outputs.contains { $0.portType == .airPlay }
                if !wasExternal && isAirPlay && coordinator.hasActivePlaybackSession {
                    coordinator.emitTransientPlayerHUD(
                        systemImage: "hifispeaker.2.fill",
                        text: "已切换至隔空音频输出（画面保留本机硬解）"
                    )
                }
            }
            .sheet(isPresented: $coordinator.isPresentingTvQRScanner, onDismiss: {
                coordinator.flushPendingFollowUpModalIfNeeded()
            }) {
                LivingRoomTvQRScannerSheet(coordinator: coordinator) { scannedPairURL in
                    coordinator.requestTvPushWizardAfterQRScan(scannedPairURL: scannedPairURL)
                }
            }
            .onOpenURL { incomingURL in
                if !isBootstrapReady {
                    pendingOpenURLs.append(incomingURL)
                    return
                }
                Task { @MainActor in
                    await handleIncomingURL(incomingURL)
                }
            }
            .onChange(of: coordinator.isPresentingPlayer) { _, presenting in
                guard !isPad else { return }
                if presenting {
                    // Explicitly enable hardware orientation sensor notifications (`[C-P1-02]`)
                    if !isGeneratingOrientationNotifications {
                        UIDevice.current.beginGeneratingDeviceOrientationNotifications()
                        isGeneratingOrientationNotifications = true
                    }
                    manuallyLockedLandscape = false
                    manuallyLockedPortrait = false
                    // Honor current physical grip orientation when launching playback (`[A8-P2-08]`)!
                    FramaIOSAppDelegate.applyOrientationLock(.allButUpsideDown, preferredGeometry: nil)
                } else {
                    if isGeneratingOrientationNotifications {
                        UIDevice.current.endGeneratingDeviceOrientationNotifications()
                        isGeneratingOrientationNotifications = false
                    }
                    manuallyLockedLandscape = false
                    manuallyLockedPortrait = false
                    FramaIOSAppDelegate.applyOrientationLock(.portrait, preferredGeometry: .portrait)
                }
            }
            .onChange(of: coordinator.isPlayerTouchLocked) { _, locked in
                guard !isPad, coordinator.isPresentingPlayer else { return }
                if locked, let windowScene = FramaIOSAppDelegate.activeForegroundWindowScene() {
                    // Lock to the EXACT single current side so lying on side NEVER flips 180° (`[A-04]`)!
                    let exactMask: UIInterfaceOrientationMask
                    switch windowScene.interfaceOrientation {
                    case .landscapeLeft: exactMask = .landscapeLeft
                    case .landscapeRight: exactMask = .landscapeRight
                    default: exactMask = .portrait
                    }
                    FramaIOSAppDelegate.applyOrientationLock(exactMask, preferredGeometry: exactMask)
                } else if !locked {
                    // Precisely restore pre-touch-lock orientation policy instead of getting stuck on one side (`[A-R2-P1-4, C-P1-5]`)!
                    if manuallyLockedLandscape {
                        FramaIOSAppDelegate.applyOrientationLock(.landscape)
                    } else if manuallyLockedPortrait {
                        FramaIOSAppDelegate.applyOrientationLock(.portrait)
                    } else {
                        FramaIOSAppDelegate.applyOrientationLock(.allButUpsideDown)
                    }
                }
            }
            .onReceive(NotificationCenter.default.publisher(for: UIDevice.orientationDidChangeNotification)) { _ in
                guard !isPad, coordinator.isPresentingPlayer, !coordinator.isPlayerTouchLocked else { return }
                let phys = UIDevice.current.orientation
                guard phys == .portrait || phys == .landscapeLeft || phys == .landscapeRight else { return }
                if manuallyLockedLandscape && (phys == .landscapeLeft || phys == .landscapeRight) {
                    manuallyLockedLandscape = false
                    FramaIOSAppDelegate.orientationLock = .allButUpsideDown
                    for scene in UIApplication.shared.connectedScenes {
                        guard let ws = scene as? UIWindowScene else { continue }
                        ws.windows.forEach { $0.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations() }
                    }
                } else if manuallyLockedPortrait && phys == .portrait {
                    // Unlock manual portrait lock ONLY once phone physically returns upright to `.portrait`
                    // (prevents 1s horizontal bed-tilt bounce-back `[A-R2-P1-4, C-P1-5]`)!
                    manuallyLockedPortrait = false
                    FramaIOSAppDelegate.orientationLock = .allButUpsideDown
                    for scene in UIApplication.shared.connectedScenes {
                        guard let ws = scene as? UIWindowScene else { continue }
                        ws.windows.forEach { $0.rootViewController?.setNeedsUpdateOfSupportedInterfaceOrientations() }
                    }
                }
            }
            .onChange(of: scenePhase) { _, newPhase in
                switch newPhase {
                case .background:
                    coordinator.handleAppEnteredBackground()
                    guard coordinator.hasActivePlaybackSession else {
                        bgGraceCoordinator.beginBackgroundWork(name: "FramaBackgroundPlaybackSync") {
                            await coordinator.flushPendingImmediatePersistence()
                        }
                        return
                    }
                    if !coordinator.playerEngine.isAudioOnlyBackground && !coordinator.pipController.isStartingOrActive {
                        if !coordinator.pipController.isSupportedAndReady {
                            coordinator.playerEngine.pause()
                            bgGraceCoordinator.beginBackgroundWork(name: "FramaBackgroundPlaybackSync") {
                                await coordinator.flushPendingImmediatePersistence()
                            }
                        } else {
                            // Guard the 600ms inline PiP grace window & deterministic SQLite flush under MainActor-owned
                            // `IOSBackgroundGraceTaskCoordinator`, cancelled immediately upon returning `.active` (`[R13-CD-P2-1]`)!
                            bgGraceCoordinator.beginBackgroundWork(name: "FramaBackgroundPlaybackSync") {
                                await coordinator.flushPendingImmediatePersistence()
                                try? await Task.sleep(nanoseconds: 600_000_000)
                                guard !Task.isCancelled,
                                      UIApplication.shared.applicationState == .background,
                                      coordinator.hasActivePlaybackSession,
                                      !coordinator.playerEngine.isAudioOnlyBackground,
                                      !coordinator.pipController.isStartingOrActive
                                else { return }
                                coordinator.playerEngine.pause()
                            }
                        }
                    } else {
                        bgGraceCoordinator.beginBackgroundWork(name: "FramaBackgroundPlaybackSync") {
                            await coordinator.flushPendingImmediatePersistence()
                        }
                    }
                case .active:
                    bgGraceCoordinator.cancelAndEnd()
                    coordinator.handleAppBecameActive()
                    if coordinator.hasActivePlaybackSession && !coordinator.playerEngine.isAudioOnlyBackground {
                        coordinator.playerEngine.recoverForegroundRenderingIfNeeded()
                    }
                default:
                    break
                }
            }
            .task {
                await coordinator.bootstrap()
                isBootstrapReady = true
                if !pendingOpenURLs.isEmpty {
                    let queued = pendingOpenURLs
                    pendingOpenURLs.removeAll()
                    for url in queued {
                        await handleIncomingURL(url)
                    }
                }
                FramaAppCoordinator.sanitizeDocumentsInboxIfNeeded(
                    excludingActiveURL: coordinator.activeLocalSecurityScopedURL,
                    excludingURLs: pendingOpenURLs,
                    minAgeSeconds: 120
                )
            }
        }
    }

    @MainActor
    private func handleIncomingURL(_ incomingURL: URL) async {
        if coordinator.isKidsModeActive || coordinator.isSwitchingProfile {
            FramaAppCoordinator.removeTemporaryInboxCopyIfApplicable(incomingURL)
            coordinator.presentToast("儿童模式下已锁定外部文件导入与打开")
            return
        }
        if incomingURL.isFileURL {
            let ext = incomingURL.pathExtension.lowercased()
            let lowerName = incomingURL.lastPathComponent.lowercased()
            if ["ass", "ssa", "srt", "vtt", "sub"].contains(ext) {
                coordinator.mountScopedLocalSubtitle(fileURL: incomingURL)
                FramaAppCoordinator.removeTemporaryInboxCopyIfApplicable(incomingURL)
            } else if FramaAppCoordinator.supportedLocalVideoExtensions.contains(ext) {
                await coordinator.openLocalVideoFile(incomingURL)
            } else if ext == "frama" || lowerName.hasSuffix(".frama.txt") {
                let scoped = incomingURL.startAccessingSecurityScopedResource()
                defer {
                    if scoped { incomingURL.stopAccessingSecurityScopedResource() }
                    FramaAppCoordinator.removeTemporaryInboxCopyIfApplicable(incomingURL)
                }
                do {
                    let validated = try FramaBackupFileReader.readValidatedBackupText(from: incomingURL)
                    coordinator.handleIncomingEncryptedBackupPayload(validated)
                } catch {
                    coordinator.presentToast(error.localizedDescription)
                }
            } else {
                FramaAppCoordinator.removeTemporaryInboxCopyIfApplicable(incomingURL)
                coordinator.presentToast("暂不支持打开 .\(ext) 文件（支持本地影片、外挂字幕或 .frama 备份包）")
            }
        } else if incomingURL.scheme?.lowercased() == "frama" {
            coordinator.presentToast("已接收系统安全授权回调")
        }
    }
}
#endif
