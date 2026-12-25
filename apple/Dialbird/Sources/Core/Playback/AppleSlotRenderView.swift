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
    override class var layerClass: AnyClass { CAMetalLayer.self }

    var metalLayer: CAMetalLayer {
        if let metal = layer as? CAMetalLayer {
            return metal
        }
        assertionFailure("Expected CAMetalLayer from AppleSlotRenderView.layerClass")
        return CAMetalLayer()
    }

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
        avPlayerLayer.videoGravity = ApplePlayerSlotHandle.videoGravity(for: mode)
        setNeedsLayout()
    }

    override init(frame: CGRect) {
        super.init(frame: frame)
        backgroundColor = .black
        isUserInteractionEnabled = false

        avPlayerLayer.backgroundColor = UIColor.black.cgColor
        avPlayerLayer.videoGravity = .resizeAspect
        avPlayerLayer.isHidden = true
        layer.addSublayer(avPlayerLayer)
    }

    required init?(coder: NSCoder) {
        fatalError("init(coder:) has not been implemented")
    }

    func configureMetalLayerForHdr(enabled: Bool) {
        if enabled {
            if metalLayer.pixelFormat != .rgba16Float {
                metalLayer.pixelFormat = .rgba16Float
            }
        } else {
            if metalLayer.pixelFormat != .bgra8Unorm {
                metalLayer.pixelFormat = .bgra8Unorm
            }
        }
        #if !os(tvOS)
        if metalLayer.wantsExtendedDynamicRangeContent != enabled {
            metalLayer.wantsExtendedDynamicRangeContent = enabled
        }
        #endif
    }

    override func didMoveToWindow() {
        super.didMoveToWindow()
        // A-BUG-2: Sync CAMetalLayer contentsScale once attached to a Retina / 4K window.
        if window != nil {
            setNeedsLayout()
        }
    }

    override func layoutSubviews() {
        super.layoutSubviews()
        let scale = window?.screen.scale ?? 1.0
        if metalLayer.contentsScale != scale {
            metalLayer.contentsScale = scale
        }
        let targetDrawable = CGSize(
            width: max(1, bounds.width * scale),
            height: max(1, bounds.height * scale)
        )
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
