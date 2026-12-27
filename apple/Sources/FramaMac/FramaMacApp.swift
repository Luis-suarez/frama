#if os(macOS)
import AppKit
import FramaCoreKit
import FramaPlayerKit
import FramaSharedUI
import SwiftUI
import UniformTypeIdentifiers
#if canImport(Sparkle) && !FRAMA_MAC_APP_STORE
import Sparkle
#endif

final class FramaMacAppDelegate: NSObject, NSApplicationDelegate {
    weak var coordinator: FramaAppCoordinator?
    private var keyMonitor: Any?
    private var pendingOpenURLs: [URL] = []
    private var isBootstrapReady = false
    private static let maxPendingOpenURLs = 8

    func applicationDidFinishLaunching(_ notification: Notification) {
        NSWindow.allowsAutomaticWindowTabbing = false
        installSafeKeyboardMonitor()
    }

    func applicationShouldTerminate(_ sender: NSApplication) -> NSApplication.TerminateReply {
        guard let coordinator else { return .terminateNow }
        let replyGuard = TerminationReplyGuard()
        Task { @MainActor in
            await coordinator.flushPendingPlaybackEventsBeforeTermination()
            replyGuard.replyOnce()
        }
        // Fail-safe timeout so quitting never hangs on unreachable network (SQLite Stopped journal completes in <5ms!)
        DispatchQueue.main.asyncAfter(deadline: .now() + 1.4) {
            replyGuard.replyOnce()
        }
        return .terminateLater
    }

    func applicationWillTerminate(_ notification: Notification) {
        if let keyMonitor {
            NSEvent.removeMonitor(keyMonitor)
            self.keyMonitor = nil
        }
        if let coordinator {
            // Release IOPMAssertion & NowPlaying synchronously WITHOUT calling blocking `mpv_terminate_destroy` on main thread!
            MainActor.assumeIsolated {
                coordinator.playerEngine.sleepPreventer.releaseAssertion()
                coordinator.nowPlaying.deactivate()
            }
        }
    }

    func application(_ application: NSApplication, open urls: [URL]) {
        Task { @MainActor in
            guard let coordinator, isBootstrapReady else {
                for u in urls where pendingOpenURLs.count < Self.maxPendingOpenURLs {
                    pendingOpenURLs.append(u)
                }
                return
            }
            await processIncomingOpenURLs(urls, coordinator: coordinator)
        }
    }

    @MainActor
    func markBootstrapReadyAndDrainPendingOpenURLs() async {
        isBootstrapReady = true
        guard let coordinator, !pendingOpenURLs.isEmpty else { return }
        let queued = pendingOpenURLs
        pendingOpenURLs.removeAll()
        await processIncomingOpenURLs(queued, coordinator: coordinator)
    }

    @MainActor
    private func processIncomingOpenURLs(_ urls: [URL], coordinator: FramaAppCoordinator) async {
        // Hard Kids Mode gate at the outermost Finder/Open entry (`[D10-P1-02]`):
        // NEVER read external `.frama`, video, or subtitle files while Kids Mode is active!
        if coordinator.isKidsModeActive || coordinator.isSwitchingProfile {
            coordinator.presentToast("儿童模式下已锁定外部文件导入与打开")
            return
        }
        // Sort incoming multi-file batches so video opens BEFORE companion sidecar subtitles (`[A12-P1-07]`)!
        let orderedURLs = urls.sorted { lhs, rhs in
            func rank(_ u: URL) -> Int {
                guard u.isFileURL else { return 3 }
                let ext = u.pathExtension.lowercased()
                if FramaAppCoordinator.supportedLocalVideoExtensions.contains(ext) { return 0 }
                if ["ass", "ssa", "srt", "vtt", "sub"].contains(ext) { return 1 }
                return 2
            }
            return rank(lhs) < rank(rhs)
        }
        for url in orderedURLs {
            if url.isFileURL {
                let ext = url.pathExtension.lowercased()
                let nameLower = url.lastPathComponent.lowercased()
                if ["ass", "ssa", "srt", "vtt", "sub"].contains(ext) {
                    coordinator.mountScopedLocalSubtitle(fileURL: url)
                } else if FramaAppCoordinator.supportedLocalVideoExtensions.contains(ext) {
                    await coordinator.openLocalVideoFile(url)
                } else if ext == "frama" || nameLower.hasSuffix(".frama.txt") {
                    let scoped = url.startAccessingSecurityScopedResource()
                    defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                    do {
                        let validated = try FramaBackupFileReader.readValidatedBackupText(from: url)
                        coordinator.handleIncomingEncryptedBackupPayload(validated)
                    } catch {
                        coordinator.presentToast(error.localizedDescription)
                    }
                } else {
                    coordinator.presentToast("暂不支持打开 .\(ext) 文件（支持本地影片、外挂字幕或 .frama 备份包）")
                }
            } else if url.scheme?.lowercased() == "frama" {
                coordinator.presentToast("已接收系统安全授权回调")
            }
        }
    }

    private func installSafeKeyboardMonitor() {
        keyMonitor = NSEvent.addLocalMonitorForEvents(matching: .keyDown) { [weak self] event in
            // Ignore command/control/option chords (handled by menu Commands)
            let modifiers = event.modifierFlags.intersection(.deviceIndependentFlagsMask)
            if modifiers.contains(.command) || modifiers.contains(.control) || modifiers.contains(.option) {
                return event
            }

            let keyCode = event.keyCode
            // Reject Shift+Letter/Digit chords so e.g. Shift+S / Shift+F never trigger single-key shortcuts
            if modifiers.contains(.shift) && keyCode != 33 && keyCode != 30 {
                return event
            }

            let consumed = MainActor.assumeIsolated { () -> Bool in
                guard let coordinator = self?.coordinator else { return false }
                let hasModalSheet = coordinator.hasAnyModalPresented
                    || (NSApp.keyWindow?.attachedSheet != nil)
                // Never fire background player single-key shortcuts (F / Space / M / S) while any modal sheet is open!
                if hasModalSheet {
                    return false
                }
                // Hard TextInputFocusGuard: NEVER hijack Space/F/M/H/Arrows/Brackets while typing or in IME composition!
                if TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused) {
                    return false
                }

                switch keyCode {
                case 49: // Space
                    return coordinator.handleSingleKeyShortcut("space")
                case 123: // Left Arrow
                    return coordinator.handleSingleKeyShortcut("left")
                case 124: // Right Arrow
                    return coordinator.handleSingleKeyShortcut("right")
                case 126: // Up Arrow
                    return coordinator.handleSingleKeyShortcut("up")
                case 125: // Down Arrow
                    return coordinator.handleSingleKeyShortcut("down")
                case 3: // F -> Toggle Fullscreen
                    if coordinator.isPresentingPlayer {
                        if coordinator.isPlayerTouchLocked {
                            coordinator.emitTransientPlayerHUD(systemImage: "lock.fill", text: "屏幕已锁定，点击右上角锁头解锁")
                            return true
                        }
                        if coordinator.isMiniPlayerModeEnabled {
                            coordinator.isMiniPlayerModeEnabled = false
                        }
                        NSApp.keyWindow?.toggleFullScreen(nil)
                        return true
                    }
                    return false
                case 46: // M -> Mute
                    return coordinator.handleSingleKeyShortcut("m")
                case 4: // H -> Pure Clean Cinema HUD toggle
                    return coordinator.handleSingleKeyShortcut("h")
                case 33: // [ -> Speed -0.25x
                    return coordinator.handleSingleKeyShortcut("[")
                case 30: // ] -> Speed +0.25x
                    return coordinator.handleSingleKeyShortcut("]")
                case 29: // 0 -> Reset 1.0x speed
                    return coordinator.handleSingleKeyShortcut("0")
                case 0: // A -> Cycle audio track
                    return coordinator.handleSingleKeyShortcut("a")
                case 1: // S -> Cycle subtitle track
                    return coordinator.handleSingleKeyShortcut("s")
                case 6: // Z -> Subtitle delay -0.1s
                    return coordinator.handleSingleKeyShortcut("z")
                case 7: // X -> Subtitle delay +0.1s
                    return coordinator.handleSingleKeyShortcut("x")
                case 47: // . -> Frame step forward
                    return coordinator.handleSingleKeyShortcut(".")
                case 43: // , -> Frame step backward
                    return coordinator.handleSingleKeyShortcut(",")
                case 48: // Tab -> Skip Intro when intro prompt is active
                    return coordinator.handleSingleKeyShortcut("tab")
                case 45: // N -> Next episode
                    return coordinator.handleSingleKeyShortcut("n")
                case 35: // P -> Previous episode
                    return coordinator.handleSingleKeyShortcut("p")
                case 53: // Escape -> 1) Lock hint, 2) Close inspector, 3) Exit Fullscreen, 4) Exit Mini Player, 5) Close player, 6) Back from detail!
                    if coordinator.isPresentingPlayer && coordinator.isPlayerTouchLocked {
                        coordinator.emitTransientPlayerHUD(systemImage: "lock.fill", text: "屏幕已锁定，点击右上角锁头解锁")
                        return true
                    }
                    if coordinator.isPlayerInspectorVisible {
                        coordinator.isPlayerInspectorVisible = false
                        return true
                    } else if coordinator.isPresentingPlayer {
                        if let window = NSApp.keyWindow, window.styleMask.contains(.fullScreen) {
                            window.toggleFullScreen(nil)
                        } else if coordinator.isMiniPlayerModeEnabled {
                            coordinator.toggleMiniPlayerMode()
                        } else {
                            Task { await coordinator.stopAndClosePlayer() }
                        }
                        return true
                    } else if coordinator.activeDetailItemID != nil {
                        coordinator.activeDetailItemID = nil
                        return true
                    }
                    return false
                default:
                    return false
                }
            }
            return consumed ? nil : event
        }
    }
}

@main
struct FramaMacApp: App {
    @NSApplicationDelegateAdaptor(FramaMacAppDelegate.self) private var appDelegate
    @StateObject private var coordinator = FramaAppCoordinator()

    #if canImport(Sparkle) && !FRAMA_MAC_APP_STORE
    /// Production Sparkle 2 updater controller (started inside signed Direct DMG .app bundle)
    private let sparkleController = SPUStandardUpdaterController(
        startingUpdater: Bundle.main.bundleURL.pathExtension == "app",
        updaterDelegate: nil,
        userDriverDelegate: nil
    )
    #endif

    private var sparkleCheckClosure: (() -> Void)? {
        #if canImport(Sparkle) && !FRAMA_MAC_APP_STORE
        return {
            if Bundle.main.bundleURL.pathExtension == "app" {
                sparkleController.checkForUpdates(nil)
            } else {
                coordinator.presentToast("请在打包后的 Frama.app 中检查软件更新")
            }
        }
        #else
        return nil
        #endif
    }

    var body: some Scene {
        WindowGroup("Frama 帧影") {
            MacDesktopWorkbenchView(
                coordinator: coordinator,
                onCheckForSparkleUpdates: sparkleCheckClosure
            )
            .frame(
                minWidth: coordinator.isPresentingPlayer ? 360 : 960,
                idealWidth: 1440,
                minHeight: coordinator.isPresentingPlayer ? 204 : 620,
                idealHeight: 900
            )
            .task {
                appDelegate.coordinator = coordinator
                await coordinator.bootstrap()
                await appDelegate.markBootstrapReadyAndDrainPendingOpenURLs()
            }
        }
        .windowStyle(.hiddenTitleBar)
        .commands {
            CommandGroup(after: .appInfo) {
                #if canImport(Sparkle) && !FRAMA_MAC_APP_STORE
                Button("检查软件更新…") {
                    if Bundle.main.bundleURL.pathExtension == "app" {
                        sparkleController.checkForUpdates(nil)
                    } else {
                        coordinator.openMacSettingsWindow()
                    }
                }
                #endif
            }

            CommandGroup(after: .sidebar) {
                Button(coordinator.isMacSidebarExpanded ? "隐藏侧边栏" : "显示侧边栏") {
                    coordinator.isMacSidebarExpanded.toggle()
                }
                .keyboardShortcut("s", modifiers: [.command, .option])
                .disabled(coordinator.isPresentingPlayer)

                Button("进入 / 退出全屏") {
                    NSApp.keyWindow?.toggleFullScreen(nil)
                }
                .keyboardShortcut("f", modifiers: [.command, .control])
            }

            CommandGroup(replacing: .newItem) {
                Button("打开本地影片…") {
                    presentOpenLocalVideoPanel()
                }
                .keyboardShortcut("o", modifiers: [.command])
                .disabled(coordinator.isKidsModeActive || coordinator.isSwitchingProfile)

                Button("连接媒体服务器…") {
                    coordinator.isPresentingAddServer = true
                }
                .keyboardShortcut("n", modifiers: [.command])
                .disabled(coordinator.isKidsModeActive || coordinator.isSwitchingProfile)

                Button("快速搜索与命令跳转…") {
                    coordinator.isPresentingCommandPalette.toggle()
                }
                .keyboardShortcut("k", modifiers: [.command])

                Divider()

                Button("跨设备配置备份 & 推送客厅电视…") {
                    coordinator.openTvPushWizard()
                }
                .disabled(coordinator.isKidsModeActive || coordinator.isSwitchingProfile)
            }

            CommandMenu("播放控制") {
                let playerUnlocked = coordinator.isPresentingPlayer && !coordinator.isPlayerTouchLocked

                Button(coordinator.playerEngine.state.isActivePlaying ? "暂停 (Space)" : "播放 (Space)") {
                    _ = coordinator.handleSingleKeyShortcut("space")
                }
                .disabled(!playerUnlocked)

                Button("快退 10 秒 (←)") {
                    _ = coordinator.handleSingleKeyShortcut("left")
                }
                .disabled(!playerUnlocked)

                Button("快进 10 秒 (→)") {
                    _ = coordinator.handleSingleKeyShortcut("right")
                }
                .disabled(!playerUnlocked)

                Button("上一帧 (,)") {
                    _ = coordinator.handleSingleKeyShortcut(",")
                }
                .disabled(!playerUnlocked)

                Button("下一帧 (.)") {
                    _ = coordinator.handleSingleKeyShortcut(".")
                }
                .disabled(!playerUnlocked)

                Button("跳过片头 (Tab)") {
                    _ = coordinator.handleSingleKeyShortcut("tab")
                }
                .disabled(!playerUnlocked)

                Button("播放上一集 (P)") {
                    coordinator.triggerPreviousEpisode()
                }
                .disabled(!playerUnlocked || !coordinator.canPlayPreviousEpisode)

                Button("播放下一集 (N)") {
                    coordinator.triggerNextEpisode()
                }
                .disabled(!playerUnlocked || !coordinator.canPlayNextEpisode)

                Divider()

                Button("减慢播放倍速 (-0.25×) ([)") {
                    _ = coordinator.handleSingleKeyShortcut("[")
                }
                .disabled(!playerUnlocked)

                Button("加快播放倍速 (+0.25×) (])") {
                    _ = coordinator.handleSingleKeyShortcut("]")
                }
                .disabled(!playerUnlocked)

                Button("恢复 1.0× 原速 (0)") {
                    _ = coordinator.handleSingleKeyShortcut("0")
                }
                .disabled(!playerUnlocked)

                Divider()

                Button("切换音轨 (A)") {
                    _ = coordinator.handleSingleKeyShortcut("a")
                }
                .disabled(!playerUnlocked)

                Button("切换字幕轨道 (S)") {
                    _ = coordinator.handleSingleKeyShortcut("s")
                }
                .disabled(!playerUnlocked)

                Button("字幕提前 0.1 秒 (Z)") {
                    _ = coordinator.handleSingleKeyShortcut("z")
                }
                .disabled(!playerUnlocked)

                Button("字幕延后 0.1 秒 (X)") {
                    _ = coordinator.handleSingleKeyShortcut("x")
                }
                .disabled(!playerUnlocked)

                Divider()

                Button(coordinator.isPlayerPureCleanMode ? "显示播放控制栏 (H)" : "隐藏控制栏纯享模式 (H)") {
                    _ = coordinator.handleSingleKeyShortcut("h")
                }
                .disabled(!playerUnlocked)

                Button(coordinator.isFloatOnTopEnabled ? "取消窗口置顶" : "保持当前窗口置顶") {
                    coordinator.isFloatOnTopEnabled.toggle()
                    coordinator.emitTransientPlayerHUD(
                        systemImage: coordinator.isFloatOnTopEnabled ? "pin.fill" : "pin.slash",
                        text: coordinator.isFloatOnTopEnabled ? "已开启窗口置顶" : "已取消窗口置顶"
                    )
                }
                .keyboardShortcut("t", modifiers: [.command, .shift])
                .disabled(!coordinator.isPresentingPlayer)

                Button(coordinator.isMiniPlayerModeEnabled ? "退出迷你悬浮小窗" : "切换迷你悬浮小窗") {
                    coordinator.toggleMiniPlayerMode()
                }
                .keyboardShortcut("m", modifiers: [.command, .shift])
                .disabled(!coordinator.isPresentingPlayer)

                Button("保存当前画面无损截帧") {
                    Task { await coordinator.captureCurrentFrameWithFeedback() }
                }
                .keyboardShortcut("s", modifiers: [.command])
                .disabled(!coordinator.isPresentingPlayer)
            }

            CommandMenu("观看空间") {
                Button(coordinator.isKidsModeActive ? "家长验证退出儿童模式…" : "开启儿童模式（合家欢保护）") {
                    if coordinator.isKidsModeActive {
                        coordinator.requestExitKidsModeWithParentalGate()
                    } else {
                        Task { await coordinator.requestEnterKidsMode() }
                    }
                }
                .keyboardShortcut("k", modifiers: [.command, .option])
                .disabled(coordinator.isSwitchingProfile)
            }
        }

        Settings {
            MacPreferencesSheetView(
                coordinator: coordinator,
                onCheckForSparkleUpdates: sparkleCheckClosure,
                isStandaloneSettingsScene: true
            )
            .preferredColorScheme(.dark)
        }
    }

    @MainActor
    private func presentOpenLocalVideoPanel() {
        guard !coordinator.isKidsModeActive && !coordinator.isSwitchingProfile else {
            coordinator.presentToast("儿童模式下已锁定外部本地视频打开")
            return
        }
        let panel = NSOpenPanel()
        panel.title = "打开本地影片文件"
        panel.prompt = "播放"
        panel.allowsMultipleSelection = false
        panel.canChooseDirectories = false
        panel.canChooseFiles = true
        var contentTypes: [UTType] = [.movie, .video, .mpeg4Movie, .quickTimeMovie]
        for ext in FramaAppCoordinator.supportedLocalVideoExtensions {
            if let ut = UTType(filenameExtension: ext), !contentTypes.contains(ut) {
                contentTypes.append(ut)
            }
        }
        panel.allowedContentTypes = contentTypes
        if panel.runModal() == .OK, let selectedURL = panel.url {
            Task { await coordinator.openLocalVideoFile(selectedURL) }
        }
    }
}

private final class TerminationReplyGuard: @unchecked Sendable {
    private let lock = NSLock()
    private var didReply = false

    func replyOnce() {
        lock.lock()
        let shouldReply = !didReply
        didReply = true
        lock.unlock()
        if shouldReply {
            DispatchQueue.main.async {
                NSApp.reply(toApplicationShouldTerminate: true)
            }
        }
    }
}
#else
import Foundation

@main
struct FramaMacUnsupportedStub {
    static func main() {}
}
#endif
