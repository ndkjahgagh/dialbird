import Foundation
import AVFoundation
import UIKit
import SwiftUI
import DialbirdCore

/// Persistent per-slot render host owning the `CAMetalLayer` (`MPVKit` `vo=gpu-next` + `gpu-api=vulkan`
/// + `gpu-context=moltenvk`) and `AVPlayerLayer`, so SwiftUI surface transitions (`LiveGuideView` <->
/// `PlayerOverlayView`, compact preview <-> inspector sheet) re-parent this view without ever reallocating
/// or invalidating the underlying `CAMetalLayer` pointer (`wid`) while the slot is active.
final class AppleSlotRenderView: UIView {
    // MoltenVK negotiates pixel format, colorspace and EDR together when it creates
    // the swapchain. A stream metadata callback must never mutate a live layer.
    // An explicit sublayer also lets us preserve its last size during reparenting.
    let metalLayer = CAMetalLayer()
    private let avBackdrop = CALayer()
    let avPlayerLayer = AVPlayerLayer()
    private var avAspect: VideoAspectMode = .fit

    static func videoFrame(in bounds: CGRect, mode: VideoAspectMode) -> CGRect {
        let ratio: CGFloat
        switch mode {
        case .ratio169: ratio = 16.0 / 9
        case .ratio43: ratio = 4.0 / 3
        default: return bounds
        }
        let width = min(bounds.width, bounds.height * ratio)
        let height = width / ratio
        return CGRect(x: bounds.midX - width / 2, y: bounds.midY - height / 2, width: width, height: height)
    }

    func setAvAspect(_ mode: VideoAspectMode) {
        avAspect = mode
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        avPlayerLayer.videoGravity = ApplePlayerSlotHandle.videoGravity(for: mode)
        CATransaction.commit()
        setNeedsLayout()
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isUserInteractionEnabled = false

        layer.addSublayer(metalLayer)
        avBackdrop.backgroundColor = UIColor.black.cgColor
        avBackdrop.isHidden = true
        layer.addSublayer(avBackdrop)
        avPlayerLayer.backgroundColor = UIColor.black.cgColor
        avPlayerLayer.videoGravity = .resizeAspect
        avPlayerLayer.isHidden = true
        layer.addSublayer(avPlayerLayer)
        registerForTraitChanges([UITraitDisplayScale.self]) { (view: AppleSlotRenderView, _: UITraitCollection) in
            view.setNeedsLayout()
        }
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func presentAvPlayer(_ player: AVPlayer?, visible: Bool) {
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        // Cover the *entire* last Metal frame, including AV aspect-ratio bars.
        avBackdrop.isHidden = !visible
        avPlayerLayer.isHidden = !visible
        if avPlayerLayer.player !== player { avPlayerLayer.player = player }
        CATransaction.commit()
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        if window != nil { setNeedsLayout() }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        guard let window, bounds.width > 0, bounds.height > 0 else { return }
        let scale = window.screen.scale
        let targetDrawable = CGSize(
            width: (bounds.width * scale).rounded(),
            height: (bounds.height * scale).rounded()
        )
        guard targetDrawable.width >= 1, targetDrawable.height >= 1 else { return }
        CATransaction.begin()
        CATransaction.setDisableActions(true)
        defer { CATransaction.commit() }
        if metalLayer.contentsScale != scale { metalLayer.contentsScale = scale }
        if metalLayer.frame != bounds { metalLayer.frame = bounds }
        if avBackdrop.frame != bounds { avBackdrop.frame = bounds }
        if metalLayer.drawableSize != targetDrawable {
            metalLayer.drawableSize = targetDrawable
        }
        let targetFrame = Self.videoFrame(in: bounds, mode: avAspect)
        if avPlayerLayer.frame != targetFrame {
            avPlayerLayer.frame = targetFrame
        }
    }
}

/// Backing container view hosted inside SwiftUI slots (`VideoSlotSurface`) onto which `ApplePlaybackEngine`
/// re-parents the slot's persistent `AppleSlotRenderView` on iOS, iPadOS, and tvOS.
final class AppleVideoSurfaceView: UIView {
    weak var attachedEngine: ApplePlaybackEngine?
    var attachedSlotId: Int32 = -1
    var attachedAspectMode: VideoAspectMode?

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        clipsToBounds = true
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        for subview in subviews where subview is AppleSlotRenderView {
            if subview.frame != bounds {
                subview.frame = bounds
            }
        }
    }
}

/// SwiftUI view binding a concrete `ApplePlaybackEngine` slot ID (`0` = Primary / Guide preview, `0...3` = Multi-View).
struct VideoSlotSurface: UIViewRepresentable {
    let slotId: Int
    let engine: ApplePlaybackEngine
    let aspectMode: VideoAspectMode

    func makeUIView(context: Context) -> AppleVideoSurfaceView {
        let view = AppleVideoSurfaceView()
        engine.attachSurface(view, forSlotId: Int32(slotId), aspectMode: aspectMode)
        return view
    }

    func updateUIView(_ uiView: AppleVideoSurfaceView, context: Context) {
        let targetSlot = Int32(slotId)
        if let prevEngine = uiView.attachedEngine,
           (prevEngine !== engine || uiView.attachedSlotId != targetSlot),
           uiView.attachedSlotId >= 0 {
            prevEngine.detachSurface(uiView, forSlotId: uiView.attachedSlotId)
            uiView.attachedAspectMode = nil
        }
        // A-BUG-2: Skip no-op attachSurface layout churn when slot, engine, superview, and aspect are unchanged.
        if uiView.attachedEngine === engine,
           uiView.attachedSlotId == targetSlot,
           uiView.attachedAspectMode == aspectMode,
           uiView.subviews.contains(where: { $0 is AppleSlotRenderView }) {
            return
        }
        engine.attachSurface(uiView, forSlotId: targetSlot, aspectMode: aspectMode)
    }

    static func dismantleUIView(_ uiView: AppleVideoSurfaceView, coordinator: ()) {
        uiView.attachedEngine?.detachSurface(uiView, forSlotId: uiView.attachedSlotId)
        uiView.attachedEngine = nil
        uiView.attachedSlotId = -1
        uiView.attachedAspectMode = nil
    }
}
