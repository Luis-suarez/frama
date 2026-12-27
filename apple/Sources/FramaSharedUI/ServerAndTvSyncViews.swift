import Foundation
import FramaCoreKit
import SwiftUI
import UniformTypeIdentifiers
#if canImport(AuthenticationServices)
import AuthenticationServices
#endif

#if os(macOS)
import AppKit
#elseif canImport(UIKit)
import UIKit
#endif

#if canImport(AuthenticationServices)
@MainActor
private final class PlexWebAuthPresentationAnchor: NSObject, ASWebAuthenticationPresentationContextProviding {
    static let shared = PlexWebAuthPresentationAnchor()

    func presentationAnchor(for session: ASWebAuthenticationSession) -> ASPresentationAnchor {
        #if os(macOS)
        return NSApp.keyWindow ?? NSApp.mainWindow ?? NSApp.windows.first ?? ASPresentationAnchor()
        #elseif canImport(UIKit)
        let scenes = UIApplication.shared.connectedScenes.compactMap { $0 as? UIWindowScene }
        if let keyWin = scenes.flatMap(\.windows).first(where: \.isKeyWindow) {
            return keyWin
        }
        if let anyWin = scenes.flatMap(\.windows).first {
            return anyWin
        }
        return ASPresentationAnchor()
        #endif
    }
}
#endif

// MARK: - Responsive Modal Frame Helper (Zero Hardcoded Overflow on iPhone 402pt!)

private extension View {
    @ViewBuilder
    func adaptiveModalWidth(macWidth: CGFloat) -> some View {
        #if os(macOS)
        self.frame(width: macWidth)
        #else
        self.frame(maxWidth: .infinity)
        #endif
    }

    @ViewBuilder
    func urlInputModifiers() -> some View {
        #if canImport(UIKit) && !os(tvOS)
        self
            .keyboardType(.URL)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled(true)
        #else
        self.autocorrectionDisabled(true)
        #endif
    }

    @ViewBuilder
    func accountInputModifiers() -> some View {
        #if canImport(UIKit) && !os(tvOS)
        self
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled(true)
        #else
        self.autocorrectionDisabled(true)
        #endif
    }

    @ViewBuilder
    func numericPinInputModifiers() -> some View {
        #if canImport(UIKit) && !os(tvOS)
        self
            .keyboardType(.numberPad)
            .textInputAutocapitalization(.never)
            .autocorrectionDisabled(true)
        #else
        self
        #endif
    }

    /// Native iOS NavigationStack modal chrome (`[A8-P1-05]`): keeps Cancel/Done pinned in the top bar
    /// across ScrollView & software keyboard presentation while leaving macOS sheet sizing untouched.
    @ViewBuilder
    func obsidianIOSModalChrome(
        title: String,
        dismissLabel: String = "取消",
        onDismiss: @escaping () -> Void
    ) -> some View {
        #if os(iOS)
        NavigationStack {
            self
                .navigationTitle(title)
                .navigationBarTitleDisplayMode(.inline)
                .toolbar {
                    ToolbarItem(placement: .cancellationAction) {
                        Button(dismissLabel) {
                            onDismiss()
                        }
                    }
                }
        }
        .preferredColorScheme(.dark)
        #else
        self
        #endif
    }
}

// MARK: - Keychain Parental Gate Sheets (Initial PIN Setup, Exit Verification & PIN Update — Zero "0000" Default!)

public struct KidsParentalPinSheetView: View {
    @ObservedObject public var coordinator: FramaAppCoordinator
    @Environment(\.dismiss) private var dismiss

    private enum PinResetField: Hashable {
        case current
        case newPin
        case confirmPin
    }

    @State private var enteredPin: String = ""
    @State private var showDeviceOwnerReset = false
    @State private var resetNewPin: String = ""
    @State private var resetConfirmPin: String = ""
    @State private var errorHint: String?
    @State private var isVerifyingPin = false
    @State private var focusToken = UUID()
    @FocusState private var focusedPinField: PinResetField?

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    public var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
        VStack(alignment: .leading, spacing: 16) {
            #if os(macOS)
            HStack {
                Label("家长身份验证", systemImage: "lock.shield.fill")
                    .font(.system(size: 19, weight: .bold))
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Spacer()
                Button {
                    dismiss()
                } label: {
                    Text("取消")
                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget(minWidth: 52, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .keyboardShortcut(.cancelAction)
            }
            #endif

            Text("请输入您设置的家长保护密码以退出儿童模式，恢复完整个人片库与离线缓存。")
                .font(.system(size: 13))
                .foregroundStyle(ObsidianPalette.textSecondary)

            SecureField("", text: $enteredPin, prompt: ObsidianPalette.prompt("输入 4 至 8 位数字家长密码"))
                .textFieldStyle(.plain)
                .numericPinInputModifiers()
                .font(.system(size: 18, weight: .bold, design: .monospaced))
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedPinField, equals: .current)
                .padding(.horizontal, 14)
                .frame(minHeight: 48)
                .obsidianInputFieldChrome(isFocused: focusedPinField == .current, cornerRadius: 12, fillColor: ObsidianPalette.bgCard)
                .onSubmit {
                    Task { await verifyPin() }
                }

            if showDeviceOwnerReset {
                VStack(alignment: .leading, spacing: 10) {
                    Text("验证本机系统登录密码 / 生物识别以设置新的家长密码：")
                        .font(.system(size: 12))
                        .foregroundStyle(ObsidianPalette.textSecondary)
                    SecureField("", text: $resetNewPin, prompt: ObsidianPalette.prompt("设置新的 4 至 8 位数字密码"))
                        .textFieldStyle(.plain)
                        .numericPinInputModifiers()
                        .font(.system(size: 15, weight: .bold, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .focused($focusedPinField, equals: .newPin)
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .obsidianInputFieldChrome(isFocused: focusedPinField == .newPin, cornerRadius: 10, fillColor: ObsidianPalette.bgCard)
                    SecureField("", text: $resetConfirmPin, prompt: ObsidianPalette.prompt("再次输入新密码确认"))
                        .textFieldStyle(.plain)
                        .numericPinInputModifiers()
                        .font(.system(size: 15, weight: .bold, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .focused($focusedPinField, equals: .confirmPin)
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .obsidianInputFieldChrome(isFocused: focusedPinField == .confirmPin, cornerRadius: 10, fillColor: ObsidianPalette.bgCard)
                    HStack {
                        Spacer()
                        Button {
                            Task { await performOwnerAuthReset() }
                        } label: {
                            Text("验证本机身份并重置")
                                .font(.system(size: 13, weight: .bold))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 14)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.bgSurface, in: Capsule())
                        }
                        .buttonStyle(.plain)
                    }
                }
                .padding(12)
                .background(ObsidianPalette.bgDeep.opacity(0.55), in: RoundedRectangle(cornerRadius: 12, style: .continuous))
            }

            if let errorHint {
                Text(errorHint)
                    .font(.system(size: 12.5, weight: .medium))
                    .foregroundStyle(ObsidianPalette.dangerRose)
            }

            HStack {
                Button {
                    showDeviceOwnerReset.toggle()
                    errorHint = nil
                } label: {
                    Text(showDeviceOwnerReset ? "收起密码重置" : "忘记密码？验证本机身份重置")
                        .font(.system(size: 12, weight: .medium))
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .higTouchTarget(minWidth: 120, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()

                Spacer()
                Button {
                    Task { await verifyPin() }
                } label: {
                    Text(isVerifyingPin ? "验证中…" : "确认退出儿童模式")
                        .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 20)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
                .keyboardShortcut(.defaultAction)
                .disabled(isVerifyingPin)
            }
        }
        .padding(22)
        }
        .scrollDismissesKeyboard(.interactively)
        .adaptiveModalWidth(macWidth: 444)
        .background(ObsidianPalette.bgElevated)
        #if canImport(UIKit) && !os(tvOS)
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("确认") {
                    if showDeviceOwnerReset && !resetNewPin.isEmpty {
                        Task { await performOwnerAuthReset() }
                    } else {
                        Task { await verifyPin() }
                    }
                }
                .font(.system(size: 14, weight: .bold))
            }
        }
        #endif
        .onAppear {
            focusedPinField = .current
            coordinator.setTextFocus(true, token: focusToken)
            let rem = coordinator.parentalPinVault.lockoutRemainingSeconds()
            if rem > 0 {
                errorHint = "尝试次数过多，请 \(rem) 秒后再试"
            }
        }
        .onDisappear {
            coordinator.setTextFocus(false, token: focusToken)
        }
        .obsidianIOSModalChrome(title: "家长身份验证", dismissLabel: "取消") {
            dismiss()
        }
    }

    private func verifyPin() async {
        guard !isVerifyingPin else { return }
        isVerifyingPin = true
        defer { isVerifyingPin = false }
        let remBefore = coordinator.parentalPinVault.lockoutRemainingSeconds()
        if remBefore > 0 {
            errorHint = "尝试次数过多，请 \(remBefore) 秒后再试"
            return
        }
        let ok = await coordinator.verifyKidsExitPinAndLeave(enteredPin)
        if ok {
            dismiss()
        } else {
            let remAfter = coordinator.parentalPinVault.lockoutRemainingSeconds()
            if remAfter > 0 {
                errorHint = "连续输错次数过多，已安全锁定，请 \(remAfter) 秒后再试"
            } else {
                errorHint = "密码不正确，请重新输入"
            }
            enteredPin = ""
        }
    }

    private func performOwnerAuthReset() async {
        let p1 = resetNewPin.trimmingCharacters(in: .whitespacesAndNewlines)
        let p2 = resetConfirmPin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard ParentalPinHasher.isValidPinFormat(p1) else {
            errorHint = "新密码须为 4 至 8 位数字，且不可使用 0000 / 1234 等简单连续数字"
            return
        }
        guard p1 == p2 else {
            errorHint = "两次输入的新密码不一致"
            return
        }
        let ok = await coordinator.resetParentalPinWithDeviceOwnerAuth(p1)
        if ok {
            dismiss()
        } else {
            errorHint = "本机身份验证未通过或钥匙串暂不可写"
        }
    }
}

public struct InitialParentalPinSetupSheetView: View {
    private enum SetupField: Hashable {
        case first
        case confirm
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @Environment(\.dismiss) private var dismiss

    @State private var firstPin: String = ""
    @State private var confirmPin: String = ""
    @State private var errorHint: String?
    @State private var focusToken = UUID()
    @FocusState private var focusedField: SetupField?

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    public var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
        VStack(alignment: .leading, spacing: 16) {
            #if os(macOS)
            HStack {
                Label("设置家长保护密码", systemImage: "lock.shield.fill")
                    .obsidianFont(size: 19, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Spacer()
                Button {
                    dismiss()
                } label: {
                    Text("取消")
                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget(minWidth: 52, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .keyboardShortcut(.cancelAction)
            }
            #endif

            Text(
                coordinator.parentalPinSetupEntersKidsMode
                    ? "首次开启儿童模式前，请设置 4 至 8 位数字家长保护密码。密码加密存入系统钥匙串，退出儿童模式时须验证此密码。"
                    : "请设置 4 至 8 位数字家长保护密码。密码加密存入系统钥匙串，日后开启并退出儿童模式时须验证此密码。"
            )
            .obsidianFont(size: 13, maxScale: 1.22)
            .foregroundStyle(ObsidianPalette.textSecondary)

            SecureField("", text: $firstPin, prompt: ObsidianPalette.prompt("设置 4 至 8 位数字密码"))
                .textFieldStyle(.plain)
                .numericPinInputModifiers()
                .obsidianFont(size: 16, weight: .bold, design: .monospaced, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .first)
                .padding(.horizontal, 14)
                .frame(minHeight: 46)
                .obsidianInputFieldChrome(isFocused: focusedField == .first, cornerRadius: 11, fillColor: ObsidianPalette.bgCard)
                .onSubmit {
                    focusedField = .confirm
                }

            SecureField("", text: $confirmPin, prompt: ObsidianPalette.prompt("再次输入以确认密码"))
                .textFieldStyle(.plain)
                .numericPinInputModifiers()
                .obsidianFont(size: 16, weight: .bold, design: .monospaced, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .confirm)
                .padding(.horizontal, 14)
                .frame(minHeight: 46)
                .obsidianInputFieldChrome(isFocused: focusedField == .confirm, cornerRadius: 11, fillColor: ObsidianPalette.bgCard)
                .onSubmit {
                    Task { await saveParentalPin() }
                }

            if let errorHint {
                Text(errorHint)
                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.dangerRose)
            }

            HStack {
                Spacer()
                Button {
                    Task { await saveParentalPin() }
                } label: {
                    Text(coordinator.parentalPinSetupEntersKidsMode ? "保存并开启儿童模式" : "保存家长保护密码")
                        .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 20)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
                .keyboardShortcut(.defaultAction)
            }
        }
        .padding(22)
        }
        .scrollDismissesKeyboard(.interactively)
        .adaptiveModalWidth(macWidth: 440)
        .background(ObsidianPalette.bgElevated)
        #if canImport(UIKit) && !os(tvOS)
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                if focusedField == .first {
                    Button("下一步") {
                        focusedField = .confirm
                    }
                    .font(.system(size: 14, weight: .bold))
                } else {
                    Button("保存") {
                        Task { await saveParentalPin() }
                    }
                    .font(.system(size: 14, weight: .bold))
                }
            }
        }
        #endif
        .onAppear {
            focusedField = .first
            coordinator.setTextFocus(true, token: focusToken)
        }
        .onDisappear {
            coordinator.setTextFocus(false, token: focusToken)
        }
        .obsidianIOSModalChrome(title: "设置家长保护密码", dismissLabel: "取消") {
            dismiss()
        }
    }

    private func saveParentalPin() async {
        let p1 = firstPin.trimmingCharacters(in: .whitespacesAndNewlines)
        let p2 = confirmPin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (4...8).contains(p1.count), p1.allSatisfy(\.isNumber) else {
            errorHint = "请输入 4 至 8 位纯数字密码"
            return
        }
        guard ParentalPinHasher.isValidPinFormat(p1) else {
            errorHint = "为保障儿童模式安全，请勿使用 0000、1234 等简单连续密码"
            return
        }
        guard p1 == p2 else {
            errorHint = "两次输入的密码不一致，请重新确认"
            return
        }
        let ok = await coordinator.configureInitialParentalPin(
            p1,
            enterKidsMode: coordinator.parentalPinSetupEntersKidsMode
        )
        if ok {
            dismiss()
        } else {
            errorHint = "无法写入系统钥匙串，请更换非简单重复的数字密码"
        }
    }
}

public struct ChangeParentalPinSheetView: View {
    private enum ChangeField: Hashable {
        case current
        case newPin
        case confirm
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @Environment(\.dismiss) private var dismiss

    @State private var currentPin: String = ""
    @State private var newPin: String = ""
    @State private var confirmNewPin: String = ""
    @State private var errorHint: String?
    @State private var focusToken = UUID()
    @FocusState private var focusedField: ChangeField?

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    public var body: some View {
        ScrollView(.vertical, showsIndicators: false) {
        VStack(alignment: .leading, spacing: 15) {
            #if os(macOS)
            HStack {
                Label("修改家长保护密码", systemImage: "key.fill")
                    .obsidianFont(size: 19, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Spacer()
                Button {
                    dismiss()
                } label: {
                    Text("取消")
                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .higTouchTarget(minWidth: 52, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .keyboardShortcut(.cancelAction)
            }
            #endif

            SecureField("", text: $currentPin, prompt: ObsidianPalette.prompt("输入当前家长保护密码"))
                .textFieldStyle(.plain)
                .numericPinInputModifiers()
                .obsidianFont(size: 15.5, weight: .bold, design: .monospaced, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .current)
                .padding(.horizontal, 14)
                .frame(minHeight: 44)
                .obsidianInputFieldChrome(isFocused: focusedField == .current, cornerRadius: 10, fillColor: ObsidianPalette.bgCard)
                .onSubmit { focusedField = .newPin }

            SecureField("", text: $newPin, prompt: ObsidianPalette.prompt("输入新的 4 至 8 位数字密码"))
                .textFieldStyle(.plain)
                .numericPinInputModifiers()
                .obsidianFont(size: 15.5, weight: .bold, design: .monospaced, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .newPin)
                .padding(.horizontal, 14)
                .frame(minHeight: 44)
                .obsidianInputFieldChrome(isFocused: focusedField == .newPin, cornerRadius: 10, fillColor: ObsidianPalette.bgCard)
                .onSubmit { focusedField = .confirm }

            SecureField("", text: $confirmNewPin, prompt: ObsidianPalette.prompt("再次确认新密码"))
                .textFieldStyle(.plain)
                .numericPinInputModifiers()
                .obsidianFont(size: 15.5, weight: .bold, design: .monospaced, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .confirm)
                .padding(.horizontal, 14)
                .frame(minHeight: 44)
                .obsidianInputFieldChrome(isFocused: focusedField == .confirm, cornerRadius: 10, fillColor: ObsidianPalette.bgCard)
                .onSubmit {
                    submitPinChange()
                }

            if let errorHint {
                Text(errorHint)
                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.dangerRose)
            }

            HStack {
                Spacer()
                Button {
                    submitPinChange()
                } label: {
                    Text("更新保护密码")
                        .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.ctaText)
                        .padding(.horizontal, 20)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
                .keyboardShortcut(.defaultAction)
            }
        }
        .padding(22)
        }
        .scrollDismissesKeyboard(.interactively)
        .adaptiveModalWidth(macWidth: 440)
        .background(ObsidianPalette.bgElevated)
        #if canImport(UIKit) && !os(tvOS)
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                switch focusedField {
                case .current:
                    Button("下一步") { focusedField = .newPin }
                        .font(.system(size: 14, weight: .bold))
                case .newPin:
                    Button("下一步") { focusedField = .confirm }
                        .font(.system(size: 14, weight: .bold))
                default:
                    Button("更新") { submitPinChange() }
                        .font(.system(size: 14, weight: .bold))
                }
            }
        }
        #endif
        .onAppear {
            focusedField = .current
            coordinator.setTextFocus(true, token: focusToken)
        }
        .onDisappear {
            coordinator.setTextFocus(false, token: focusToken)
        }
        .obsidianIOSModalChrome(title: "修改家长保护密码", dismissLabel: "取消") {
            dismiss()
        }
    }

    private func submitPinChange() {
        let next = newPin.trimmingCharacters(in: .whitespacesAndNewlines)
        guard (4...8).contains(next.count), next.allSatisfy(\.isNumber) else {
            errorHint = "新密码须为 4 至 8 位纯数字"
            return
        }
        guard ParentalPinHasher.isValidPinFormat(next) else {
            errorHint = "请勿使用 0000、1234 等过于简单的连续重复密码"
            return
        }
        guard next == confirmNewPin.trimmingCharacters(in: .whitespacesAndNewlines) else {
            errorHint = "两次输入的新密码不一致"
            return
        }
        if coordinator.changeParentalPin(currentPin: currentPin, newPin: next) {
            dismiss()
        } else {
            errorHint = "当前密码验证未通过，请重新输入"
        }
    }
}

// MARK: - Native De-TV'd Add Server Sheet (Direct Form + Real Bonjour SRV + Clipboard + Isolated Plex OAuth)

public struct AddServerSheetView: View {
    private enum FormField: Hashable {
        case url
        case displayName
        case username
        case secret
        case plexToken
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @Environment(\.dismiss) private var dismiss
    @Environment(\.dynamicTypeSize) private var dynamicTypeSize
    @Environment(\.scenePhase) private var scenePhase

    @State private var discoveredServers: [DiscoveredLanMediaServer] = []
    @State private var isScanningBonjour = false
    #if canImport(AuthenticationServices)
    @State private var activePlexWebAuthSession: ASWebAuthenticationSession?
    #endif
    @State private var hasCompletedBonjourScan = false
    @State private var showTvSynergyOption = false
    @State private var selectedKind: ServerKind = .emby
    @State private var serverURL: String = ""
    @State private var displayName: String = ""
    @State private var username: String = ""
    @State private var password: String = ""
    @State private var plexTokenDraft: String = ""
    @State private var rememberSecretForTv = false
    @State private var revealPassword = false
    @State private var inlineError: String?
    @State private var isSubmitting = false
    @State private var activePlexPin: PlexPinInfo?
    @State private var discoveredPlexServers: [PlexDiscoveredServer] = []
    @State private var isPollingPlexOAuth = false
    @State private var plexOAuthTask: Task<Void, Never>?
    @State private var activePlexAttemptID = UUID()
    @State private var focusToken = UUID()
    @FocusState private var focusedField: FormField?

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    private let supportedKinds: [ServerKind] = [.emby, .jellyfin, .plex, .fnOs]

    private var reauthenticatingDescriptor: CinemaServerDescriptor? {
        guard let reauthID = coordinator.reauthenticatingServerID else { return nil }
        return coordinator.servers.first(where: { $0.id == reauthID })
    }

    public var body: some View {
        VStack(spacing: 0) {
        ScrollView(.vertical, showsIndicators: true) {
            VStack(alignment: .leading, spacing: 18) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        #if os(macOS)
                        Text(reauthenticatingDescriptor != nil ? "重新验证媒体服务器" : "连接媒体服务器")
                            .obsidianFont(size: 20, weight: .bold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        #endif
                        Text(
                            reauthenticatingDescriptor != nil
                                ? "更新密码或重新授权即可原地恢复，保留全部备用线路与播放偏好"
                                : "支持局域网设备自动发现 · 账号安全存储在系统钥匙串"
                        )
                        .obsidianFont(size: 12.5, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textMuted)
                    }
                    Spacer()
                }

                // 4-Server Protocol Picker: 2x2 grid on narrow phones or large Dynamic Type (`[A-17]`)
                let visibleKinds: [ServerKind] = reauthenticatingDescriptor.map { [$0.serverKind] } ?? supportedKinds
                #if os(iOS)
                let preferTwoByTwo = dynamicTypeSize >= .xxLarge || UIDevice.current.userInterfaceIdiom == .phone
                #else
                let preferTwoByTwo = dynamicTypeSize.isAccessibilitySize
                #endif
                let pickerCols = visibleKinds.count == 1
                    ? [GridItem(.flexible(), spacing: 8)]
                    : (preferTwoByTwo
                        ? [GridItem(.flexible(), spacing: 8), GridItem(.flexible(), spacing: 8)]
                        : Array(repeating: GridItem(.flexible(), spacing: 8), count: 4))
                LazyVGrid(columns: pickerCols, spacing: 8) {
                    ForEach(visibleKinds, id: \.self) { kind in
                        let active = selectedKind == kind
                        Button {
                            if selectedKind != kind {
                                cancelPlexOAuthTask()
                                selectedKind = kind
                                inlineError = nil
                            }
                        } label: {
                            HStack(spacing: 6) {
                                Circle()
                                    .fill(ObsidianPalette.serverDotColor(for: kind))
                                    .frame(width: 8, height: 8)
                                Text(ObsidianPalette.serverKindDisplayName(kind))
                                    .obsidianFont(size: 13, weight: active ? .bold : .medium, maxScale: 1.25)
                                    .foregroundStyle(active ? ObsidianPalette.textPrimary : ObsidianPalette.textSecondary)
                                    .lineLimit(1)
                                    .minimumScaleFactor(0.82)
                            }
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(
                                active ? Color.white.opacity(0.16) : ObsidianPalette.bgCard,
                                in: RoundedRectangle(cornerRadius: 11, style: .continuous)
                            )
                            .overlay(
                                RoundedRectangle(cornerRadius: 11, style: .continuous)
                                    .strokeBorder(
                                        active ? Color.white.opacity(0.44) : ObsidianPalette.borderHairline,
                                        lineWidth: active ? 1.0 : 0.7
                                    )
                            )
                        }
                        .obsidianGlassButton(cornerRadius: 11)
                        .accessibilityAddTraits(active ? [.isButton, .isSelected] : [.isButton])
                    }
                }

                // Bonjour LAN Auto-Discovery (with 8s auto-stop & rescan) + Smart Clipboard Extraction (Vertical stack on Accessibility Dynamic Type `[A12-P2]`)
                let discoveryStackLayout = dynamicTypeSize.isAccessibilitySize
                    ? AnyLayout(VStackLayout(alignment: .leading, spacing: 8))
                    : AnyLayout(HStackLayout(spacing: 10))
                discoveryStackLayout {
                    Button {
                        pasteAndParseFromClipboard()
                    } label: {
                        Label("从剪贴板识别地址", systemImage: "doc.on.clipboard")
                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 13)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgSurface, in: Capsule())
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                    }
                    .obsidianGlassButton()

                    if isScanningBonjour {
                        HStack(spacing: 6) {
                            #if os(macOS)
                            Image(systemName: "dot.radiowaves.left.and.right")
                                .font(.system(size: 13, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.textSecondary)
                                .symbolEffect(.pulse, options: .repeating)
                            #else
                            ProgressView()
                                .controlSize(.small)
                                .tint(ObsidianPalette.textPrimary.opacity(0.86))
                            #endif
                            Text("正在发现局域网设备…")
                                .obsidianFont(size: 12, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textSecondary)
                        }
                    } else {
                        Button {
                            startBonjourScan()
                        } label: {
                            Label("重新扫描局域网", systemImage: "dot.radiowaves.left.and.right")
                                .obsidianFont(size: 12, weight: .medium, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textSecondary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                    if !dynamicTypeSize.isAccessibilitySize {
                        Spacer()
                    }
                }

                if !discoveredServers.isEmpty {
                    ScrollView(.horizontal, showsIndicators: false) {
                        HStack(spacing: 8) {
                            ForEach(discoveredServers) { srv in
                                Button {
                                    cancelPlexOAuthTask()
                                    selectedKind = srv.serverKind
                                    serverURL = srv.baseURL
                                    displayName = srv.name
                                } label: {
                                    HStack(spacing: 6) {
                                        Circle()
                                            .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                            .frame(width: 7, height: 7)
                                        Text("\(srv.name) (\(srv.baseURL))")
                                            .font(.system(size: 12, weight: .medium))
                                            .foregroundStyle(ObsidianPalette.textPrimary)
                                    }
                                    .padding(.horizontal, 12)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.bgSurface, in: Capsule())
                                }
                                .obsidianGlassButton()
                            }
                        }
                    }
                } else if !isScanningBonjour && hasCompletedBonjourScan {
                    Text(
                        selectedKind == .fnOs
                            ? "未发现局域网广播设备；飞牛影视可直接填入 NAS 地址与默认端口（如 :5666）。"
                            : "当前局域网未发现自动广播设备，请在下方直接填入服务器地址。"
                    )
                    .font(.system(size: 11.5))
                    .foregroundStyle(ObsidianPalette.textMuted)
                }

                // Visible Labeled Form Fields (Plex OAuth placed FIRST when `.plex` is chosen so users auto-discover servers before typing URLs!)
                VStack(alignment: .leading, spacing: 12) {
                    if selectedKind == .plex {
                        plexOAuthCard
                    }

                    labeledField(label: selectedKind == .plex ? "服务器地址（浏览器授权后自动填入，也可手动修改）" : "服务器地址", isFocused: focusedField == .url) {
                        TextField("", text: $serverURL, prompt: ObsidianPalette.prompt(defaultEndpointPlaceholder))
                            .textFieldStyle(.plain)
                            .focusEffectDisabled()
                            .urlInputModifiers()
                            .textContentType(.URL)
                            .submitLabel(.next)
                            .font(.system(size: 14, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .focused($focusedField, equals: .url)
                            .onSubmit { focusedField = .displayName }
                    }

                    labeledField(label: "备注名称（可选）", isFocused: focusedField == .displayName) {
                        TextField("", text: $displayName, prompt: ObsidianPalette.prompt("例如：客厅影库 / 书房飞牛 NAS"))
                            .textFieldStyle(.plain)
                            .focusEffectDisabled()
                            .submitLabel(selectedKind == .plex ? .go : .next)
                            .font(.system(size: 14))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .focused($focusedField, equals: .displayName)
                            .onSubmit {
                                if selectedKind == .plex {
                                    Task { await submitConnection() }
                                } else {
                                    focusedField = .username
                                }
                            }
                    }

                    if selectedKind != .plex {
                        labeledField(label: "登录账号", isFocused: focusedField == .username) {
                            TextField("", text: $username, prompt: ObsidianPalette.prompt("输入用户名"))
                                .textFieldStyle(.plain)
                                .focusEffectDisabled()
                                .accountInputModifiers()
                                .textContentType(.username)
                                .submitLabel(.next)
                                .font(.system(size: 14))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .focused($focusedField, equals: .username)
                                .onSubmit { focusedField = .secret }
                        }

                        let passwordPlaceholder = (selectedKind == .emby || selectedKind == .jellyfin)
                            ? "输入密码（家庭免密账号可留空）"
                            : "输入密码"
                        labeledField(label: "登录密码", isFocused: focusedField == .secret, trailingInset: 2) {
                            HStack {
                                Group {
                                    if revealPassword {
                                        TextField("", text: $password, prompt: ObsidianPalette.prompt(passwordPlaceholder))
                                            .accountInputModifiers()
                                            .textContentType(.password)
                                    } else {
                                        SecureField("", text: $password, prompt: ObsidianPalette.prompt(passwordPlaceholder))
                                            .accountInputModifiers()
                                            .textContentType(.password)
                                    }
                                }
                                .textFieldStyle(.plain)
                                .focusEffectDisabled()
                                .submitLabel(.go)
                                .font(.system(size: 14))
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .focused($focusedField, equals: .secret)
                                .onSubmit {
                                    Task { await submitConnection() }
                                }

                                Button {
                                    revealPassword.toggle()
                                    // Preserve focus inside the password field when toggling SecureField <-> TextField (`[R11-B-P2-4]`)!
                                    Task { @MainActor in
                                        focusedField = .secret
                                    }
                                } label: {
                                    Image(systemName: revealPassword ? "eye.slash" : "eye")
                                        .font(.system(size: 13.5))
                                        .foregroundStyle(ObsidianPalette.textSecondary)
                                        .higTouchTarget(minWidth: ObsidianMetrics.minTouchTarget, minHeight: ObsidianMetrics.minTouchTarget)
                                }
                                .obsidianGlassButton()
                                .accessibilityLabel(revealPassword ? "隐藏密码" : "显示密码")
                            }
                        }
                    }

                    // Neutral Apple Keychain credential-cache option (keeps cross-device sync working with zero TV clutter `[A-P2-04]`)
                    VStack(alignment: .leading, spacing: 8) {
                        Button {
                            showTvSynergyOption.toggle()
                        } label: {
                            HStack(spacing: 6) {
                                Image(systemName: showTvSynergyOption ? "chevron.down" : "chevron.right")
                                    .font(.system(size: 10.5, weight: .bold))
                                Text("更多凭据选项（可选）")
                                    .obsidianFont(size: 12, weight: .semibold, maxScale: 1.25)
                                if rememberSecretForTv {
                                    Text("· 已记住凭据")
                                        .obsidianFont(size: 11.5, weight: .medium, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.watchedMint)
                                }
                                Spacer()
                            }
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .higTouchTarget(minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton(cornerRadius: 8)

                        if showTvSynergyOption {
                            Toggle(isOn: $rememberSecretForTv) {
                                VStack(alignment: .leading, spacing: 2) {
                                    Text("在钥匙串安全缓存密码以便跨设备快速同步")
                                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    Text("加密保存在本机系统钥匙串中；后续在跨设备备份或协同配服时无需重复输入密码。")
                                        .obsidianFont(size: 11.5, maxScale: 1.2)
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                }
                            }
                            .toggleStyle(ObsidianSwitchToggleStyle())
                            .padding(12)
                            .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        }
                    }
                }

                if let inlineError {
                    HStack(spacing: 8) {
                        Image(systemName: "exclamationmark.triangle.fill")
                            .foregroundStyle(ObsidianPalette.dangerRose)
                        Text(inlineError)
                            .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.dangerRose)
                    }
                }
            }
            .padding(22)
        }
        .scrollDismissesKeyboard(.interactively)

        // Sticky Footer guarantees primary CTA is 100% reachable and never wraps awkwardly on 375pt / XXL (`[MAC-P2-03, A8-P1-05]`)!
        Divider().overlay(ObsidianPalette.borderHairline)
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 10) {
                if reauthenticatingDescriptor == nil {
                    Button {
                        coordinator.requestBackupImportAfterClosingAddServer()
                    } label: {
                        Label("导入 .frama 备份", systemImage: "lock.doc")
                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.18)
                            .lineLimit(1)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .padding(.horizontal, 12)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgSurface, in: Capsule())
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                    }
                    .obsidianGlassButton()
                    .fixedSize(horizontal: true, vertical: false)
                }
                Spacer(minLength: 4)
                #if os(macOS)
                Button {
                    dismiss()
                } label: {
                    Text("取消")
                        .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)
                        .padding(.horizontal, 18)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgSurface, in: Capsule())
                        .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.8))
                        .contentShape(Capsule())
                }
                .obsidianGlassButton()
                .keyboardShortcut(.cancelAction)
                #endif

                Button {
                    Task { await submitConnection() }
                } label: {
                    HStack(spacing: 8) {
                        if isSubmitting {
                            ProgressView()
                                .controlSize(.small)
                                .tint(ObsidianPalette.ctaText)
                        }
                        Text(isSubmitting ? "正在连接…" : "连接服务器")
                            .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                            .lineLimit(1)
                    }
                    .foregroundStyle(ObsidianPalette.ctaText)
                    .padding(.horizontal, 22)
                    #if os(iOS)
                    .frame(maxWidth: .infinity)
                    #endif
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
                .keyboardShortcut(.defaultAction)
                .disabled(isSubmitting)
            }

            VStack(spacing: 10) {
                Button {
                    Task { await submitConnection() }
                } label: {
                    HStack(spacing: 8) {
                        if isSubmitting {
                            ProgressView()
                                .controlSize(.small)
                                .tint(ObsidianPalette.ctaText)
                        }
                        Text(isSubmitting ? "正在连接…" : "连接服务器")
                            .obsidianFont(size: 14, weight: .bold, maxScale: 1.2)
                            .lineLimit(1)
                    }
                    .foregroundStyle(ObsidianPalette.ctaText)
                    .frame(maxWidth: .infinity)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.ctaFill, in: Capsule())
                }
                .obsidianPrimaryCTAButton()
                .disabled(isSubmitting)

                if reauthenticatingDescriptor == nil {
                    Button {
                        coordinator.requestBackupImportAfterClosingAddServer()
                    } label: {
                        Label("导入 .frama 备份", systemImage: "lock.doc")
                            .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.18)
                            .lineLimit(1)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgSurface, in: Capsule())
                            .overlay(Capsule().strokeBorder(ObsidianPalette.borderHairline, lineWidth: 0.7))
                    }
                    .obsidianGlassButton()
                }
            }
        }
        .padding(.horizontal, 22)
        .padding(.vertical, 14)
        .background(ObsidianPalette.bgElevated)
        #if os(iOS)
        // Let the software keyboard slide cleanly over the sticky footer while offering a compact keyboard accessory Submit button (`[R12-A-P2-03]`)!
        .ignoresSafeArea(.keyboard, edges: .bottom)
        .toolbar {
            ToolbarItemGroup(placement: .keyboard) {
                Spacer()
                Button("完成输入") {
                    focusedField = nil
                }
                Button("连接服务器") {
                    focusedField = nil
                    Task { await submitConnection() }
                }
                .fontWeight(.semibold)
                .disabled(isSubmitting)
            }
        }
        #endif
        }
        #if os(macOS)
        // Compact 648pt ideal height shows all 4 inputs + full "更多凭据选项（可选）" row with zero clipping and zero void (`[B9-P3-02]`),
        // expanding cleanly to 688pt when Plex OAuth / extra options / LAN results appear!
        .frame(
            minHeight: 540,
            idealHeight: (selectedKind == .plex || showTvSynergyOption || !discoveredServers.isEmpty) ? 688 : 648,
            maxHeight: 720
        )
        #else
        .frame(maxHeight: .infinity)
        #endif
        .adaptiveModalWidth(macWidth: 516)
        .background(ObsidianPalette.bgElevated.ignoresSafeArea())
        .onAppear {
            if let reauth = reauthenticatingDescriptor {
                selectedKind = reauth.serverKind
                displayName = reauth.name
                username = reauth.username
                if let activeRoute = reauth.routes.first(where: \.isSelected) ?? reauth.routes.first {
                    serverURL = activeRoute.url
                }
                #if os(macOS)
                focusedField = (reauth.serverKind == .plex) ? .plexToken : .secret
                coordinator.setTextFocus(true, token: focusToken)
                #endif
            } else {
                #if os(macOS)
                focusedField = .url
                coordinator.setTextFocus(true, token: focusToken)
                #endif
                startBonjourScan()
            }
        }
        .onDisappear {
            cancelPlexOAuthTask()
            isScanningBonjour = false
            coordinator.bonjourDiscovery.stop()
            coordinator.reauthenticatingServerID = nil
            coordinator.setTextFocus(false, token: focusToken)
        }
        .onChange(of: focusedField) { _, field in
            coordinator.setTextFocus(field != nil, token: focusToken)
        }
        .onChange(of: scenePhase) { _, phase in
            // If user completed Plex OAuth in external browser and returned to foreground, probe token immediately (`[R11-A-P1-03]`)!
            guard phase == .active, isPollingPlexOAuth, let pin = activePlexPin, let coreClient = coordinator.coreClient else { return }
            let attemptID = activePlexAttemptID
            Task { @MainActor in
                if let token = try? await coreClient.pollPlexOAuthToken(pinId: pin.pinId),
                   !token.isEmpty,
                   activePlexAttemptID == attemptID
                {
                    plexTokenDraft = token
                    isPollingPlexOAuth = false
                    plexOAuthTask?.cancel()
                    await fetchPlexServersForToken(token)
                }
            }
        }
        .obsidianIOSModalChrome(
            title: reauthenticatingDescriptor != nil ? "重新验证媒体服务器" : "连接媒体服务器",
            dismissLabel: "取消"
        ) {
            dismiss()
        }
    }

    // RFC 2606 reserved example domains only!
    private var defaultEndpointPlaceholder: String {
        switch selectedKind {
        case .emby: return "https://emby.cinema.home.example:8920"
        case .jellyfin: return "http://jellyfin.lan.example:8096"
        case .plex: return "http://plex.lan.example:32400"
        case .fnOs: return "http://fnos-nas.lan.example:5666"
        }
    }

    private var plexOAuthCard: some View {
        VStack(alignment: .leading, spacing: 10) {
            Text("Plex 浏览器安全授权")
                .font(.system(size: 13.5, weight: .semibold))
                .foregroundStyle(ObsidianPalette.textPrimary)
            Text("跳转浏览器完成 Plex 官方授权后，将自动列出您账号下的 Plex 服务器，轻点即可填入地址。")
                .font(.system(size: 12))
                .foregroundStyle(ObsidianPalette.textMuted)

            HStack(spacing: 10) {
                Button {
                    startPlexBrowserOAuth()
                } label: {
                    Label(isPollingPlexOAuth ? "等待浏览器授权…" : "打开浏览器授权 Plex", systemImage: "safari")
                        .font(.system(size: 13, weight: .bold))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 16)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(Color.white.opacity(0.16), in: Capsule())
                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.42), lineWidth: 0.95))
                }
                .obsidianGlassButton()

                if let pin = activePlexPin {
                    Text("授权码：\(pin.code)")
                        .font(.system(size: 12.5, weight: .bold, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.accentGold)
                }
            }

            if !discoveredPlexServers.isEmpty {
                VStack(alignment: .leading, spacing: 6) {
                    Text("已发现您账号下的 Plex 服务器（轻点选择）")
                        .font(.system(size: 12, weight: .semibold))
                        .foregroundStyle(ObsidianPalette.watchedMint)

                    ForEach(discoveredPlexServers, id: \.machineIdentifier) { plexSrv in
                        let chosen = serverURL == plexSrv.preferredUri
                        Button {
                            serverURL = plexSrv.preferredUri
                            if displayName.isEmpty {
                                displayName = plexSrv.name
                            }
                        } label: {
                            HStack(spacing: 8) {
                                Image(systemName: chosen ? "checkmark.circle.fill" : "server.rack")
                                    .foregroundStyle(chosen ? ObsidianPalette.watchedMint : ObsidianPalette.accentGold)
                                VStack(alignment: .leading, spacing: 1) {
                                    Text(plexSrv.name)
                                        .font(.system(size: 13, weight: .semibold))
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                    Text("\(plexSrv.isLocal ? "局域网直连" : "远程连接") · \(plexSrv.preferredUri)")
                                        .font(.system(size: 11, design: .monospaced))
                                        .foregroundStyle(ObsidianPalette.textMuted)
                                        .lineLimit(1)
                                }
                                Spacer()
                            }
                            .padding(.horizontal, 10)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 9, style: .continuous))
                        }
                        .obsidianRowButton(cornerRadius: 9)
                    }
                }
            }

            labeledField(label: "或粘贴访问令牌（可选）", isFocused: focusedField == .plexToken) {
                HStack {
                    SecureField("", text: $plexTokenDraft, prompt: ObsidianPalette.prompt("浏览器授权后自动填入，或手动粘贴 Plex 令牌"))
                        .textFieldStyle(.plain)
                        .focusEffectDisabled()
                        .accountInputModifiers()
                        .font(.system(size: 13.5, design: .monospaced))
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .focused($focusedField, equals: .plexToken)
                        .onSubmit {
                            Task { await submitConnection() }
                        }

                    if !plexTokenDraft.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
                        Button {
                            Task { await fetchPlexServersForToken(plexTokenDraft) }
                        } label: {
                            Text("获取服务器")
                                .font(.system(size: 12, weight: .bold))
                                .foregroundStyle(ObsidianPalette.accentGold)
                                .higTouchTarget(minWidth: 68, minHeight: ObsidianMetrics.minTouchTarget)
                        }
                        .obsidianGlassButton()
                    }
                }
            }
        }
        .padding(14)
        .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
    }

    private func labeledField<FieldContent: View>(
        label: String,
        isFocused: Bool = false,
        trailingInset: CGFloat = 12,
        @ViewBuilder content: () -> FieldContent
    ) -> some View {
        VStack(alignment: .leading, spacing: 5) {
            Text(label)
                .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.45)
                .foregroundStyle(ObsidianPalette.textSecondary)
            content()
                .padding(.leading, 12)
                .padding(.trailing, trailingInset)
                .frame(minHeight: 44)
                .obsidianInputFieldChrome(isFocused: isFocused, cornerRadius: 10, fillColor: ObsidianPalette.bgCard)
        }
    }

    private func startBonjourScan() {
        isScanningBonjour = true
        coordinator.bonjourDiscovery.start(
            timeoutSeconds: 8.0,
            onUpdate: { servers in
                Task { @MainActor in
                    discoveredServers = servers
                }
            },
            onFinished: {
                Task { @MainActor in
                    isScanningBonjour = false
                    hasCompletedBonjourScan = true
                }
            }
        )
    }

    private func cancelPlexOAuthTask() {
        activePlexAttemptID = UUID()
        plexOAuthTask?.cancel()
        plexOAuthTask = nil
        #if canImport(AuthenticationServices)
        activePlexWebAuthSession?.cancel()
        activePlexWebAuthSession = nil
        #endif
        isPollingPlexOAuth = false
    }

    private func pasteAndParseFromClipboard() {
        var rawText: String?
        #if os(macOS)
        rawText = NSPasteboard.general.string(forType: .string)
        #elseif canImport(UIKit)
        rawText = UIPasteboard.general.string
        #endif
        guard let rawText, !rawText.isEmpty else {
            inlineError = "剪贴板中未检测到文本，请先复制服务器地址"
            return
        }
        switch ServerAddressExtractor.parseClipboard(rawText) {
        case .success(let draft):
            cancelPlexOAuthTask()
            selectedKind = draft.serverKind
            serverURL = draft.serverURL
            if displayName.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty && !draft.displayName.isEmpty {
                displayName = draft.displayName
            }
            if !draft.username.isEmpty && username.isEmpty {
                username = draft.username
            }
            inlineError = nil
        case .failure(let err):
            inlineError = err.localizedDescription
        }
    }

    private func startPlexBrowserOAuth() {
        cancelPlexOAuthTask()
        let attemptID = UUID()
        activePlexAttemptID = attemptID
        guard let coreClient = coordinator.coreClient else { return }
        plexOAuthTask = Task { @MainActor in
            do {
                let pin = try await coreClient.startPlexOAuthSession()
                guard !Task.isCancelled, activePlexAttemptID == attemptID, selectedKind == .plex else { return }
                activePlexPin = pin
                isPollingPlexOAuth = true
                if let authURL = URL(string: pin.authUrl) {
                    #if canImport(AuthenticationServices)
                    // Native in-app ASWebAuthenticationSession keeps users inside Frama with shared Safari session
                    // cookies instead of bouncing out to external Safari where iOS background suspension stalls polling (`[R11-A-P1-03]`)!
                    let session = ASWebAuthenticationSession(
                        url: authURL,
                        callbackURLScheme: "frama"
                    ) { _, _ in
                        Task { @MainActor in
                            activePlexWebAuthSession = nil
                            // Immediately probe once when the in-app auth sheet finishes or closes!
                            if activePlexAttemptID == attemptID, let currentPin = activePlexPin, isPollingPlexOAuth {
                                if let token = try? await coreClient.pollPlexOAuthToken(pinId: currentPin.pinId), !token.isEmpty {
                                    plexTokenDraft = token
                                    isPollingPlexOAuth = false
                                    plexOAuthTask?.cancel()
                                    await fetchPlexServersForToken(token)
                                }
                            }
                        }
                    }
                    session.presentationContextProvider = PlexWebAuthPresentationAnchor.shared
                    session.prefersEphemeralWebBrowserSession = false
                    activePlexWebAuthSession = session
                    if !session.start() {
                        activePlexWebAuthSession = nil
                        #if os(macOS)
                        NSWorkspace.shared.open(authURL)
                        #elseif canImport(UIKit)
                        await UIApplication.shared.open(authURL)
                        #endif
                    }
                    #elseif os(macOS)
                    NSWorkspace.shared.open(authURL)
                    #elseif canImport(UIKit)
                    await UIApplication.shared.open(authURL)
                    #endif
                }
                for _ in 0..<90 {
                    try await Task.sleep(nanoseconds: 2_000_000_000)
                    guard !Task.isCancelled, activePlexAttemptID == attemptID, selectedKind == .plex else { return }
                    if let token = try await coreClient.pollPlexOAuthToken(pinId: pin.pinId), !token.isEmpty {
                        guard !Task.isCancelled, activePlexAttemptID == attemptID, selectedKind == .plex else { return }
                        #if canImport(AuthenticationServices)
                        activePlexWebAuthSession?.cancel()
                        activePlexWebAuthSession = nil
                        #endif
                        plexTokenDraft = token
                        isPollingPlexOAuth = false
                        await fetchPlexServersForToken(token)
                        return
                    }
                }
                if activePlexAttemptID == attemptID {
                    isPollingPlexOAuth = false
                    inlineError = "等待浏览器授权已超时，请重新点击上方「打开浏览器授权 Plex」重试"
                }
            } catch is CancellationError {
                if activePlexAttemptID == attemptID {
                    isPollingPlexOAuth = false
                    inlineError = "已取消等待浏览器授权"
                }
            } catch {
                guard activePlexAttemptID == attemptID else { return }
                isPollingPlexOAuth = false
                inlineError = FramaRedactor.userFacingMessage(for: error)
            }
        }
    }

    private func fetchPlexServersForToken(_ token: String) async {
        let trimmed = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, let coreClient = coordinator.coreClient else { return }
        do {
            let found = try await coreClient.discoverPlexServers(plexToken: trimmed)
            if found.isEmpty {
                inlineError = "该 Plex 账号下未发现可用媒体服务器，您也可在上方手动填入服务器地址"
            } else {
                inlineError = nil
                discoveredPlexServers = found
                if serverURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty, let first = found.first {
                    serverURL = first.preferredUri
                    if displayName.isEmpty {
                        displayName = first.name
                    }
                }
            }
        } catch {
            inlineError = "读取 Plex 服务器列表失败：\(FramaRedactor.userFacingMessage(for: error))"
        }
    }

    private func submitConnection() async {
        inlineError = nil
        switch ServerAddressExtractor.validateEndpoint(serverURL) {
        case .failure(let err):
            inlineError = err.localizedDescription
            return
        case .success(let cleanURL):
            serverURL = cleanURL
        }
        let activeSecret = selectedKind == .plex ? plexTokenDraft : password
        if selectedKind != .plex && username.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            inlineError = "请输入登录账号"
            return
        }
        let requiresNonEmptySecret = (selectedKind == .plex || selectedKind == .fnOs)
        if requiresNonEmptySecret && activeSecret.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            inlineError = selectedKind == .plex ? "请先完成浏览器 Plex 授权或填入令牌" : "请输入飞牛影视登录密码"
            return
        }

        isSubmitting = true
        defer { isSubmitting = false }
        do {
            try await coordinator.connectLiveServer(
                kind: selectedKind,
                rawURL: serverURL,
                username: selectedKind == .plex ? (username.isEmpty ? "plex_oauth" : username) : username,
                secret: activeSecret,
                displayName: displayName,
                rememberSecretForTvPairing: rememberSecretForTv
            )
            dismiss()
        } catch {
            inlineError = FramaRedactor.userFacingMessage(for: error)
        }
    }
}

// MARK: - Multi-Route Failover, Backup Route Add/Delete & Server Removal Sheet

public struct ServerRoutesSheetView: View {
    private enum RouteField: Hashable {
        case label
        case url
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @Environment(\.dismiss) private var dismiss

    @State private var newRouteLabel: String = ""
    @State private var newRouteURL: String = ""
    @State private var routeErrorHint: String?
    @State private var confirmDeleteServer = false
    @State private var focusToken = UUID()
    @FocusState private var routeFieldFocused: RouteField?

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    public var body: some View {
        #if os(macOS)
        let showRouteIndicators = true
        #else
        let showRouteIndicators = false
        #endif
        return ScrollView(.vertical, showsIndicators: showRouteIndicators) {
            VStack(alignment: .leading, spacing: 16) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        #if os(macOS)
                        Text("线路管理与延迟测速")
                            .font(.system(size: 19, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        #endif
                        Text("支持为同一媒体库配置内网与异地组网多条线路，切换前自动校验服务器身份")
                            .font(.system(size: 12))
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }
                    Spacer()
                    #if os(macOS)
                    Button {
                        dismiss()
                    } label: {
                        Text("完成")
                            .font(.system(size: 13.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .higTouchTarget(minWidth: 52, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianGlassButton()
                    #endif
                }

                if let srv = coordinator.routeManagementServer {
                    // Responsive header: single row on desktop/iPad, clean two-row bar on compact iPhone (zero button clipping `[A-P1-10]`)
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 10) {
                            HStack(spacing: 8) {
                                Circle()
                                    .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                    .frame(width: 9, height: 9)
                                Text("\(srv.name) · \(ObsidianPalette.serverKindDisplayName(srv.serverKind))")
                                    .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                            }
                            Spacer(minLength: 8)
                            routeManagementHeaderButtons(for: srv, stretchFill: false)
                        }
                        VStack(alignment: .leading, spacing: 10) {
                            HStack(spacing: 8) {
                                Circle()
                                    .fill(ObsidianPalette.serverDotColor(for: srv.serverKind))
                                    .frame(width: 9, height: 9)
                                Text("\(srv.name) · \(ObsidianPalette.serverKindDisplayName(srv.serverKind))")
                                    .obsidianFont(size: 14, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                    .lineLimit(1)
                            }
                            routeManagementHeaderButtons(for: srv, stretchFill: true)
                        }
                    }

                    VStack(spacing: 10) {
                        ForEach(srv.routes) { route in
                            routeRow(route, server: srv)
                        }
                    }

                    // Add Backup Route Form (Responsive Two-Row Stack — Never Cramped on iPhone 402pt!)
                    VStack(alignment: .leading, spacing: 10) {
                        Text("添加备用线路")
                            .font(.system(size: 13.5, weight: .bold))
                            .foregroundStyle(ObsidianPalette.textPrimary)

                        TextField("", text: $newRouteLabel, prompt: ObsidianPalette.prompt("线路名称（例如：异地组网 / IPv6 备用线）"))
                            .textFieldStyle(.plain)
                            .obsidianFont(size: 13.5, maxScale: 1.25)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .focused($routeFieldFocused, equals: .label)
                            .padding(.horizontal, 12)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .obsidianInputFieldChrome(isFocused: routeFieldFocused == .label, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)

                        HStack(spacing: 8) {
                            TextField("", text: $newRouteURL, prompt: ObsidianPalette.prompt("https://backup.cinema.home.example:8920"))
                                .textFieldStyle(.plain)
                                .urlInputModifiers()
                                .obsidianFont(size: 13, design: .monospaced, maxScale: 1.2)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .focused($routeFieldFocused, equals: .url)
                                .padding(.horizontal, 12)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .obsidianInputFieldChrome(isFocused: routeFieldFocused == .url, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)
                                .onSubmit {
                                    Task { await addRoute(for: srv.id) }
                                }

                            Button {
                                Task { await addRoute(for: srv.id) }
                            } label: {
                                Text("添加")
                                    .font(.system(size: 13, weight: .bold))
                                    .foregroundStyle(ObsidianPalette.ctaText)
                                    .padding(.horizontal, 16)
                                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                    .background(ObsidianPalette.ctaFill, in: Capsule())
                            }
                            .obsidianPrimaryCTAButton()
                        }

                        if let routeErrorHint {
                            Text(routeErrorHint)
                                .font(.system(size: 12))
                                .foregroundStyle(ObsidianPalette.dangerRose)
                        }
                    }
                    .padding(14)
                    .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 12, style: .continuous))

                    Divider().overlay(ObsidianPalette.borderHairline)

                    HStack {
                        Text(srv.isLiveCoreAccount ? "从本机断开并移除该媒体服务器" : "隐藏内置演示样片库")
                            .font(.system(size: 12.5))
                            .foregroundStyle(ObsidianPalette.textMuted)
                        Spacer()
                        Button {
                            confirmDeleteServer = true
                        } label: {
                            Text(srv.isLiveCoreAccount ? "移除该服务器" : "隐藏样片库")
                                .font(.system(size: 12.5, weight: .semibold))
                                .foregroundStyle(ObsidianPalette.dangerRose)
                                .padding(.horizontal, 14)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .background(ObsidianPalette.dangerRose.opacity(0.12), in: Capsule())
                        }
                        .obsidianGlassButton()
                    }
                    .alert("确认移除该媒体服务器？", isPresented: $confirmDeleteServer) {
                        Button("移除", role: .destructive) {
                            Task {
                                await coordinator.removeConnectedServer(serverID: srv.id)
                                dismiss()
                            }
                        }
                        Button("取消", role: .cancel) {}
                    } message: {
                        Text("移除后将清理本机保存的该服务器连接信息与会话令牌，不会删除远端服务器上的任何影视文件。")
                    }
                }
            }
            .padding(22)
        }
        .scrollDismissesKeyboard(.interactively)
        .adaptiveModalWidth(macWidth: 520)
        .background(ObsidianPalette.bgElevated)
        .onChange(of: routeFieldFocused) { _, focused in
            coordinator.setTextFocus(focused != nil, token: focusToken)
        }
        .onDisappear {
            coordinator.routeManagementTargetServerID = nil
            coordinator.setTextFocus(false, token: focusToken)
        }
        .obsidianIOSModalChrome(title: "线路管理与延迟测速", dismissLabel: "完成") {
            dismiss()
        }
    }

    @ViewBuilder
    private func routeManagementHeaderButtons(for srv: CinemaServerDescriptor, stretchFill: Bool) -> some View {
        HStack(spacing: 8) {
            if srv.isLiveCoreAccount {
                Button {
                    coordinator.openReauthenticationSheet(for: srv.id)
                } label: {
                    Label("更新凭据", systemImage: "key.fill")
                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.18)
                        .lineLimit(1)
                        .foregroundStyle(coordinator.requiresReauthenticationServerID == srv.id ? ObsidianPalette.ctaText : ObsidianPalette.textPrimary)
                        .padding(.horizontal, 12)
                        .frame(maxWidth: stretchFill ? .infinity : nil)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(
                            coordinator.requiresReauthenticationServerID == srv.id ? ObsidianPalette.ctaFill : ObsidianPalette.bgSurface,
                            in: Capsule()
                        )
                }
                .obsidianGlassButton()
                .fixedSize(horizontal: !stretchFill, vertical: false)
            }
            Button {
                Task { await coordinator.probeServerRoutes(for: srv.id) }
            } label: {
                Label("全部测速", systemImage: "bolt.horizontal.circle")
                    .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.18)
                    .lineLimit(1)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .padding(.horizontal, 13)
                    .frame(maxWidth: stretchFill ? .infinity : nil)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(Color.white.opacity(0.14), in: Capsule())
                    .overlay(Capsule().strokeBorder(Color.white.opacity(0.38), lineWidth: 0.9))
            }
            .obsidianGlassButton()
            .fixedSize(horizontal: !stretchFill, vertical: false)
        }
    }

    private func addRoute(for serverID: String) async {
        routeErrorHint = nil
        do {
            try await coordinator.addBackupRoute(serverID: serverID, label: newRouteLabel, rawURL: newRouteURL)
            newRouteLabel = ""
            newRouteURL = ""
        } catch {
            routeErrorHint = FramaRedactor.userFacingMessage(for: error)
        }
    }

    private func routeRow(_ route: CinemaServerRoute, server: CinemaServerDescriptor) -> some View {
        let isFast = (route.latencyMs ?? 999) <= 110
        let borderColor = route.isSelected ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline
        let fillBg = route.isSelected ? ObsidianPalette.bgSurface : ObsidianPalette.bgCard
        return HStack(spacing: 8) {
            Button {
                Task { await coordinator.selectRoute(route, on: server.id) }
            } label: {
                HStack(spacing: 12) {
                    Image(systemName: route.isSelected ? "checkmark.circle.fill" : "circle")
                        .foregroundStyle(route.isSelected ? ObsidianPalette.watchedMint : ObsidianPalette.textMuted)

                    VStack(alignment: .leading, spacing: 2) {
                        Text(route.label)
                            .font(.system(size: 13.5, weight: .semibold))
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        Text(FramaRedactor.redactURL(route.url))
                            .font(.system(size: 12, design: .monospaced))
                            .foregroundStyle(ObsidianPalette.textMuted)
                            .lineLimit(1)
                    }

                    Spacer()

                    if let ms = route.latencyMs {
                        LatencySignalBarsView(latencyMs: ms)
                        Text("\(ms) ms")
                            .font(.system(size: 12.5, weight: .semibold, design: .monospaced))
                            .foregroundStyle(isFast ? ObsidianPalette.watchedMint : ObsidianPalette.accentGold)
                    } else {
                        Text("未测速")
                            .font(.system(size: 11.5))
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }
                }
                .contentShape(Rectangle())
            }
            .obsidianRowButton(cornerRadius: 10)

            if server.routes.count > 1 && !route.isSelected {
                Button {
                    Task { await coordinator.removeBackupRoute(route, on: server.id) }
                } label: {
                    Image(systemName: "trash")
                        .font(.system(size: 12.5))
                        .foregroundStyle(ObsidianPalette.textMuted)
                        .frame(width: ObsidianMetrics.minTouchTarget, height: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
                .help("删除该备用线路")
                .accessibilityLabel("删除备用线路 \(route.label)")
            }
        }
        .padding(.horizontal, 12)
        .padding(.vertical, 6)
        .frame(minHeight: 54)
        .background(fillBg, in: RoundedRectangle(cornerRadius: 12, style: .continuous))
        .overlay(
            RoundedRectangle(cornerRadius: 12, style: .continuous)
                .strokeBorder(borderColor, lineWidth: 0.9)
        )
    }
}

// MARK: - Push Config to Living-Room Android TV + Real .frama File Importer / Exporter Wizard

public struct EncryptedFramaDocument: FileDocument {
    public static var backupUTType: UTType {
        UTType("io.github.luissuarez.frama.backup")
            ?? UTType(filenameExtension: "frama")
            ?? .plainText
    }

    public static var readableContentTypes: [UTType] {
        var list: [UTType] = [backupUTType]
        if !list.contains(.plainText) {
            list.append(.plainText)
        }
        return list
    }
    public var text: String

    public init(text: String) {
        self.text = text
    }

    public init(configuration: ReadConfiguration) throws {
        if let data = configuration.file.regularFileContents,
           let str = String(data: data, encoding: .utf8)
        {
            self.text = str
        } else {
            self.text = ""
        }
    }

    public func fileWrapper(configuration: WriteConfiguration) throws -> FileWrapper {
        FileWrapper(regularFileWithContents: Data(text.utf8))
    }
}

public struct TvPushAndConfigSyncView: View {
    private enum SyncField: Hashable {
        case pairingURL
        case explicitSecret
        case tvProxyURL
        case backupPassphrase
        case backupPayload
        case pendingSecret(String)
    }

    @ObservedObject public var coordinator: FramaAppCoordinator
    @Environment(\.dismiss) private var dismiss

    @State private var tvPairingURL: String = ""
    @State private var attachOptionalTvProxy = false
    @State private var optionalTvProxyURL: String = ""
    @State private var explicitServerSecret: String = ""
    @State private var configPassphrase: String = ""
    @State private var configPayloadText: String = ""
    @State private var selectedTargetServerID: String = ""
    @State private var pendingSecretDrafts: [String: String] = [:]
    @State private var isImportingFramaFile = false
    @State private var isExportingFramaFile = false
    @State private var exportDocument = EncryptedFramaDocument(text: "")
    @State private var selectedServerHasVaultSecret = false
    @State private var tvPushFeedbackMessage: String?
    @State private var isTvPushError = false
    @State private var feedbackMessage: String?
    @State private var isErrorFeedback = false
    @State private var isTransitioningToQRScanner = false
    @State private var focusToken = UUID()
    @FocusState private var focusedField: SyncField?

    public init(coordinator: FramaAppCoordinator) {
        self.coordinator = coordinator
    }

    public var body: some View {
        #if os(macOS)
        let showSyncIndicators = true
        #else
        let showSyncIndicators = false
        #endif
        return ScrollView(.vertical, showsIndicators: showSyncIndicators) {
            let backupFirst = coordinator.tvPushWizardPrefersBackupSection || !coordinator.pendingDroppedConfigPayload.isEmpty || coordinator.liveServerProfiles.isEmpty
            VStack(alignment: .leading, spacing: 20) {
                HStack {
                    VStack(alignment: .leading, spacing: 3) {
                        #if os(macOS)
                        Text(backupFirst ? "加密配置备份与恢复" : "客厅电视协同与加密备份")
                            .obsidianFont(size: 19, weight: .bold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                        #endif
                        Text(backupFirst ? "导入 .frama 加密备份包一键还原所有媒体服务器与备用线路" : "免遥控器打字推送服务器至电视 · 支持导出或恢复 .frama 加密备份包")
                            .obsidianFont(size: 12.5, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textMuted)
                    }
                    Spacer()
                    #if os(macOS)
                    Button {
                        dismiss()
                    } label: {
                        Text("关闭")
                            .obsidianFont(size: 13.5, weight: .semibold, maxScale: 1.2)
                            .foregroundStyle(ObsidianPalette.textSecondary)
                            .higTouchTarget(minWidth: 52, minHeight: ObsidianMetrics.minTouchTarget)
                    }
                    .obsidianGlassButton()
                    #endif
                }

                if backupFirst {
                    encryptedBackupSectionCard
                    tvPushSectionCard
                } else {
                    tvPushSectionCard
                    encryptedBackupSectionCard
                }

                if let feedbackMessage {
                    Text(feedbackMessage)
                        .obsidianFont(size: 13, weight: .medium, maxScale: 1.2)
                        .foregroundStyle(isErrorFeedback ? ObsidianPalette.dangerRose : ObsidianPalette.watchedMint)
                }
            }
            .padding(22)
        }
        .scrollDismissesKeyboard(.interactively)
        .adaptiveModalWidth(macWidth: 536)
        .background(ObsidianPalette.bgElevated)
        .fileImporter(
            isPresented: $isImportingFramaFile,
            allowedContentTypes: EncryptedFramaDocument.readableContentTypes,
            allowsMultipleSelection: false
        ) { result in
            switch result {
            case .success(let urls):
                guard let url = urls.first else { return }
                let scoped = url.startAccessingSecurityScopedResource()
                defer { if scoped { url.stopAccessingSecurityScopedResource() } }
                do {
                    configPayloadText = try FramaBackupFileReader.readValidatedBackupText(from: url)
                    isErrorFeedback = false
                    feedbackMessage = "已载入备份文件 \(url.lastPathComponent)，请输入口令后点击「解密并恢复服务器」"
                } catch {
                    isErrorFeedback = true
                    feedbackMessage = error.localizedDescription
                }
            case .failure(let err):
                isErrorFeedback = true
                feedbackMessage = FramaRedactor.userFacingMessage(for: err)
            }
        }
        .fileExporter(
            isPresented: $isExportingFramaFile,
            document: exportDocument,
            contentType: EncryptedFramaDocument.backupUTType,
            defaultFilename: "Frama-Servers-Backup.frama"
        ) { result in
            if case .success = result {
                isErrorFeedback = false
                feedbackMessage = "加密备份文件（.frama）已保存"
            }
        }
        .onChange(of: selectedTargetServerID) { _, nextID in
            Task { await refreshVaultSecretStatus(for: nextID) }
        }
        .onAppear {
            if coordinator.isKidsModeActive {
                dismiss()
                return
            }
            selectedTargetServerID = coordinator.tvPushTargetServerID
                ?? coordinator.liveServerProfiles.first(where: \.isActive)?.id
                ?? coordinator.liveServerProfiles.first?.id
                ?? ""
            Task { await refreshVaultSecretStatus(for: selectedTargetServerID) }
            if !coordinator.pendingScannedTvPairURL.isEmpty {
                tvPairingURL = coordinator.pendingScannedTvPairURL
                coordinator.pendingScannedTvPairURL = ""
            }
            if !coordinator.pendingDroppedConfigPayload.isEmpty {
                configPayloadText = coordinator.pendingDroppedConfigPayload
                coordinator.pendingDroppedConfigPayload = ""
                isErrorFeedback = false
                feedbackMessage = "已读取拖入的 .frama 备份包，请输入备份口令完成恢复"
                focusedField = .backupPassphrase
            } else if coordinator.tvPushWizardPrefersBackupSection {
                focusedField = .backupPassphrase
            }
        }
        .onChange(of: focusedField) { _, focused in
            coordinator.setTextFocus(focused != nil, token: focusToken)
        }
        .onDisappear {
            if !isTransitioningToQRScanner {
                coordinator.tvPushTargetServerID = nil
                coordinator.tvPushWizardPrefersBackupSection = false
            }
            isTransitioningToQRScanner = false
            coordinator.setTextFocus(false, token: focusToken)
        }
        .obsidianIOSModalChrome(
            title: (coordinator.tvPushWizardPrefersBackupSection || !coordinator.pendingDroppedConfigPayload.isEmpty || coordinator.liveServerProfiles.isEmpty)
                ? "加密配置备份与恢复"
                : "客厅电视协同与加密备份",
            dismissLabel: "关闭"
        ) {
            dismiss()
        }
    }

    // Section 1: Reverse Push to Living-Room Android TV (Private LAN / Tailscale IP Guarded!)
    private var tvPushSectionCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            Label("一键推送媒体服务器至客厅电视", systemImage: "tv.and.mediabox")
                .obsidianFont(size: 15, weight: .bold, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)

            if coordinator.liveServerProfiles.count > 1 {
                ScrollView(.horizontal, showsIndicators: false) {
                    HStack(spacing: 8) {
                        ForEach(coordinator.liveServerProfiles, id: \.id) { liveSrv in
                            let chosen = selectedTargetServerID == liveSrv.id
                            Button {
                                selectedTargetServerID = liveSrv.id
                            } label: {
                                HStack(spacing: 6) {
                                    Circle()
                                        .fill(ObsidianPalette.serverDotColor(for: liveSrv.serverKind))
                                        .frame(width: 7, height: 7)
                                    Text(liveSrv.name)
                                        .obsidianFont(size: 12.5, weight: chosen ? .bold : .medium, maxScale: 1.15)
                                }
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .padding(.horizontal, 12)
                                .frame(minHeight: 36)
                                .background(chosen ? Color.white.opacity(0.16) : ObsidianPalette.bgElevated, in: Capsule())
                                .overlay(
                                    Capsule().strokeBorder(
                                        chosen ? Color.white.opacity(0.42) : ObsidianPalette.borderHairline,
                                        lineWidth: chosen ? 0.95 : 0.7
                                    )
                                )
                                .higTouchTarget(minWidth: 72, minHeight: ObsidianMetrics.minTouchTarget)
                            }
                            .obsidianGlassButton()
                        }
                    }
                }
            }

            Text("打开电视端「局域网扫码配服」页面，填入电视上显示的局域网配对地址（仅允许局域网或内网组网地址，自动阻断公网地址防外泄）。")
                .obsidianFont(size: 12.5, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textSecondary)

            HStack(spacing: 8) {
                TextField("", text: $tvPairingURL, prompt: ObsidianPalette.prompt("例如 http://192.168.1.88:18920/pair/..."))
                    .textFieldStyle(.plain)
                    .urlInputModifiers()
                    .obsidianFont(size: 13.5, design: .monospaced, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .focused($focusedField, equals: .pairingURL)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 44)
                    .obsidianInputFieldChrome(isFocused: focusedField == .pairingURL, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)

                #if os(iOS)
                Button {
                    let preservedTarget = selectedTargetServerID
                    isTransitioningToQRScanner = true
                    coordinator.tvPushTargetServerID = preservedTarget
                    // Chain deterministically via `onDismiss` callback — ZERO 180ms sleep race on real iOS devices (`[A-P1-03]`)!
                    coordinator.requestTvQRScannerAfterCurrentSheetDismisses()
                } label: {
                    Label("扫一扫", systemImage: "qrcode.viewfinder")
                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.18)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 12)
                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                        .background(ObsidianPalette.bgSurface, in: RoundedRectangle(cornerRadius: 10, style: .continuous))
                        .contentShape(RoundedRectangle(cornerRadius: 10, style: .continuous))
                }
                .obsidianGlassButton(cornerRadius: 10)
                #endif
            }

            if selectedServerHasVaultSecret {
                HStack(spacing: 6) {
                    Image(systemName: "checkmark.shield.fill")
                        .font(.system(size: 12.5))
                        .foregroundStyle(ObsidianPalette.watchedMint)
                    Text("已从系统钥匙串读取该服务器的登录凭据，无需重复输入密码。")
                        .obsidianFont(size: 12, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.watchedMint)
                }
            } else {
                let targetKind = coordinator.liveServerProfiles.first(where: { $0.id == selectedTargetServerID })?.serverKind
                    ?? coordinator.liveServerProfiles.first(where: \.isActive)?.serverKind
                let secretPlaceholder = (targetKind == .emby || targetKind == .jellyfin)
                    ? "填入该服务器的登录密码（家庭免密账号可留空直接推送）"
                    : "填入该服务器的登录密码或访问令牌以发送给电视"
                SecureField("", text: $explicitServerSecret, prompt: ObsidianPalette.prompt(secretPlaceholder))
                    .textFieldStyle(.plain)
                    .obsidianFont(size: 13.5, maxScale: 1.25)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .focused($focusedField, equals: .explicitSecret)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 44)
                    .obsidianInputFieldChrome(isFocused: focusedField == .explicitSecret, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)
            }

            Toggle(isOn: $attachOptionalTvProxy) {
                VStack(alignment: .leading, spacing: 2) {
                    Text("附带客厅电视专用局域网代理（可选）")
                        .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                    Text("本机始终跟随系统网络，此处填写的代理仅下发给客厅 Android TV。")
                        .obsidianFont(size: 11.5, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textMuted)
                }
            }
            .toggleStyle(ObsidianSwitchToggleStyle())

            if attachOptionalTvProxy {
                TextField("", text: $optionalTvProxyURL, prompt: ObsidianPalette.prompt("例如 http://192.168.1.2:7890（请勿包含密码）"))
                    .textFieldStyle(.plain)
                    .urlInputModifiers()
                    .textContentType(.URL)
                    .obsidianFont(size: 13.5, design: .monospaced, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                    .focused($focusedField, equals: .tvProxyURL)
                    .padding(.horizontal, 12)
                    .frame(minHeight: 44)
                    .obsidianInputFieldChrome(isFocused: focusedField == .tvProxyURL, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)
            }

            Button {
                Task { await pushToLivingRoomTV() }
            } label: {
                Text("推送至客厅电视")
                    .obsidianFont(size: 13.5, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.ctaText)
                    .padding(.horizontal, 18)
                    .frame(minHeight: ObsidianMetrics.minTouchTarget)
                    .background(ObsidianPalette.ctaFill, in: Capsule())
            }
            .obsidianPrimaryCTAButton()

            if let tvPushFeedbackMessage {
                Text(tvPushFeedbackMessage)
                    .obsidianFont(size: 12.5, weight: .medium, maxScale: 1.2)
                    .foregroundStyle(isTvPushError ? ObsidianPalette.dangerRose : ObsidianPalette.watchedMint)
            }
        }
        .padding(16)
        .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    // Section 2: Encrypted .frama File Import & Export
    private var encryptedBackupSectionCard: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Label("跨设备加密配置备份（.frama）", systemImage: "lock.doc")
                    .obsidianFont(size: 15, weight: .bold, maxScale: 1.2)
                    .foregroundStyle(ObsidianPalette.textPrimary)
                Spacer()
                Button {
                    isImportingFramaFile = true
                } label: {
                    Label("选择备份文件…", systemImage: "folder")
                        .obsidianFont(size: 12.5, weight: .semibold, maxScale: 1.15)
                        .foregroundStyle(ObsidianPalette.textPrimary)
                        .padding(.horizontal, 12)
                        .frame(minHeight: 38)
                        .background(ObsidianPalette.bgSurface, in: Capsule())
                        .higTouchTarget(minWidth: 108, minHeight: ObsidianMetrics.minTouchTarget)
                }
                .obsidianGlassButton()
            }

            SecureField("", text: $configPassphrase, prompt: ObsidianPalette.prompt("设置或输入备份保护口令（至少 6 位）"))
                .textFieldStyle(.plain)
                .obsidianFont(size: 13.5, maxScale: 1.25)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .backupPassphrase)
                .padding(.horizontal, 12)
                .frame(minHeight: 44)
                .obsidianInputFieldChrome(isFocused: focusedField == .backupPassphrase, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)

            TextField("", text: $configPayloadText, prompt: ObsidianPalette.prompt("选择 .frama 文件自动载入，或直接粘贴加密备份串"))
                .textFieldStyle(.plain)
                .accountInputModifiers()
                .obsidianFont(size: 12.5, design: .monospaced, maxScale: 1.2)
                .foregroundStyle(ObsidianPalette.textPrimary)
                .focused($focusedField, equals: .backupPayload)
                .padding(.horizontal, 12)
                .frame(minHeight: 44)
                .obsidianInputFieldChrome(isFocused: focusedField == .backupPayload, cornerRadius: 10, fillColor: ObsidianPalette.bgElevated)

            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) {
                    Button {
                        Task { await exportEncryptedBundle(saveToFile: true) }
                    } label: {
                        Label("导出 .frama 备份文件…", systemImage: "square.and.arrow.up")
                            .obsidianFont(size: 13, weight: .semibold, maxScale: 1.18)
                            .lineLimit(1)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 16)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgSurface, in: Capsule())
                    }
                    .obsidianGlassButton()
                    .fixedSize(horizontal: true, vertical: false)

                    Button {
                        Task { await importEncryptedBundleForApple() }
                    } label: {
                        Text("解密并恢复服务器")
                            .obsidianFont(size: 13, weight: .bold, maxScale: 1.18)
                            .lineLimit(1)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .padding(.horizontal, 18)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(Color.white.opacity(0.16), in: Capsule())
                            .overlay(Capsule().strokeBorder(Color.white.opacity(0.42), lineWidth: 0.95))
                    }
                    .obsidianGlassButton()
                    .fixedSize(horizontal: true, vertical: false)
                }
                VStack(spacing: 10) {
                    Button {
                        Task { await exportEncryptedBundle(saveToFile: true) }
                    } label: {
                        Label("导出 .frama 备份文件…", systemImage: "square.and.arrow.up")
                            .obsidianFont(size: 13, weight: .semibold, maxScale: 1.18)
                            .lineLimit(1)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(ObsidianPalette.bgSurface, in: Capsule())
                    }
                    .obsidianGlassButton()

                    Button {
                        Task { await importEncryptedBundleForApple() }
                    } label: {
                        Text("解密并恢复服务器")
                            .obsidianFont(size: 13, weight: .bold, maxScale: 1.18)
                            .lineLimit(1)
                            .foregroundStyle(ObsidianPalette.textPrimary)
                            .frame(maxWidth: .infinity)
                            .frame(minHeight: ObsidianMetrics.minTouchTarget)
                            .background(Color.white.opacity(0.16), in: Capsule())
                            .overlay(Capsule().strokeBorder(Color.white.opacity(0.42), lineWidth: 0.95))
                    }
                    .obsidianGlassButton()
                }
            }

            // Inline One-Step Re-Activation Cards for Imported Pending Servers (Never Leave Users Hanging!)
            if !coordinator.pendingImportedServers.isEmpty {
                Divider().overlay(ObsidianPalette.borderHairline)

                VStack(alignment: .leading, spacing: 10) {
                    Text("待补录密码以完成激活的服务器（共 \(coordinator.pendingImportedServers.count) 台）")
                        .obsidianFont(size: 13, weight: .bold, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.accentGold)

                    Text("出于安全保护，备份包不包含原始明文密码。输入对应密码或令牌后即可立即连接并恢复全部备用线路：")
                        .obsidianFont(size: 12, maxScale: 1.2)
                        .foregroundStyle(ObsidianPalette.textSecondary)

                    ForEach(Array(coordinator.pendingImportedServers.enumerated()), id: \.offset) { _, pending in
                        let rowKey = "\(pending.serverKind)::\(pending.baseUrl)::\(pending.username)"
                        VStack(alignment: .leading, spacing: 8) {
                            HStack(spacing: 8) {
                                Circle()
                                    .fill(ObsidianPalette.serverDotColor(for: pending.serverKind))
                                    .frame(width: 8, height: 8)
                                Text("\(pending.name) (\(ObsidianPalette.serverKindDisplayName(pending.serverKind)))")
                                    .obsidianFont(size: 13, weight: .semibold, maxScale: 1.2)
                                    .foregroundStyle(ObsidianPalette.textPrimary)
                                Spacer()
                                Text(pending.username)
                                    .font(.system(size: 12, design: .monospaced))
                                    .foregroundStyle(ObsidianPalette.textMuted)
                            }

                            let allowsEmptyLanPassword = (pending.serverKind == .emby || pending.serverKind == .jellyfin)
                            let pendingPlaceholder: String = {
                                if pending.serverKind == .plex {
                                    return "输入 Plex 访问令牌"
                                }
                                if allowsEmptyLanPassword {
                                    return "输入 \(pending.username) 的密码（免密账号可直接激活）"
                                }
                                return "输入 \(pending.username) 的登录密码"
                            }()
                            HStack(spacing: 8) {
                                SecureField(
                                    "",
                                    text: Binding(
                                        get: { pendingSecretDrafts[rowKey] ?? "" },
                                        set: { pendingSecretDrafts[rowKey] = $0 }
                                    ),
                                    prompt: ObsidianPalette.prompt(pendingPlaceholder)
                                )
                                .textFieldStyle(.plain)
                                .accountInputModifiers()
                                .obsidianFont(size: 13, maxScale: 1.25)
                                .foregroundStyle(ObsidianPalette.textPrimary)
                                .focused($focusedField, equals: .pendingSecret(rowKey))
                                .padding(.horizontal, 12)
                                .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                .obsidianInputFieldChrome(isFocused: focusedField == .pendingSecret(rowKey), cornerRadius: 9, fillColor: ObsidianPalette.bgCard)

                                Button {
                                    Task {
                                        let draft = (pendingSecretDrafts[rowKey] ?? "").trimmingCharacters(in: .whitespacesAndNewlines)
                                        if !allowsEmptyLanPassword && draft.isEmpty {
                                            isErrorFeedback = true
                                            feedbackMessage = "请先输入「\(pending.name)」的密码或令牌"
                                            return
                                        }
                                        do {
                                            try await coordinator.activatePendingImportedServer(pending, secret: draft)
                                            pendingSecretDrafts.removeValue(forKey: rowKey)
                                            isErrorFeedback = false
                                            feedbackMessage = "已成功连接并激活「\(pending.name)」"
                                        } catch {
                                            isErrorFeedback = true
                                            feedbackMessage = FramaRedactor.userFacingMessage(for: error)
                                        }
                                    }
                                } label: {
                                    Text("激活连接")
                                        .obsidianFont(size: 12.5, weight: .bold, maxScale: 1.15)
                                        .foregroundStyle(ObsidianPalette.textPrimary)
                                        .padding(.horizontal, 14)
                                        .frame(minHeight: ObsidianMetrics.minTouchTarget)
                                        .background(Color.white.opacity(0.16), in: Capsule())
                                        .overlay(Capsule().strokeBorder(Color.white.opacity(0.42), lineWidth: 0.9))
                                }
                                .obsidianGlassButton()
                            }
                        }
                        .padding(12)
                        .background(ObsidianPalette.bgElevated, in: RoundedRectangle(cornerRadius: 11, style: .continuous))
                    }
                }
            }
        }
        .padding(16)
        .background(ObsidianPalette.bgCard, in: RoundedRectangle(cornerRadius: 14, style: .continuous))
    }

    private func refreshVaultSecretStatus(for serverID: String) async {
        guard !coordinator.isKidsModeActive,
              coordinator.canMutateActiveRemoteServer,
              !serverID.isEmpty,
              let coreClient = coordinator.coreClient
        else {
            selectedServerHasVaultSecret = false
            return
        }
        selectedServerHasVaultSecret = await coreClient.hasVaultSecret(forServerID: serverID)
    }

    private func pushToLivingRoomTV() async {
        tvPushFeedbackMessage = nil
        guard !coordinator.isKidsModeActive && coordinator.canMutateActiveRemoteServer else {
            isTvPushError = true
            tvPushFeedbackMessage = "儿童模式下禁止推送或读取家长服务器凭据"
            return
        }
        let trimmedPair = tvPairingURL.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmedPair.isEmpty else {
            isTvPushError = true
            tvPushFeedbackMessage = "请先填入客厅电视屏幕上显示的局域网配对地址"
            return
        }
        guard let coreClient = coordinator.coreClient else { return }

        var validatedProxy: String?
        if attachOptionalTvProxy && !optionalTvProxyURL.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty {
            do {
                validatedProxy = try coreClient.validateTvProxy(optionalTvProxyURL)
            } catch {
                isTvPushError = true
                tvPushFeedbackMessage = FramaRedactor.userFacingMessage(for: error)
                return
            }
        }

        do {
            let liveServers = try await coreClient.listServers()
            let chosenLive = liveServers.first(where: { $0.id == selectedTargetServerID })
                ?? liveServers.first(where: \.isActive)
                ?? liveServers.first
            if let activeLive = chosenLive {
                try await coreClient.pushServerToLivingRoomTV(
                    pairURL: trimmedPair,
                    server: activeLive,
                    explicitPasswordOrToken: explicitServerSecret,
                    optionalTvProxyURL: validatedProxy
                )
                isTvPushError = false
                tvPushFeedbackMessage = "已将「\(activeLive.name)」安全推送至客厅电视"
            } else {
                isTvPushError = true
                tvPushFeedbackMessage = "请先在本机连接至少一台媒体服务器，再推送至客厅电视"
            }
        } catch {
            isTvPushError = true
            tvPushFeedbackMessage = FramaRedactor.userFacingMessage(for: error)
        }
    }

    private func exportEncryptedBundle(saveToFile: Bool) async {
        guard !coordinator.isKidsModeActive && coordinator.canMutateActiveRemoteServer else {
            isErrorFeedback = true
            feedbackMessage = "儿童模式下禁止导出服务器配置备份"
            return
        }
        guard let coreClient = coordinator.coreClient else { return }
        do {
            let exported = try await coreClient.exportEncryptedConfig(passphrase: configPassphrase)
            configPayloadText = exported
            exportDocument = EncryptedFramaDocument(text: exported)
            isErrorFeedback = false
            feedbackMessage = "已生成加密备份包"
            if saveToFile {
                isExportingFramaFile = true
            }
        } catch {
            isErrorFeedback = true
            feedbackMessage = FramaRedactor.userFacingMessage(for: error)
        }
    }

    private func importEncryptedBundleForApple() async {
        if coordinator.isKidsModeActive {
            isErrorFeedback = true
            feedbackMessage = "儿童模式下禁止导入或覆盖服务器备份，请先由家长验证退出儿童模式"
            return
        }
        guard let coreClient = coordinator.coreClient else { return }
        do {
            let report = try await coreClient.importEncryptedConfigForApple(
                payload: configPayloadText.trimmingCharacters(in: .whitespacesAndNewlines),
                passphrase: configPassphrase
            )
            coordinator.pendingImportedServers = report.pendingServers
            await coordinator.reloadLiveServersAndHome()
            isErrorFeedback = false
            if report.pendingServers.isEmpty {
                let proxyNote = report.strippedTvProxyCount > 0 ? "，已自动忽略 \(report.strippedTvProxyCount) 条电视专用代理" : ""
                feedbackMessage = "已恢复「\(report.sourceProfileName)」（合并 \(report.mergedRouteCount) 条备用线路\(proxyNote)）"
            } else {
                feedbackMessage = "已解密「\(report.sourceProfileName)」，请在上方列表中输入密码激活 \(report.pendingServers.count) 台服务器（合并 \(report.mergedRouteCount) 条线路）"
            }
        } catch {
            isErrorFeedback = true
            feedbackMessage = FramaRedactor.userFacingMessage(for: error)
        }
    }
}
