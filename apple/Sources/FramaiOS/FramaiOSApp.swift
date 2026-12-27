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

// MARK: - Native AirPlay Route Picker Wrapper

struct AirPlayRoutePickerButton: UIViewRepresentable {
    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.activeTintColor = UIColor(red: 0xF5 / 255.0, green: 0xC5 / 255.0, blue: 0x42 / 255.0, alpha: 1.0)
        picker.tintColor = UIColor.white
        picker.prioritizesVideoDevices = true
        picker.accessibilityLabel = "隔空播放"
        return picker
    }

    func updateUIView(_ uiView: AVRoutePickerView, context: Context) {}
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
                } else {
                    CameraQRPreviewRepresentable { code in
                        if code.hasPrefix("http://") || code.hasPrefix("https://") {
                            FramaMobileHaptics.lightImpact()
                            onScannedPairURL(code)
                            dismiss()
                        } else {
                            errorHint = "识别到的二维码不是客厅电视局域网配服地址"
                        }
                    }
                    .frame(maxWidth: .infinity)
                    .frame(height: 300)
                    .clipShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
                    .overlay(
                        RoundedRectangle(cornerRadius: 18, style: .continuous)
                            .strokeBorder(Color.white.opacity(0.28), lineWidth: 1.0)
                    )
                }

                Text("将取景框对准客厅电视「局域网扫码配服」页面上的二维码，即可把手机已连接的服务器一键推送至电视。")
                    .font(.system(size: 13.5))
                    .foregroundStyle(ObsidianPalette.textSecondary)
                    .multilineTextAlignment(.center)

                if let errorHint {
                    Text(errorHint)
                        .font(.system(size: 12.5, weight: .medium))
                        .foregroundStyle(ObsidianPalette.dangerRose)
                }

                HStack(spacing: 10) {
                    TextField("例如 http://192.168.1.88:18920/pair/...", text: $manualFallbackURL)
                        .textFieldStyle(.plain)
                        .obsidianFont(size: 13, design: .monospaced, maxScale: 1.25)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .focused($isManualFieldFocused)
                        .padding(.horizontal, 12)
                        .frame(minHeight: 44)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 10, style: .continuous))

                    Button("下一步") {
                        let trimmed = manualFallbackURL.trimmingCharacters(in: .whitespacesAndNewlines)
                        guard !trimmed.isEmpty else { return }
                        onScannedPairURL(trimmed)
                        dismiss()
                    }
                    .obsidianPrimaryCTAButton()
                    .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.ctaText)
                    .padding(.horizontal, 16)
                    .frame(minHeight: 44)
                    .background(ObsidianPalette.ctaFill, in: Capsule())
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
    let onDetected: (String) -> Void

    func makeUIViewController(context: Context) -> ScannerVC {
        let vc = ScannerVC()
        vc.onDetected = onDetected
        return vc
    }

    func updateUIViewController(_ uiViewController: ScannerVC, context: Context) {}

    final class ScannerVC: UIViewController, AVCaptureMetadataOutputObjectsDelegate {
        var onDetected: ((String) -> Void)?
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
            onDetected?(value)
        }
    }
}

// MARK: - iOS / iPadOS Main Application Entry

@main
struct FramaiOSApp: App {
    @Environment(\.scenePhase) private var scenePhase
    @StateObject private var coordinator = FramaAppCoordinator()
    @State private var prefersLandscapeFullscreen = false

    var body: some Scene {
        WindowGroup {
            AdaptiveMobileExperienceView(
                coordinator: coordinator,
                onRequestCameraQRScan: {
                    coordinator.requestTvQRScanner()
                },
                onRequestLandscapeToggle: UIDevice.current.userInterfaceIdiom == .pad ? nil : {
                    if let windowScene = UIApplication.shared.connectedScenes.first as? UIWindowScene {
                        let currentlyLandscape = windowScene.interfaceOrientation.isLandscape
                        prefersLandscapeFullscreen = !currentlyLandscape
                        let mask: UIInterfaceOrientationMask = prefersLandscapeFullscreen ? .landscape : .portrait
                        windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: mask))
                        // Re-open `.allButUpsideDown` 500ms after BOTH landscape and portrait transitions (unless touch-locked)
                        // so rotating the physical iPhone naturally switches back to portrait or landscape (`[A12-P1-04]`)!
                        Task { @MainActor in
                            try? await Task.sleep(nanoseconds: 500_000_000)
                            if !coordinator.isPlayerTouchLocked,
                               let scene = UIApplication.shared.connectedScenes.first as? UIWindowScene
                            {
                                scene.requestGeometryUpdate(.iOS(interfaceOrientations: .allButUpsideDown))
                            }
                        }
                    } else {
                        prefersLandscapeFullscreen.toggle()
                    }
                },
                airPlayButtonBuilder: {
                    AnyView(AirPlayRoutePickerButton().accessibilityLabel("隔空播放"))
                }
            )
            .sheet(isPresented: $coordinator.isPresentingTvQRScanner) {
                LivingRoomTvQRScannerSheet(coordinator: coordinator) { scannedPairURL in
                    guard !coordinator.isKidsModeActive && !coordinator.isSwitchingProfile else { return }
                    coordinator.pendingScannedTvPairURL = scannedPairURL
                    coordinator.isPresentingTvPushWizard = true
                }
            }
            .onOpenURL { incomingURL in
                if coordinator.isKidsModeActive || coordinator.isSwitchingProfile {
                    coordinator.presentToast("儿童模式下已锁定外部文件导入与打开")
                    return
                }
                if incomingURL.isFileURL {
                    let ext = incomingURL.pathExtension.lowercased()
                    let lowerName = incomingURL.lastPathComponent.lowercased()
                    if ["ass", "ssa", "srt", "vtt", "sub"].contains(ext) {
                        coordinator.mountScopedLocalSubtitle(fileURL: incomingURL)
                    } else if FramaAppCoordinator.supportedLocalVideoExtensions.contains(ext) {
                        Task { await coordinator.openLocalVideoFile(incomingURL) }
                    } else if ext == "frama" || lowerName.hasSuffix(".frama.txt") {
                        let scoped = incomingURL.startAccessingSecurityScopedResource()
                        defer { if scoped { incomingURL.stopAccessingSecurityScopedResource() } }
                        do {
                            let validated = try FramaBackupFileReader.readValidatedBackupText(from: incomingURL)
                            coordinator.handleIncomingEncryptedBackupPayload(validated)
                        } catch {
                            coordinator.presentToast(error.localizedDescription)
                        }
                    } else {
                        coordinator.presentToast("暂不支持打开 .\(ext) 文件（支持本地影片、外挂字幕或 .frama 备份包）")
                    }
                } else if incomingURL.scheme?.lowercased() == "frama" {
                    coordinator.presentToast("已接收系统安全授权回调")
                }
            }
            .onChange(of: coordinator.isPresentingPlayer) { _, presenting in
                if !presenting && prefersLandscapeFullscreen {
                    prefersLandscapeFullscreen = false
                    if let windowScene = UIApplication.shared.connectedScenes.first as? UIWindowScene {
                        windowScene.requestGeometryUpdate(.iOS(interfaceOrientations: .allButUpsideDown))
                    }
                }
            }
            .onChange(of: scenePhase) { _, phase in
                switch phase {
                case .background:
                    coordinator.handleAppEnteredBackground()
                case .active:
                    coordinator.handleAppBecameActive()
                default:
                    break
                }
            }
            .onChange(of: scenePhase) { _, newPhase in
                guard coordinator.isPresentingPlayer else { return }
                switch newPhase {
                case .background:
                    if coordinator.playerEngine.isAudioOnlyBackground {
                        coordinator.playerEngine.setAudioOnlyBackgroundMode(true)
                    } else if !coordinator.pipController.isActive {
                        if !coordinator.pipController.isSupportedAndReady {
                            coordinator.playerEngine.pause()
                        } else {
                            // If iOS system settings disabled "Start PiP Automatically", `isSupportedAndReady` is true
                            // yet PiP never activates: re-check after 220ms and pause cleanly (`[A8-P2-12]`)!
                            Task { @MainActor in
                                try? await Task.sleep(nanoseconds: 220_000_000)
                                guard scenePhase == .background,
                                      coordinator.isPresentingPlayer,
                                      !coordinator.playerEngine.isAudioOnlyBackground,
                                      !coordinator.pipController.isActive
                                else { return }
                                coordinator.playerEngine.pause()
                            }
                        }
                    }
                case .active:
                    if !coordinator.playerEngine.isAudioOnlyBackground {
                        coordinator.playerEngine.setAudioOnlyBackgroundMode(false)
                    }
                default:
                    break
                }
            }
            .task {
                await coordinator.bootstrap()
            }
        }
    }
}
#endif
