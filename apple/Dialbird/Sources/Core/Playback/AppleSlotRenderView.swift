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

    override func layoutSubviews() {
        super.layoutSubviews()
        let scale = window?.screen.scale ?? 1.0
        metalLayer.contentsScale = scale
        metalLayer.drawableSize = CGSize(
            width: max(1, bounds.width * scale),
            height: max(1, bounds.height * scale)
        )
        avPlayerLayer.frame = bounds
    }
}

/// Backing container view hosted inside SwiftUI slots (`VideoSlotSurface`) onto which `ApplePlaybackEngine`
/// re-parents the slot's persistent `AppleSlotRenderView` on iOS, iPadOS, and tvOS.
final class AppleVideoSurfaceView: UIView {
    weak var attachedEngine: ApplePlaybackEngine?
    var attachedSlotId: Int32 = -1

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
        if let prevEngine = uiView.attachedEngine,
           (prevEngine !== engine || uiView.attachedSlotId != Int32(slotId)),
           uiView.attachedSlotId >= 0 {
            prevEngine.detachSurface(uiView, forSlotId: uiView.attachedSlotId)
        }
        engine.attachSurface(uiView, forSlotId: Int32(slotId), aspectMode: aspectMode)
    }

    static func dismantleUIView(_ uiView: AppleVideoSurfaceView, coordinator: ()) {
        uiView.attachedEngine?.detachSurface(uiView, forSlotId: uiView.attachedSlotId)
        uiView.attachedEngine = nil
        uiView.attachedSlotId = -1
    }
}
