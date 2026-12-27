import AVFoundation
import AVKit
import Foundation
import MediaPlayer

#if os(macOS)
import CoreAudio
import IOKit.pwr_mgt
#elseif os(iOS) || os(tvOS)
import UIKit
#endif

/// Prevents display & system idle sleep strictly while video playback is actively `.playing`,
/// and immediately releases the assertion on pause, end, failure, or deallocation.
public final class DisplaySleepPreventer: @unchecked Sendable {
    private let lock = NSLock()
    #if os(macOS)
    private var assertionID: IOPMAssertionID = IOPMAssertionID(0)
    #elseif os(iOS) || os(tvOS)
    private static let globalIdleLock = NSLock()
    private nonisolated(unsafe) static var activeIdleTimerLockCount: Int = 0
    #endif
    private var isHoldingAssertion = false

    public init() {}

    deinit {
        releaseAssertion()
    }

    public var hasActiveAssertion: Bool {
        lock.lock()
        defer { lock.unlock() }
        return isHoldingAssertion
    }

    public func update(for state: FramaPlaybackState, reason: String = "Frama Cinema Playback") {
        if state.isActivePlaying {
            acquireAssertion(reason: reason)
        } else {
            releaseAssertion()
        }
    }

    public func acquireAssertion(reason: String = "Frama Cinema Playback") {
        lock.lock()
        defer { lock.unlock() }
        guard !isHoldingAssertion else { return }

        #if os(macOS)
        var newID = IOPMAssertionID(0)
        let status = IOPMAssertionCreateWithName(
            kIOPMAssertionTypePreventUserIdleDisplaySleep as CFString,
            IOPMAssertionLevel(kIOPMAssertionLevelOn),
            reason as CFString,
            &newID
        )
        if status == kIOReturnSuccess {
            assertionID = newID
            isHoldingAssertion = true
        }
        #elseif os(iOS) || os(tvOS)
        isHoldingAssertion = true
        Self.globalIdleLock.lock()
        Self.activeIdleTimerLockCount += 1
        Self.globalIdleLock.unlock()
        // Re-read authoritative counter inside MainActor so rapid acquire/release Tasks NEVER apply out-of-order (`[C7-P2-01]`)!
        Task { @MainActor in
            UIApplication.shared.isIdleTimerDisabled = Self.hasActiveIdleTimerLock()
        }
        #endif
    }

    #if os(iOS) || os(tvOS)
    private static func hasActiveIdleTimerLock() -> Bool {
        globalIdleLock.lock()
        defer { globalIdleLock.unlock() }
        return activeIdleTimerLockCount > 0
    }
    #endif

    public func releaseAssertion() {
        lock.lock()
        defer { lock.unlock() }
        guard isHoldingAssertion else { return }

        #if os(macOS)
        IOPMAssertionRelease(assertionID)
        assertionID = IOPMAssertionID(0)
        isHoldingAssertion = false
        #elseif os(iOS) || os(tvOS)
        isHoldingAssertion = false
        Self.globalIdleLock.lock()
        Self.activeIdleTimerLockCount = max(0, Self.activeIdleTimerLockCount - 1)
        Self.globalIdleLock.unlock()
        Task { @MainActor in
            UIApplication.shared.isIdleTimerDisabled = Self.hasActiveIdleTimerLock()
        }
        #endif
    }
}

/// Real Apple `AVPictureInPictureController` coordinator (never fakes PiP state when unsupported).
@MainActor
public final class NativePictureInPictureController: NSObject, ObservableObject, AVPictureInPictureControllerDelegate {
    @Published public private(set) var isSupportedAndReady: Bool = false
    @Published public private(set) var isActive: Bool = false
    @Published public private(set) var isStarting: Bool = false

    public var isStartingOrActive: Bool {
        isStarting || isActive
    }
    @Published public private(set) var allowsAutomaticInlinePiP: Bool = true
    public var onDidStopPictureInPicture: (@MainActor () -> Void)?
    public var onFailedToStartPictureInPicture: (@MainActor (String) -> Void)?
    public var onRestoreUserInterface: (@MainActor () -> Void)?

    private var pipController: AVPictureInPictureController?
    private var readinessObservation: NSKeyValueObservation?
    private weak var boundSampleBufferLayer: AVSampleBufferDisplayLayer?

    public override init() {
        super.init()
    }

    public func setAutomaticInlinePiPEnabled(_ enabled: Bool) {
        allowsAutomaticInlinePiP = enabled
        #if os(iOS) || os(tvOS)
        pipController?.canStartPictureInPictureAutomaticallyFromInline = enabled
        #endif
    }

    public func bind(playerLayer: AVPlayerLayer) {
        guard AVPictureInPictureController.isPictureInPictureSupported() else {
            isSupportedAndReady = false
            pipController = nil
            boundSampleBufferLayer = nil
            return
        }
        if boundSampleBufferLayer == nil, pipController?.playerLayer === playerLayer {
            #if os(iOS) || os(tvOS)
            pipController?.canStartPictureInPictureAutomaticallyFromInline = allowsAutomaticInlinePiP
            #endif
            isSupportedAndReady = pipController?.isPictureInPicturePossible ?? false
            return
        }
        readinessObservation?.invalidate()
        boundSampleBufferLayer = nil
        let controller = AVPictureInPictureController(playerLayer: playerLayer)
        controller?.delegate = self
        #if os(iOS) || os(tvOS)
        controller?.canStartPictureInPictureAutomaticallyFromInline = allowsAutomaticInlinePiP
        #endif
        pipController = controller
        isSupportedAndReady = controller?.isPictureInPicturePossible ?? false
        readinessObservation = controller?.observe(\.isPictureInPicturePossible, options: [.initial, .new]) { [weak self] ctrl, _ in
            Task { @MainActor in
                self?.isSupportedAndReady = ctrl.isPictureInPicturePossible
            }
        }
    }

    public func bind(
        sampleBufferDisplayLayer: AVSampleBufferDisplayLayer,
        playbackDelegate: AVPictureInPictureSampleBufferPlaybackDelegate
    ) {
        guard AVPictureInPictureController.isPictureInPictureSupported() else {
            isSupportedAndReady = false
            pipController = nil
            boundSampleBufferLayer = nil
            return
        }
        if boundSampleBufferLayer === sampleBufferDisplayLayer, pipController != nil {
            #if os(iOS) || os(tvOS)
            pipController?.canStartPictureInPictureAutomaticallyFromInline = allowsAutomaticInlinePiP
            #endif
            isSupportedAndReady = pipController?.isPictureInPicturePossible ?? false
            return
        }
        readinessObservation?.invalidate()
        let contentSource = AVPictureInPictureController.ContentSource(
            sampleBufferDisplayLayer: sampleBufferDisplayLayer,
            playbackDelegate: playbackDelegate
        )
        let controller = AVPictureInPictureController(contentSource: contentSource)
        controller.delegate = self
        #if os(iOS) || os(tvOS)
        controller.canStartPictureInPictureAutomaticallyFromInline = allowsAutomaticInlinePiP
        #endif
        boundSampleBufferLayer = sampleBufferDisplayLayer
        pipController = controller
        isSupportedAndReady = controller.isPictureInPicturePossible
        readinessObservation = controller.observe(\.isPictureInPicturePossible, options: [.initial, .new]) { [weak self] ctrl, _ in
            Task { @MainActor in
                self?.isSupportedAndReady = ctrl.isPictureInPicturePossible
            }
        }
    }

    public func invalidatePlaybackState() {
        pipController?.invalidatePlaybackState()
    }

    public func toggle() -> Bool {
        guard let ctrl = pipController, AVPictureInPictureController.isPictureInPictureSupported() else {
            return false
        }
        if ctrl.isPictureInPictureActive {
            ctrl.stopPictureInPicture()
            return true
        }
        guard ctrl.isPictureInPicturePossible else {
            return false
        }
        ctrl.startPictureInPicture()
        return true
    }

    public func stopIfActive() {
        if let ctrl = pipController, ctrl.isPictureInPictureActive {
            ctrl.stopPictureInPicture()
        }
        isStarting = false
        isActive = false
    }

    public nonisolated func pictureInPictureControllerWillStartPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
        Task { @MainActor in
            self.isStarting = true
        }
    }

    public nonisolated func pictureInPictureControllerDidStartPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
        Task { @MainActor in
            self.isStarting = false
            self.isActive = true
        }
    }

    public nonisolated func pictureInPictureControllerDidStopPictureInPicture(_ pictureInPictureController: AVPictureInPictureController) {
        Task { @MainActor in
            self.isStarting = false
            self.isActive = false
            self.onDidStopPictureInPicture?()
        }
    }

    public nonisolated func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        restoreUserInterfaceForPictureInPictureStopWithCompletionHandler completionHandler: @escaping (Bool) -> Void
    ) {
        Task { @MainActor in
            self.onRestoreUserInterface?()
            completionHandler(true)
        }
    }

    public nonisolated func pictureInPictureController(
        _ pictureInPictureController: AVPictureInPictureController,
        failedToStartPictureInPictureWithError error: Error
    ) {
        let msg = error.localizedDescription
        Task { @MainActor in
            self.isStarting = false
            self.isActive = false
            self.onFailedToStartPictureInPicture?(msg)
        }
    }
}

/// Bridges `MPNowPlayingInfoCenter`, `MPRemoteCommandCenter` (macOS media keys & AirPods / iOS Lock Screen),
/// and iOS audio interruption / headphone unplug recovery while strictly respecting manual pause state.
@MainActor
public final class SystemNowPlayingController {
    public struct Callbacks {
        public var isCurrentlyPlaying: @MainActor () -> Bool
        public var onPlay: @MainActor () -> Void
        public var onPause: @MainActor () -> Void
        public var onTogglePlayPause: @MainActor () -> Void
        public var onSeekTo: @MainActor (Double) -> Void
        public var onSkipRelative: @MainActor (Double) -> Void
        public var onNextTrack: (@MainActor () -> Void)?

        public init(
            isCurrentlyPlaying: @escaping @MainActor () -> Bool,
            onPlay: @escaping @MainActor () -> Void,
            onPause: @escaping @MainActor () -> Void,
            onTogglePlayPause: @escaping @MainActor () -> Void,
            onSeekTo: @escaping @MainActor (Double) -> Void,
            onSkipRelative: @escaping @MainActor (Double) -> Void,
            onNextTrack: (@MainActor () -> Void)? = nil
        ) {
            self.isCurrentlyPlaying = isCurrentlyPlaying
            self.onPlay = onPlay
            self.onPause = onPause
            self.onTogglePlayPause = onTogglePlayPause
            self.onSeekTo = onSeekTo
            self.onSkipRelative = onSkipRelative
            self.onNextTrack = onNextTrack
        }
    }

    private var callbacks: Callbacks?
    private var commandTargets: [(MPRemoteCommand, Any)] = []
    private var observers: [NSObjectProtocol] = []
    private var wasPlayingBeforeInterruption = false
    #if os(iOS) || os(tvOS)
    private var activeAudioSessionEpoch: UInt64?
    #endif
    #if os(macOS)
    private var previousMacOutputDeviceID: AudioDeviceID = kAudioObjectUnknown
    private var previousMacOutputWasExternalOrHeadphone: Bool = false
    private var macDefaultOutputListenerBlock: AudioObjectPropertyListenerBlock?
    private var macDataSourceObservedDeviceID: AudioDeviceID = kAudioObjectUnknown
    private var macDataSourceListenerBlock: AudioObjectPropertyListenerBlock?
    #endif

    public init() {}

    deinit {
        for obs in observers {
            NotificationCenter.default.removeObserver(obs)
        }
        for (cmd, target) in commandTargets {
            cmd.removeTarget(target)
        }
        #if os(macOS)
        if let block = macDefaultOutputListenerBlock {
            Self.detachMacAudioRouteListener(block)
        }
        if macDataSourceObservedDeviceID != kAudioObjectUnknown, let dsBlock = macDataSourceListenerBlock {
            Self.detachMacDeviceDataSourceListener(deviceID: macDataSourceObservedDeviceID, block: dsBlock)
        }
        #endif
    }

    public func activate(callbacks: Callbacks) {
        deactivate()
        self.callbacks = callbacks
        let center = MPRemoteCommandCenter.shared()

        let playTarget = center.playCommand.addTarget { [weak self] _ in
            Task { @MainActor in
                self?.wasPlayingBeforeInterruption = false
                self?.callbacks?.onPlay()
            }
            return .success
        }
        center.playCommand.isEnabled = true
        commandTargets.append((center.playCommand, playTarget))

        let pauseTarget = center.pauseCommand.addTarget { [weak self] _ in
            Task { @MainActor in
                self?.wasPlayingBeforeInterruption = false
                self?.callbacks?.onPause()
            }
            return .success
        }
        center.pauseCommand.isEnabled = true
        commandTargets.append((center.pauseCommand, pauseTarget))

        let toggleTarget = center.togglePlayPauseCommand.addTarget { [weak self] _ in
            Task { @MainActor in
                guard let self else { return }
                if self.callbacks?.isCurrentlyPlaying() == true {
                    self.wasPlayingBeforeInterruption = false
                }
                self.callbacks?.onTogglePlayPause()
            }
            return .success
        }
        center.togglePlayPauseCommand.isEnabled = true
        commandTargets.append((center.togglePlayPauseCommand, toggleTarget))

        center.skipForwardCommand.preferredIntervals = [10]
        let fwdTarget = center.skipForwardCommand.addTarget { [weak self] event in
            let step = (event as? MPSkipIntervalCommandEvent)?.interval ?? 10
            Task { @MainActor in self?.callbacks?.onSkipRelative(step) }
            return .success
        }
        center.skipForwardCommand.isEnabled = true
        commandTargets.append((center.skipForwardCommand, fwdTarget))

        center.skipBackwardCommand.preferredIntervals = [10]
        let bwdTarget = center.skipBackwardCommand.addTarget { [weak self] event in
            let step = (event as? MPSkipIntervalCommandEvent)?.interval ?? 10
            Task { @MainActor in self?.callbacks?.onSkipRelative(-step) }
            return .success
        }
        center.skipBackwardCommand.isEnabled = true
        commandTargets.append((center.skipBackwardCommand, bwdTarget))

        let seekTarget = center.changePlaybackPositionCommand.addTarget { [weak self] event in
            guard let posEvent = event as? MPChangePlaybackPositionCommandEvent else {
                return .commandFailed
            }
            Task { @MainActor in self?.callbacks?.onSeekTo(posEvent.positionTime) }
            return .success
        }
        center.changePlaybackPositionCommand.isEnabled = true
        commandTargets.append((center.changePlaybackPositionCommand, seekTarget))

        if callbacks.onNextTrack != nil {
            let nextTarget = center.nextTrackCommand.addTarget { [weak self] _ in
                Task { @MainActor in self?.callbacks?.onNextTrack?() }
                return .success
            }
            center.nextTrackCommand.isEnabled = true
            commandTargets.append((center.nextTrackCommand, nextTarget))
        } else {
            center.nextTrackCommand.isEnabled = false
        }

        #if os(macOS)
        configureMacAudioRouteDisconnectListener()
        #elseif os(iOS) || os(tvOS)
        configureAudioSessionAndInterruptionObservers()
        #endif
    }

    public func updateNowPlaying(
        title: String,
        subtitle: String?,
        currentSec: Double,
        durationSec: Double,
        playbackRate: Double,
        isPlaying: Bool,
        artworkData: Data? = nil
    ) {
        var info: [String: Any] = [
            MPMediaItemPropertyTitle: title,
            MPNowPlayingInfoPropertyElapsedPlaybackTime: max(0, currentSec),
            MPMediaItemPropertyPlaybackDuration: max(1, durationSec),
            MPNowPlayingInfoPropertyPlaybackRate: isPlaying ? playbackRate : 0.0,
            MPNowPlayingInfoPropertyDefaultPlaybackRate: 1.0,
        ]
        if let subtitle, !subtitle.isEmpty {
            info[MPMediaItemPropertyArtist] = subtitle
        }
        if let artworkData {
            #if os(macOS)
            if let img = NSImage(data: artworkData) {
                let size = img.size.width > 0 ? img.size : CGSize(width: 320, height: 480)
                info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: size) { _ in img }
            }
            #elseif canImport(UIKit)
            if let img = UIImage(data: artworkData) {
                let size = img.size.width > 0 ? img.size : CGSize(width: 320, height: 480)
                info[MPMediaItemPropertyArtwork] = MPMediaItemArtwork(boundsSize: size) { _ in img }
            }
            #endif
        }
        MPNowPlayingInfoCenter.default().nowPlayingInfo = info
        #if os(macOS)
        MPNowPlayingInfoCenter.default().playbackState = isPlaying ? .playing : .paused
        #endif
    }

    public func notifyManualPause() {
        wasPlayingBeforeInterruption = false
    }

    public func clearNowPlayingMetadataOnly() {
        MPNowPlayingInfoCenter.default().nowPlayingInfo = nil
        #if os(macOS)
        MPNowPlayingInfoCenter.default().playbackState = .stopped
        #endif
    }

    public func deactivate() {
        for (cmd, target) in commandTargets {
            cmd.removeTarget(target)
            cmd.isEnabled = false
        }
        commandTargets.removeAll()
        for obs in observers {
            NotificationCenter.default.removeObserver(obs)
        }
        observers.removeAll()
        wasPlayingBeforeInterruption = false
        callbacks = nil
        clearNowPlayingMetadataOnly()
        #if os(macOS)
        removeMacAudioRouteDisconnectListener()
        #elseif os(iOS) || os(tvOS)
        if let epoch = activeAudioSessionEpoch {
            activeAudioSessionEpoch = nil
            FramaAudioSessionCoordinator.shared.deactivatePlaybackSession(epoch: epoch)
        }
        #endif
    }

    #if os(macOS)
    private static func currentMacDefaultOutputDeviceID() -> AudioDeviceID {
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var devID: AudioDeviceID = kAudioObjectUnknown
        var size = UInt32(MemoryLayout<AudioDeviceID>.size)
        let status = AudioObjectGetPropertyData(
            AudioObjectID(kAudioObjectSystemObject),
            &addr,
            0,
            nil,
            &size,
            &devID
        )
        return (status == noErr) ? devID : kAudioObjectUnknown
    }

    private static func isMacAudioDeviceAlive(_ deviceID: AudioDeviceID) -> Bool {
        guard deviceID != kAudioObjectUnknown else { return false }
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyDeviceIsAlive,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var alive: UInt32 = 0
        var size = UInt32(MemoryLayout<UInt32>.size)
        let status = AudioObjectGetPropertyData(deviceID, &addr, 0, nil, &size, &alive)
        return status == noErr && alive != 0
    }

    private static func isMacOutputExternalOrHeadphone(_ deviceID: AudioDeviceID) -> Bool {
        guard deviceID != kAudioObjectUnknown else { return false }
        var transportAddr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyTransportType,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        var transport: UInt32 = 0
        var tSize = UInt32(MemoryLayout<UInt32>.size)
        if AudioObjectGetPropertyData(deviceID, &transportAddr, 0, nil, &tSize, &transport) == noErr {
            if transport == kAudioDeviceTransportTypeBluetooth
                || transport == kAudioDeviceTransportTypeBluetoothLE
                || transport == kAudioDeviceTransportTypeUSB
                || transport == kAudioDeviceTransportTypeAirPlay
                || transport == kAudioDeviceTransportTypeThunderbolt
                || transport == kAudioDeviceTransportTypeDisplayPort
                || transport == kAudioDeviceTransportTypeHDMI
            {
                return true
            }
        }
        var srcAddr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyDataSource,
            mScope: kAudioDevicePropertyScopeOutput,
            mElement: kAudioObjectPropertyElementMain
        )
        var dataSource: UInt32 = 0
        var sSize = UInt32(MemoryLayout<UInt32>.size)
        if AudioObjectGetPropertyData(deviceID, &srcAddr, 0, nil, &sSize, &dataSource) == noErr {
            // 'hdpn' fourCC = 0x6864706e (wired 3.5mm headphones on built-in Mac audio)
            if dataSource == 0x6864_706E {
                return true
            }
        }
        return false
    }

    private func handleMacOutputRouteEvaluation() {
        let oldDev = self.previousMacOutputDeviceID
        let oldWasExternal = self.previousMacOutputWasExternalOrHeadphone
        let newDev = Self.currentMacDefaultOutputDeviceID()
        let newIsExternal = Self.isMacOutputExternalOrHeadphone(newDev)
        self.previousMacOutputDeviceID = newDev
        self.previousMacOutputWasExternalOrHeadphone = newIsExternal

        if newDev != self.macDataSourceObservedDeviceID {
            self.bindMacDataSourceListener(to: newDev)
        }

        let oldDisconnected = (oldDev != kAudioObjectUnknown && oldDev != newDev && !Self.isMacAudioDeviceAlive(oldDev))
        let headphoneUnpluggedToSpeaker = (oldWasExternal && !newIsExternal)
        if (oldDisconnected || headphoneUnpluggedToSpeaker),
           self.callbacks?.isCurrentlyPlaying() == true
        {
            self.wasPlayingBeforeInterruption = false
            self.callbacks?.onPause()
        }
    }

    private func bindMacDataSourceListener(to deviceID: AudioDeviceID) {
        if macDataSourceObservedDeviceID != kAudioObjectUnknown, let dsBlock = macDataSourceListenerBlock {
            Self.detachMacDeviceDataSourceListener(deviceID: macDataSourceObservedDeviceID, block: dsBlock)
            macDataSourceObservedDeviceID = kAudioObjectUnknown
            macDataSourceListenerBlock = nil
        }
        guard deviceID != kAudioObjectUnknown else { return }
        var srcAddr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyDataSource,
            mScope: kAudioDevicePropertyScopeOutput,
            mElement: kAudioObjectPropertyElementMain
        )
        guard AudioObjectHasProperty(deviceID, &srcAddr) else { return }
        let dsBlock: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            Task { @MainActor [weak self] in
                self?.handleMacOutputRouteEvaluation()
            }
        }
        if AudioObjectAddPropertyListenerBlock(deviceID, &srcAddr, DispatchQueue.main, dsBlock) == noErr {
            macDataSourceObservedDeviceID = deviceID
            macDataSourceListenerBlock = dsBlock
        }
    }

    private func configureMacAudioRouteDisconnectListener() {
        removeMacAudioRouteDisconnectListener()
        let initialDev = Self.currentMacDefaultOutputDeviceID()
        previousMacOutputDeviceID = initialDev
        previousMacOutputWasExternalOrHeadphone = Self.isMacOutputExternalOrHeadphone(initialDev)
        bindMacDataSourceListener(to: initialDev)

        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        let block: AudioObjectPropertyListenerBlock = { [weak self] _, _ in
            Task { @MainActor [weak self] in
                self?.handleMacOutputRouteEvaluation()
            }
        }
        let status = AudioObjectAddPropertyListenerBlock(
            AudioObjectID(kAudioObjectSystemObject),
            &addr,
            DispatchQueue.main,
            block
        )
        if status == noErr {
            macDefaultOutputListenerBlock = block
        }
    }

    private nonisolated static func detachMacAudioRouteListener(_ block: @escaping AudioObjectPropertyListenerBlock) {
        var addr = AudioObjectPropertyAddress(
            mSelector: kAudioHardwarePropertyDefaultOutputDevice,
            mScope: kAudioObjectPropertyScopeGlobal,
            mElement: kAudioObjectPropertyElementMain
        )
        _ = AudioObjectRemovePropertyListenerBlock(
            AudioObjectID(kAudioObjectSystemObject),
            &addr,
            DispatchQueue.main,
            block
        )
    }

    private nonisolated static func detachMacDeviceDataSourceListener(
        deviceID: AudioDeviceID,
        block: @escaping AudioObjectPropertyListenerBlock
    ) {
        var srcAddr = AudioObjectPropertyAddress(
            mSelector: kAudioDevicePropertyDataSource,
            mScope: kAudioDevicePropertyScopeOutput,
            mElement: kAudioObjectPropertyElementMain
        )
        _ = AudioObjectRemovePropertyListenerBlock(
            deviceID,
            &srcAddr,
            DispatchQueue.main,
            block
        )
    }

    private func removeMacAudioRouteDisconnectListener() {
        if macDataSourceObservedDeviceID != kAudioObjectUnknown, let dsBlock = macDataSourceListenerBlock {
            let dev = macDataSourceObservedDeviceID
            macDataSourceObservedDeviceID = kAudioObjectUnknown
            macDataSourceListenerBlock = nil
            Self.detachMacDeviceDataSourceListener(deviceID: dev, block: dsBlock)
        }
        guard let block = macDefaultOutputListenerBlock else { return }
        macDefaultOutputListenerBlock = nil
        Self.detachMacAudioRouteListener(block)
    }
    #endif

    #if os(iOS) || os(tvOS)
    private func configureAudioSessionAndInterruptionObservers() {
        let audioSession = AVAudioSession.sharedInstance()
        let sessionEpoch = FramaAudioSessionCoordinator.shared.activatePlaybackSession()
        activeAudioSessionEpoch = sessionEpoch

        let nc = NotificationCenter.default
        let intObs = nc.addObserver(
            forName: AVAudioSession.interruptionNotification,
            object: audioSession,
            queue: .main
        ) { [weak self] note in
            guard let userInfo = note.userInfo,
                  let rawType = userInfo[AVAudioSessionInterruptionTypeKey] as? UInt,
                  let type = AVAudioSession.InterruptionType(rawValue: rawType)
            else { return }
            let rawOpts = userInfo[AVAudioSessionInterruptionOptionKey] as? UInt ?? 0
            let shouldResume = AVAudioSession.InterruptionOptions(rawValue: rawOpts).contains(.shouldResume)
            Task { @MainActor in
                guard let self else { return }
                switch type {
                case .began:
                    // Record actual active-playing state BEFORE pausing (never auto-resume manually paused movies!)
                    self.wasPlayingBeforeInterruption = self.callbacks?.isCurrentlyPlaying() ?? false
                    if self.wasPlayingBeforeInterruption {
                        self.callbacks?.onPause()
                    }
                case .ended:
                    if shouldResume && self.wasPlayingBeforeInterruption, let currentEpoch = self.activeAudioSessionEpoch {
                        self.wasPlayingBeforeInterruption = false
                        // Re-activate AVAudioSession on the single serialized audio session coordinator (`[CD-P1-03]`)
                        FramaAudioSessionCoordinator.shared.reactivateIfCurrent(epoch: currentEpoch) { [weak self] in
                            Task { @MainActor [weak self] in
                                guard let self, self.activeAudioSessionEpoch == currentEpoch else { return }
                                self.callbacks?.onPlay()
                            }
                        }
                    } else {
                        self.wasPlayingBeforeInterruption = false
                    }
                @unknown default:
                    break
                }
            }
        }
        observers.append(intObs)

        let routeObs = nc.addObserver(
            forName: AVAudioSession.routeChangeNotification,
            object: audioSession,
            queue: .main
        ) { [weak self] note in
            guard let userInfo = note.userInfo,
                  let rawReason = userInfo[AVAudioSessionRouteChangeReasonKey] as? UInt,
                  let reason = AVAudioSession.RouteChangeReason(rawValue: rawReason),
                  reason == .oldDeviceUnavailable
            else { return }
            Task { @MainActor in
                self?.wasPlayingBeforeInterruption = false
                self?.callbacks?.onPause()
            }
        }
        observers.append(routeObs)
    }
    #endif
}

#if os(iOS)
/// Drives real iOS hardware output volume via an in-bounds `MPVolumeView` slider (`alpha = 0.011 > 0.01`)
/// pre-attached on player appear so iOS reliably suppresses the system side volume HUD during right-edge
/// gesture adjustments while avoiding first-frame layout lag (`[UX-02]`).
@MainActor
public final class SystemVolumeBridge {
    public static let shared = SystemVolumeBridge()
    private let volumeView = MPVolumeView(frame: CGRect(x: 0, y: 0, width: 1, height: 1))

    private init() {
        volumeView.clipsToBounds = true
        volumeView.alpha = 0.011
        volumeView.isUserInteractionEnabled = false
    }

    public var currentPercent: Double {
        Double(AVAudioSession.sharedInstance().outputVolume) * 100.0
    }

    public func attachToActiveWindowIfNeeded() {
        guard (volumeView.window == nil || volumeView.window?.isKeyWindow == false),
              let window = UIApplication.shared.connectedScenes
                  .compactMap({ $0 as? UIWindowScene })
                  .flatMap(\.windows)
                  .first(where: \.isKeyWindow)
        else { return }
        if volumeView.window !== window {
            volumeView.removeFromSuperview()
            window.addSubview(volumeView)
            volumeView.layoutIfNeeded()
        }
    }

    public func setSystemVolume(percent: Double) -> Bool {
        let target = Float(max(0.0, min(1.0, percent / 100.0)))
        attachToActiveWindowIfNeeded()
        if let slider = volumeView.subviews.compactMap({ $0 as? UISlider }).first {
            slider.setValue(target, animated: false)
            slider.sendActions(for: .valueChanged)
            return true
        }
        return false
    }
}
#endif

#if os(iOS) || os(tvOS)
/// Single serialized `AVAudioSession` coordinator with monotonic epoch fencing (`[CD-P1-03]`).
/// Guarantees that every `setCategory` / `setActive(true/false)` executes off the main thread in strict FIFO order
/// and that a stale `deactivate(epoch:)` from an older playback session can NEVER tear down a newly started session.
public final class FramaAudioSessionCoordinator: @unchecked Sendable {
    public static let shared = FramaAudioSessionCoordinator()

    private let queue = DispatchQueue(
        label: "io.github.luissuarez.frama.audiosession",
        qos: .userInitiated
    )
    private let stateLock = NSLock()
    private var activeEpoch: UInt64 = 0
    private var isActiveDesired: Bool = false

    private init() {}

    @discardableResult
    public func activatePlaybackSession() -> UInt64 {
        stateLock.lock()
        activeEpoch &+= 1
        let epoch = activeEpoch
        isActiveDesired = true
        stateLock.unlock()

        queue.async { [weak self] in
            guard let self, self.isCurrentActiveEpoch(epoch) else { return }
            let session = AVAudioSession.sharedInstance()
            try? session.setCategory(.playback, mode: .moviePlayback, policy: .longFormVideo)
            try? session.setActive(true)
        }
        return epoch
    }

    public func ensureActiveForRendering() {
        stateLock.lock()
        let epoch = activeEpoch
        let desired = isActiveDesired
        stateLock.unlock()

        queue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let stillValid = (epoch == self.activeEpoch) && (desired || self.isActiveDesired)
            self.stateLock.unlock()
            guard stillValid else { return }
            try? AVAudioSession.sharedInstance().setActive(true)
        }
    }

    public func reactivateIfCurrent(epoch: UInt64, completion: @escaping @Sendable () -> Void) {
        queue.async { [weak self] in
            guard let self, self.isCurrentActiveEpoch(epoch) else { return }
            try? AVAudioSession.sharedInstance().setActive(true)
            completion()
        }
    }

    public func deactivatePlaybackSession(epoch: UInt64) {
        stateLock.lock()
        guard epoch == activeEpoch else {
            stateLock.unlock()
            return
        }
        isActiveDesired = false
        stateLock.unlock()

        queue.async { [weak self] in
            guard let self else { return }
            self.stateLock.lock()
            let shouldDeactivate = (epoch == self.activeEpoch) && !self.isActiveDesired
            self.stateLock.unlock()
            guard shouldDeactivate else { return }
            try? AVAudioSession.sharedInstance().setActive(false, options: [.notifyOthersOnDeactivation])
        }
    }

    private func isCurrentActiveEpoch(_ epoch: UInt64) -> Bool {
        stateLock.lock()
        defer { stateLock.unlock() }
        return epoch == activeEpoch && isActiveDesired
    }
}
#endif
