import AVFoundation
import AVKit
import Foundation
import QuartzCore
import SwiftUI

#if os(macOS)
import AppKit
#elseif os(iOS) || os(tvOS)
import UIKit
#endif

/// Hosts the player engine's persistent `renderMetalLayer` (macOS), `sampleBufferDisplayLayer` (iOS/iPadOS),
/// or `AVPlayerLayer` (tvOS / macOS PiP) without creating dangling layer handles across rotation or SwiftUI rebuilds.
@MainActor
public final class FramaMetalContainerView: PlatformBaseView {
    public let pipPlayerLayer = AVPlayerLayer()
    private weak var boundEngine: MpvMetalPlayerEngine?
    private var lastAppliedAspectMode: FramaAspectMode?
    private var lastReportedEDRHeadroom: Double = 0

    public override init(frame frameRect: CGRect) {
        super.init(frame: frameRect)
        pipPlayerLayer.videoGravity = .resizeAspect
        #if os(macOS)
        wantsLayer = true
        layer = CALayer()
        layer?.backgroundColor = CGColor(red: 0, green: 0, blue: 0, alpha: 1)
        layerContentsRedrawPolicy = .duringViewResize
        #else
        backgroundColor = .black
        #endif
    }

    @available(*, unavailable)
    public required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    public func bind(to engine: MpvMetalPlayerEngine) {
        let engineChanged = (boundEngine !== engine)
        boundEngine = engine
        if pipPlayerLayer.player !== engine.pipCompanionPlayer {
            pipPlayerLayer.player = engine.pipCompanionPlayer
        }

        var attachedNewSublayer = false
        #if os(macOS)
        if let rootLayer = self.layer {
            if pipPlayerLayer.superlayer !== rootLayer {
                pipPlayerLayer.removeFromSuperlayer()
                pipPlayerLayer.opacity = 0.001 // Keeps AVPictureInPictureController eligible on macOS
                rootLayer.addSublayer(pipPlayerLayer)
                attachedNewSublayer = true
            }
            if engine.renderMetalLayer.superlayer !== rootLayer {
                engine.renderMetalLayer.removeFromSuperlayer()
                rootLayer.addSublayer(engine.renderMetalLayer)
                attachedNewSublayer = true
            }
        }
        #elseif os(iOS)
        if engine.sampleBufferDisplayLayer.superlayer !== self.layer {
            engine.sampleBufferDisplayLayer.removeFromSuperlayer()
            self.layer.addSublayer(engine.sampleBufferDisplayLayer)
            attachedNewSublayer = true
        }
        #else
        if pipPlayerLayer.superlayer !== self.layer {
            pipPlayerLayer.removeFromSuperlayer()
            self.layer.addSublayer(pipPlayerLayer)
            attachedNewSublayer = true
        }
        #endif

        let aspectChanged = (lastAppliedAspectMode != engine.aspectMode)
        if engineChanged || attachedNewSublayer || aspectChanged {
            lastAppliedAspectMode = engine.aspectMode
            syncScaleAndDrawableSize()
        }
        if engineChanged || attachedNewSublayer {
            reportEDRHeadroomIfChanged(force: true)
        }
    }

    private func reportEDRHeadroomIfChanged(force: Bool = false) {
        guard let engine = boundEngine else { return }
        let headroom = currentEDRHeadroom
        guard force || abs(headroom - lastReportedEDRHeadroom) > 0.02 else { return }
        lastReportedEDRHeadroom = headroom
        DispatchQueue.main.async { [weak engine] in
            engine?.updateDisplayEDRHeadroom(headroom)
        }
    }

    public func unbind() {
        if let engine = boundEngine {
            #if os(macOS)
            if engine.renderMetalLayer.superlayer === self.layer {
                engine.renderMetalLayer.removeFromSuperlayer()
            }
            #elseif os(iOS)
            if engine.sampleBufferDisplayLayer.superlayer === self.layer {
                engine.sampleBufferDisplayLayer.removeFromSuperlayer()
            }
            #endif
        }
        pipPlayerLayer.removeFromSuperlayer()
        pipPlayerLayer.player = nil
        boundEngine = nil
        lastAppliedAspectMode = nil
        lastReportedEDRHeadroom = 0
    }

    #if os(macOS)
    public override func viewDidMoveToWindow() {
        super.viewDidMoveToWindow()
        syncScaleAndDrawableSize()
        reportEDRHeadroomIfChanged(force: true)
    }

    public override func viewDidChangeBackingProperties() {
        super.viewDidChangeBackingProperties()
        syncScaleAndDrawableSize()
        reportEDRHeadroomIfChanged()
    }

    public override func layout() {
        super.layout()
        syncScaleAndDrawableSize()
    }

    public var currentEDRHeadroom: Double {
        let screen = window?.screen ?? NSScreen.main
        let headroom = Double(screen?.maximumExtendedDynamicRangeColorComponentValue ?? 1.0)
        let potential = Double(screen?.maximumPotentialExtendedDynamicRangeColorComponentValue ?? 1.0)
        return max(1.0, max(headroom, potential))
    }

    private func syncScaleAndDrawableSize() {
        let scale = window?.backingScaleFactor ?? NSScreen.main?.backingScaleFactor ?? 2.0
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        pipPlayerLayer.frame = bounds
        if let metalLayer = boundEngine?.renderMetalLayer {
            metalLayer.contentsScale = scale
            metalLayer.frame = bounds
            metalLayer.drawableSize = CGSize(
                width: max(1.0, bounds.width * scale),
                height: max(1.0, bounds.height * scale)
            )
        }
        CATransaction.commit()
    }
    #else
    public override func didMoveToWindow() {
        super.didMoveToWindow()
        syncScaleAndDrawableSize()
        reportEDRHeadroomIfChanged(force: true)
    }

    public override func layoutSubviews() {
        super.layoutSubviews()
        syncScaleAndDrawableSize()
    }

    public var currentEDRHeadroom: Double {
        let screen = window?.windowScene?.screen ?? UIScreen.main
        return max(1.0, Double(screen.potentialEDRHeadroom))
    }

    private func syncScaleAndDrawableSize() {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        let targetRect: CGRect
        let gravity: AVLayerVideoGravity
        let clipToBounds: Bool
        switch boundEngine?.aspectMode ?? .fit {
        case .fit:
            targetRect = bounds
            clipToBounds = false
            gravity = .resizeAspect
        case .fill:
            targetRect = bounds
            clipToBounds = true
            gravity = .resizeAspectFill
        case .widescreen16x9:
            // Center an exact 16:9 viewport inside bounds and use `.resizeAspectFill` so subjects NEVER stretch!
            let containerW = max(1, bounds.width)
            let containerH = max(1, bounds.height)
            let targetRatio: CGFloat = 16.0 / 9.0
            if containerW / containerH > targetRatio {
                let w = containerH * targetRatio
                targetRect = CGRect(x: (containerW - w) * 0.5, y: 0, width: w, height: containerH)
            } else {
                let h = containerW / targetRatio
                targetRect = CGRect(x: 0, y: (containerH - h) * 0.5, width: containerW, height: h)
            }
            clipToBounds = true
            gravity = .resizeAspectFill
        }
        #if os(iOS)
        if let sbLayer = boundEngine?.sampleBufferDisplayLayer {
            sbLayer.frame = targetRect
            sbLayer.masksToBounds = clipToBounds
            sbLayer.videoGravity = gravity
        }
        #else
        pipPlayerLayer.frame = targetRect
        pipPlayerLayer.masksToBounds = clipToBounds
        pipPlayerLayer.videoGravity = gravity
        #endif
        CATransaction.commit()
    }
    #endif
}

#if os(macOS)
public typealias PlatformBaseView = NSView

public struct FramaVideoSurfaceView: NSViewRepresentable {
    public let engine: MpvMetalPlayerEngine
    public var onPiPLayerReady: ((AVPlayerLayer) -> Void)?
    public var onSampleBufferPiPReady: ((AVSampleBufferDisplayLayer, AVPictureInPictureSampleBufferPlaybackDelegate) -> Void)?

    public init(
        engine: MpvMetalPlayerEngine,
        onPiPLayerReady: ((AVPlayerLayer) -> Void)? = nil,
        onSampleBufferPiPReady: ((AVSampleBufferDisplayLayer, AVPictureInPictureSampleBufferPlaybackDelegate) -> Void)? = nil
    ) {
        self.engine = engine
        self.onPiPLayerReady = onPiPLayerReady
        self.onSampleBufferPiPReady = onSampleBufferPiPReady
    }

    public func makeNSView(context: Context) -> FramaMetalContainerView {
        let view = FramaMetalContainerView(frame: .zero)
        view.bind(to: engine)
        onPiPLayerReady?(view.pipPlayerLayer)
        return view
    }

    public func updateNSView(_ nsView: FramaMetalContainerView, context: Context) {
        nsView.bind(to: engine)
    }

    public static func dismantleNSView(_ nsView: FramaMetalContainerView, coordinator: ()) {
        nsView.unbind()
    }
}
#else
public typealias PlatformBaseView = UIView

public struct FramaVideoSurfaceView: UIViewRepresentable {
    public let engine: MpvMetalPlayerEngine
    public var onPiPLayerReady: ((AVPlayerLayer) -> Void)?
    public var onSampleBufferPiPReady: ((AVSampleBufferDisplayLayer, AVPictureInPictureSampleBufferPlaybackDelegate) -> Void)?

    public init(
        engine: MpvMetalPlayerEngine,
        onPiPLayerReady: ((AVPlayerLayer) -> Void)? = nil,
        onSampleBufferPiPReady: ((AVSampleBufferDisplayLayer, AVPictureInPictureSampleBufferPlaybackDelegate) -> Void)? = nil
    ) {
        self.engine = engine
        self.onPiPLayerReady = onPiPLayerReady
        self.onSampleBufferPiPReady = onSampleBufferPiPReady
    }

    public func makeUIView(context: Context) -> FramaMetalContainerView {
        let view = FramaMetalContainerView(frame: .zero)
        view.bind(to: engine)
        #if os(iOS)
        if let delegate = engine.sampleBufferPiPDelegate {
            onSampleBufferPiPReady?(engine.sampleBufferDisplayLayer, delegate)
        }
        #else
        onPiPLayerReady?(view.pipPlayerLayer)
        #endif
        return view
    }

    public func updateUIView(_ uiView: FramaMetalContainerView, context: Context) {
        uiView.bind(to: engine)
    }

    public static func dismantleUIView(_ uiView: FramaMetalContainerView, coordinator: ()) {
        uiView.unbind()
    }
}
#endif
