import SwiftUI
import UIKit
import DialbirdCore

struct DialbirdTheme {
    let tokens: DialbirdPaletteTokenSet
    let isTv: Bool

    var isDark: Bool { tokens.isDark }
    var canvas: Color { Self.color(tokens.canvas) }
    var drawer: Color { Self.color(tokens.drawer) }
    var card: Color { Self.color(tokens.card) }
    var cardFocused: Color { Self.color(tokens.cardFocused) }
    var pillIdle: Color { Self.color(tokens.pillIdle) }
    var pillTextIdle: Color { Self.color(tokens.pillTextIdle) }
    var textPrimary: Color { Self.color(tokens.textPrimary) }
    var onAccent: Color { Self.color(tokens.onAccent) }
    var textMuted: Color { Self.color(tokens.textMuted) }
    var textSubtle: Color { Self.color(tokens.textSubtle) }
    var accent: Color { Self.color(tokens.accent) }
    var accentText: Color { Self.color(tokens.accentText) }
    var liveGreen: Color { Self.color(tokens.liveGreen) }
    var error: Color { Self.color(tokens.error) }
    var warning: Color { Self.color(tokens.warning) }
    var borderSubtle: Color { Self.color(tokens.borderSubtle) }
    var cardDivider: Color { Self.color(tokens.cardDivider) }
    var fieldOutline: Color { Self.color(tokens.fieldOutline) }
    var focusRing: Color { Self.color(tokens.focusRing) }
    var overlayCard: Color { Self.color(tokens.overlayCard) }
    var overlayCardFocused: Color { Self.color(tokens.overlayCardFocused) }
    var overlayPillIdle: Color { Self.color(tokens.overlayPillIdle) }
    var overlayText: Color { Self.color(tokens.overlayText) }
    var overlayTextMuted: Color { Self.color(tokens.overlayTextMuted) }
    var overlayBorder: Color { Self.color(tokens.overlayBorder) }

    static func resolve(
        mode: AppThemeMode,
        systemScheme: ColorScheme,
        lightStartMin: Int32,
        darkStartMin: Int32,
        isTv: Bool
    ) -> DialbirdTheme {
        let resolvedDark: Bool
        let charcoal: Bool
        switch mode {
        case .light:
            resolvedDark = false
            charcoal = false
        case .darkOled:
            resolvedDark = true
            charcoal = false
        case .darkCharcoal:
            resolvedDark = true
            charcoal = true
        case .scheduled:
            let comps = Calendar.current.dateComponents([.hour, .minute], from: Date())
            let nowMin = Int32((comps.hour ?? 12) * 60 + (comps.minute ?? 0))
            let isDaytime: Bool
            if lightStartMin <= darkStartMin {
                isDaytime = nowMin >= lightStartMin && nowMin < darkStartMin
            } else {
                isDaytime = nowMin >= lightStartMin || nowMin < darkStartMin
            }
            resolvedDark = !isDaytime
            charcoal = false
        default:
            resolvedDark = (systemScheme == .dark)
            charcoal = false
        }

        let palette = DialbirdPaletteTokens.shared
        let tokens: DialbirdPaletteTokenSet
        if !resolvedDark {
            tokens = isTv ? palette.HybridTvDaylight : palette.ClubhouseLight
        } else if charcoal {
            tokens = isTv ? palette.HybridTvCharcoal : palette.CharcoalDark
        } else {
            tokens = isTv ? palette.HybridTvOled : palette.BroadcastOledDark
        }
        return DialbirdTheme(tokens: tokens, isTv: isTv)
    }

    static func color(_ argb: Int64) -> Color {
        let u = UInt64(bitPattern: argb)
        let a = Double((u >> 24) & 0xFF) / 255.0
        let r = Double((u >> 16) & 0xFF) / 255.0
        let g = Double((u >> 8) & 0xFF) / 255.0
        let b = Double(u & 0xFF) / 255.0
        return Color(.sRGB, red: r, green: g, blue: b, opacity: a)
    }

    static func font(_ size: CGFloat, weight: Font.Weight = .regular) -> Font {
        let familyName: String
        switch weight {
        case .bold, .heavy, .black: familyName = "IBMPlexSans-Bold"
        case .semibold: familyName = "IBMPlexSans-SemiBold"
        case .medium: familyName = "IBMPlexSans-Medium"
        default: familyName = "IBMPlexSans-Regular"
        }
        if UIFont(name: familyName, size: size) != nil {
            return Font.custom(familyName, size: size)
        }
        return Font.system(size: size, weight: weight, design: .default)
    }
}

private struct DialbirdThemeEnvironmentKey: EnvironmentKey {
    static let defaultValue = DialbirdTheme(tokens: DialbirdPaletteTokens.shared.BroadcastOledDark, isTv: false)
}

extension EnvironmentValues {
    var dialbirdTheme: DialbirdTheme {
        get { self[DialbirdThemeEnvironmentKey.self] }
        set { self[DialbirdThemeEnvironmentKey.self] = newValue }
    }
}

struct DialbirdSurfaceCard<Content: View>: View {
    @Environment(\.dialbirdTheme) private var theme
    var isSelected: Bool = false
    var padding: CGFloat = 14
    @ViewBuilder let content: () -> Content

    var body: some View {
        content()
            .padding(padding)
            .background(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .fill(isSelected ? theme.cardFocused : theme.card)
            )
            .overlay(
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(isSelected ? theme.focusRing : theme.cardDivider, lineWidth: isSelected ? 2 : 1)
            )
    }
}

struct DialbirdPill: View {
    @Environment(\.dialbirdTheme) private var theme
    let title: String
    var isSelected: Bool = false
    var icon: String? = nil

    var body: some View {
        HStack(spacing: 6) {
            if let icon {
                Image(systemName: icon)
                    .font(.system(size: 12, weight: .semibold))
            }
            Text(title)
                .font(DialbirdTheme.font(13, weight: isSelected ? .semibold : .medium))
                .lineLimit(1)
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 7)
        .foregroundStyle(isSelected ? theme.onAccent : theme.pillTextIdle)
        .background(
            Capsule(style: .continuous)
                .fill(isSelected ? theme.accent : theme.pillIdle)
        )
        .overlay(
            Capsule(style: .continuous)
                .strokeBorder(isSelected ? theme.focusRing : theme.borderSubtle.opacity(0.45), lineWidth: 1)
        )
    }
}

struct ChannelLogoBadge: View {
    @Environment(\.dialbirdTheme) private var theme
    let logoUrl: String
    let title: String
    var size: CGFloat = 36

    private var monogram: String {
        let letters = title.split(separator: " ").prefix(2).compactMap { $0.first }
        if !letters.isEmpty {
            return String(letters).uppercased()
        }
        return String(title.prefix(2)).uppercased()
    }

    var body: some View {
        ZStack {
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .fill(theme.pillIdle)
            if !logoUrl.isEmpty, let url = URL(string: logoUrl) {
                AsyncImage(url: url) { phase in
                    switch phase {
                    case .success(let img):
                        img.resizable().scaledToFit().padding(4)
                    default:
                        Text(monogram)
                            .font(DialbirdTheme.font(size * 0.34, weight: .bold))
                            .foregroundStyle(theme.accentText)
                    }
                }
            } else {
                Text(monogram)
                    .font(DialbirdTheme.font(size * 0.34, weight: .bold))
                    .foregroundStyle(theme.accentText)
            }
        }
        .frame(width: size, height: size)
        .overlay(
            RoundedRectangle(cornerRadius: 8, style: .continuous)
                .strokeBorder(theme.cardDivider, lineWidth: 1)
        )
    }
}

struct QualityTagBadge: View {
    @Environment(\.dialbirdTheme) private var theme
    let heightPx: Int32
    let fpsTier: Int32

    var body: some View {
        let label = ChannelDirectoryPolicy.shared.formatQualityBadge(heightPx: heightPx, fpsTier: fpsTier)
        Text(label)
            .font(DialbirdTheme.font(10, weight: .bold))
            .padding(.horizontal, 6)
            .padding(.vertical, 2)
            .foregroundStyle(theme.accentText)
            .background(
                RoundedRectangle(cornerRadius: 5, style: .continuous)
                    .fill(theme.accent.opacity(0.16))
            )
    }
}
