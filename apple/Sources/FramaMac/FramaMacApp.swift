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
            // Reject ALL Shift+key chords so Shift+S / Shift+F / Shift+[ ({) / Shift+] (}) NEVER trigger single-key shortcuts (`[B-P1-04]`)
            if modifiers.contains(.shift) {
                return event
            }

            let consumed = MainActor.assumeIsolated { () -> Bool in
                guard let coordinator = self?.coordinator else { return false }
                // Hard Window & System Modal Panel Guard (`[MAC-P0-01]`):
                // NEVER hijack keys destined for `NSOpenPanel`, `.fileImporter`, or independent `Settings` window!
                guard NSApp.modalWindow == nil,
                      let keyWin = NSApp.keyWindow,
                      event.window === keyWin,
                      keyWin.identifier?.rawValue == "frama-main-workbench",
                      keyWin.attachedSheet == nil,
                      !coordinator.hasAnyModalPresented
                else {
                    return false
                }
                // Hard TextInputFocusGuard: NEVER hijack Space/F/M/H/Arrows/Brackets while typing or in IME composition!
                if TextInputFocusGuard.isEditingText(explicitFocusFlag: coordinator.isTextInputFocused) {
                    return false
                }

                switch keyCode {
                case 49: // Space: only pass through to non-slider focused buttons/toggles (`[B-P1-03]` — focused Sliders NEVER swallow Space!)
                    if coordinator.isNonSliderInteractiveControlFocused || (keyWin.firstResponder is NSControl) {
                        return false
                    }
                    return coordinator.handleSingleKeyShortcut("space")
                case 123: // Left Arrow (pass through when Inspector slider/interactive control owns keyboard focus `[B7-P1-03]`)
                    if coordinator.isInteractiveControlFocused || (keyWin.firstResponder is NSControl) { return false }
                    return coordinator.handleSingleKeyShortcut("left")
                case 124: // Right Arrow
                    if coordinator.isInteractiveControlFocused || (keyWin.firstResponder is NSControl) { return false }
                    return coordinator.handleSingleKeyShortcut("right")
                case 126: // Up Arrow: only pass through to non-slider controls (Sliders only consume Left/Right `[B-P1-03]`)
                    if coordinator.isNonSliderInteractiveControlFocused || (keyWin.firstResponder is NSControl) { return false }
                    return coordinator.handleSingleKeyShortcut("up")
                case 125: // Down Arrow
                    if coordinator.isNonSliderInteractiveControlFocused || (keyWin.firstResponder is NSControl) { return false }
                    return coordinator.handleSingleKeyShortcut("down")
                case 48: // Tab -> Skip Intro ONLY when Inspector is closed and keyboard navigation is NOT focused on controls (`[B7-P1-03]`)!
                    if coordinator.isPlayerInspectorVisible || coordinator.isInteractiveControlFocused || (keyWin.firstResponder is NSControl) {
                        return false
                    }
                    return coordinator.handleSingleKeyShortcut("tab")
                case 53: // Escape -> 1) Lock hint, 2) Close inspector, 3) Exit Fullscreen, 4) Exit Mini Player, 5) Close player, 6) Back from detail!
                    if coordinator.isPresentingPlayer && coordinator.isPlayerTouchLocked {
                        coordinator.emitTransientPlayerHUD(systemImage: "lock.fill", text: "屏幕已锁定，点击右上角锁头解锁")
                        return true
                    }
                    if coordinator.isPlayerInspectorVisible && !coordinator.isMiniPlayerModeEnabled && !coordinator.isCompactMacPlayerWindow {
                        coordinator.isPlayerInspectorVisible = false
                        return true
                    } else if coordinator.isPresentingPlayer {
                        if let window = NSApp.keyWindow, window.styleMask.contains(.fullScreen) {
                            window.toggleFullScreen(nil)
                        } else if coordinator.isMiniPlayerModeEnabled || coordinator.isCompactMacPlayerWindow {
                            coordinator.toggleMiniPlayerMode()
                        } else {
                            Task { await coordinator.stopAndClosePlayer() }
                        }
                        return true
                    } else if coordinator.activeDetailItemID != nil {
                        coordinator.popDetailNavigation()
                        return true
                    }
                    return false
                default:
                    // Layout-agnostic character matching (supports AZERTY / QWERTZ / international keyboards `[B-P3-03]`)
                    guard let ch = event.charactersIgnoringModifiers?.lowercased(), ch.count == 1 else {
                        return false
                    }
                    switch ch {
                    case "f":
                        if coordinator.isPresentingPlayer {
                            if coordinator.isPlayerTouchLocked {
                                coordinator.emitTransientPlayerHUD(systemImage: "lock.fill", text: "屏幕已锁定，点击右上角锁头解锁")
                                return true
                            }
                            coordinator.prepareEnterFullscreenFromMiniWindow()
                            keyWin.toggleFullScreen(nil)
                            return true
                        }
                        return false
                    case "m", "h", "[", "]", "0", "=", "a", "s", "z", "x", ".", ",", "n", "p":
                        return coordinator.handleSingleKeyShortcut(ch)
                    default:
                        return false
                    }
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
            }

            CommandGroup(after: .textEditing) {
                Divider()
                Button("在片库中搜索…") {
                    focusMainWorkbenchWindow()
                    coordinator.requestFocusSearchField()
                }
                .keyboardShortcut("f", modifiers: [.command])
                .disabled(coordinator.isPresentingPlayer || coordinator.hasAnyModalPresented)
            }

            CommandGroup(replacing: .newItem) {
                Button("打开本地影片…") {
                    focusMainWorkbenchWindow()
                    presentOpenLocalVideoPanel()
                }
                .keyboardShortcut("o", modifiers: [.command])
                .disabled(coordinator.isKidsModeActive || coordinator.isSwitchingProfile || coordinator.hasAnyModalPresented)

                Button("连接媒体服务器…") {
                    focusMainWorkbenchWindow()
                    coordinator.isPresentingAddServer = true
                }
                .keyboardShortcut("n", modifiers: [.command])
                .disabled(coordinator.isPresentingPlayer || coordinator.isKidsModeActive || coordinator.isSwitchingProfile || coordinator.hasAnyModalPresented)

                Button("快速搜索与命令跳转…") {
                    focusMainWorkbenchWindow()
                    coordinator.isPresentingCommandPalette.toggle()
                }
                .keyboardShortcut("k", modifiers: [.command])
                .disabled(coordinator.isPresentingPlayer || (coordinator.hasAnyModalPresented && !coordinator.isPresentingCommandPalette))

                Divider()

                Button("跨设备配置备份 & 推送客厅电视…") {
                    focusMainWorkbenchWindow()
                    coordinator.openTvPushWizard()
                }
                .disabled(coordinator.isPresentingPlayer || coordinator.isKidsModeActive || coordinator.isSwitchingProfile)
            }

            CommandMenu("前往") {
                let navAllowed = !coordinator.isPresentingPlayer && !coordinator.hasAnyModalPresented
                Button("返回上一页") {
                    focusMainWorkbenchWindow()
                    coordinator.popDetailNavigation()
                }
                .keyboardShortcut("[", modifiers: [.command])
                .disabled(!navAllowed || coordinator.activeDetailItemID == nil)

                Divider()

                Button("首页") {
                    focusMainWorkbenchWindow()
                    coordinator.activeDetailItemID = nil
                    coordinator.selectedSection = .home
                }
                .keyboardShortcut("1", modifiers: [.command])
                .disabled(!navAllowed)

                Button("电影") {
                    focusMainWorkbenchWindow()
                    coordinator.activeDetailItemID = nil
                    coordinator.selectedSection = .movies
                }
                .keyboardShortcut("2", modifiers: [.command])
                .disabled(!navAllowed)

                Button("剧集") {
                    focusMainWorkbenchWindow()
                    coordinator.activeDetailItemID = nil
                    coordinator.selectedSection = .series
                }
                .keyboardShortcut("3", modifiers: [.command])
                .disabled(!navAllowed)

                Button("收藏") {
                    focusMainWorkbenchWindow()
                    coordinator.activeDetailItemID = nil
                    coordinator.selectedSection = .favorites
                }
                .keyboardShortcut("4", modifiers: [.command])
                .disabled(!navAllowed)

                Button("离线缓存") {
                    focusMainWorkbenchWindow()
                    coordinator.activeDetailItemID = nil
                    coordinator.selectedSection = .downloads
                }
                .keyboardShortcut("5", modifiers: [.command])
                .disabled(!navAllowed)

                Button("搜索") {
                    focusMainWorkbenchWindow()
                    coordinator.requestFocusSearchField()
                }
                .keyboardShortcut("6", modifiers: [.command])
                .disabled(!navAllowed)
            }

            CommandMenu("播放控制") {
                let playerUnlocked = coordinator.isPresentingPlayer
                    && !coordinator.isPlayerTouchLocked
                    && !coordinator.hasAnyModalPresented

                Button(coordinator.playerEngine.state.isActivePlaying ? "暂停" : "播放") {
                    _ = coordinator.handleSingleKeyShortcut("space")
                }
                .disabled(!playerUnlocked)

                Button("快退 10 秒") {
                    _ = coordinator.handleSingleKeyShortcut("left")
                }
                .disabled(!playerUnlocked)

                Button("快进 10 秒") {
                    _ = coordinator.handleSingleKeyShortcut("right")
                }
                .disabled(!playerUnlocked)

                let canStepFrame = playerUnlocked && !coordinator.playerEngine.state.isFailed
                Button("上一帧") {
                    _ = coordinator.handleSingleKeyShortcut(",")
                }
                .disabled(!canStepFrame)

                Button("下一帧") {
                    _ = coordinator.handleSingleKeyShortcut(".")
                }
                .disabled(!canStepFrame)

                Button("跳过片头") {
                    _ = coordinator.handleSingleKeyShortcut("tab")
                }
                .disabled(!playerUnlocked)

                Button("播放上一集") {
                    coordinator.triggerPreviousEpisode()
                }
                .disabled(!playerUnlocked || !coordinator.canPlayPreviousEpisode)

                Button("播放下一集") {
                    coordinator.triggerNextEpisode()
                }
                .disabled(!playerUnlocked || !coordinator.canPlayNextEpisode)

                Divider()

                Button("增大音量") {
                    _ = coordinator.handleSingleKeyShortcut("up")
                }
                .disabled(!playerUnlocked)

                Button("减小音量") {
                    _ = coordinator.handleSingleKeyShortcut("down")
                }
                .disabled(!playerUnlocked)

                Button(coordinator.playerEngine.isMuted ? "取消静音" : "静音") {
                    _ = coordinator.handleSingleKeyShortcut("m")
                }
                .disabled(!playerUnlocked)

                Divider()

                Button("降低播放速度") {
                    _ = coordinator.handleSingleKeyShortcut("[")
                }
                .disabled(!playerUnlocked)

                Button("提高播放速度") {
                    _ = coordinator.handleSingleKeyShortcut("]")
                }
                .disabled(!playerUnlocked)

                Button("恢复 1.0× 原速") {
                    _ = coordinator.handleSingleKeyShortcut("0")
                }
                .disabled(!playerUnlocked)

                Menu("播放倍速") {
                    ForEach([0.5, 0.75, 1.0, 1.25, 1.5, 2.0, 3.0], id: \.self) { spd in
                        Button {
                            coordinator.playerEngine.setSpeed(spd)
                        } label: {
                            if abs(coordinator.playerEngine.playbackSpeed - spd) < 0.01 {
                                Label(String(format: "%.2g×", spd), systemImage: "checkmark")
                            } else {
                                Text(String(format: "%.2g×", spd))
                            }
                        }
                    }
                }
                .disabled(!playerUnlocked)

                Divider()

                Button("切换音轨") {
                    _ = coordinator.handleSingleKeyShortcut("a")
                }
                .disabled(!playerUnlocked)

                Button("切换字幕轨道") {
                    _ = coordinator.handleSingleKeyShortcut("s")
                }
                .disabled(!playerUnlocked)

                Button("加载本地外挂字幕…") {
                    focusMainWorkbenchWindow()
                    presentOpenLocalSubtitlePanel()
                }
                .disabled(!playerUnlocked || coordinator.isKidsModeActive)

                Button("字幕提前 0.1 秒") {
                    _ = coordinator.handleSingleKeyShortcut("z")
                }
                .disabled(!playerUnlocked)

                Button("字幕延后 0.1 秒") {
                    _ = coordinator.handleSingleKeyShortcut("x")
                }
                .disabled(!playerUnlocked)

                Menu("画面比例") {
                    ForEach(FramaAspectMode.allCases) { mode in
                        Button {
                            coordinator.updateAspectModePreference(mode)
                        } label: {
                            if coordinator.playerEngine.aspectMode == mode {
                                Label(mode.label, systemImage: "checkmark")
                            } else {
                                Text(mode.label)
                            }
                        }
                    }
                }
                .disabled(!playerUnlocked)

                Button("进入 / 退出全屏") {
                    focusMainWorkbenchWindow()
                    coordinator.prepareEnterFullscreenFromMiniWindow()
                    let mainWin = NSApp.windows.first(where: { $0.identifier?.rawValue == "frama-main-workbench" }) ?? NSApp.keyWindow
                    mainWin?.toggleFullScreen(nil)
                }
                .disabled(!playerUnlocked)

                Menu("HDR 色调映射") {
                    ForEach(FramaToneMappingMode.allCases) { mode in
                        Button {
                            coordinator.updateToneMappingPreference(mode)
                        } label: {
                            if coordinator.playerEngine.toneMappingMode == mode {
                                Label(mode.title, systemImage: "checkmark")
                            } else {
                                Text(mode.title)
                            }
                        }
                    }
                }
                .disabled(!playerUnlocked)

                Divider()

                Button(coordinator.isPlayerPureCleanMode ? "显示播放控制栏" : "隐藏控制栏纯享模式") {
                    _ = coordinator.handleSingleKeyShortcut("h")
                }
                .disabled(!playerUnlocked)

                Button(coordinator.isPlayerInspectorVisible ? "收起播放检查器" : "显示播放检查器") {
                    coordinator.isPlayerInspectorVisible.toggle()
                }
                .keyboardShortcut("i", modifiers: [.command])
                .disabled(!playerUnlocked || coordinator.isMiniPlayerModeEnabled || coordinator.isCompactMacPlayerWindow)

                Button(coordinator.isFloatOnTopEnabled ? "取消窗口置顶" : "保持当前窗口置顶") {
                    coordinator.toggleFloatOnTopWithHUD()
                }
                .keyboardShortcut("t", modifiers: [.command, .shift])
                .disabled(!playerUnlocked)

                Button((coordinator.isMiniPlayerModeEnabled || coordinator.isCompactMacPlayerWindow) ? "还原标准播放窗口" : "切换迷你悬浮小窗") {
                    coordinator.toggleMiniPlayerMode()
                }
                .keyboardShortcut("m", modifiers: [.command, .shift])
                .disabled(!playerUnlocked)

                Button("保存当前画面无损截帧") {
                    Task { await coordinator.captureCurrentFrameWithFeedback() }
                }
                .keyboardShortcut("s", modifiers: [.command])
                .disabled(!playerUnlocked)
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
        .windowResizability(.contentSize)
    }

    @MainActor
    private func focusMainWorkbenchWindow() {
        if let mainWin = NSApp.windows.first(where: { $0.identifier?.rawValue == "frama-main-workbench" }) {
            mainWin.makeKeyAndOrderFront(nil)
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

    @MainActor
    private func presentOpenLocalSubtitlePanel() {
        guard coordinator.isPresentingPlayer, !coordinator.isKidsModeActive else { return }
        let panel = NSOpenPanel()
        panel.title = "加载外挂字幕文件"
        panel.prompt = "挂载字幕"
        panel.allowsMultipleSelection = false
        panel.canChooseDirectories = false
        panel.canChooseFiles = true
        panel.allowedContentTypes = FramaSubtitleContentTypes.allowed
        if panel.runModal() == .OK, let selectedURL = panel.url {
            coordinator.mountScopedLocalSubtitle(fileURL: selectedURL)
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
