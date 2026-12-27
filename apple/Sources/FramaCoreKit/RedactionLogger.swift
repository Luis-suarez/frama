import Foundation
import os

/// Unified credential & URL redaction bridge backed directly by Rust Core's deterministic
/// sanitizer (`redactDiagnosticText` / `redactDiagnosticUrl`), ensuring zero leakage of
/// `api_key=`, `X-Emby-Token`, `X-Plex-Token`, `authx`, passwords, URL userinfo, or `/pair/` & `/r/` handles.
public enum FramaRedactor {
    public static func redactText(_ raw: String) -> String {
        guard !raw.isEmpty else { return "" }
        return redactDiagnosticText(raw: raw)
    }

    public static func redactURL(_ rawURL: String) -> String {
        guard !rawURL.isEmpty else { return "" }
        return redactDiagnosticUrl(rawUrl: rawURL)
    }

    public static func redactURL(_ url: URL) -> String {
        redactURL(url.absoluteString)
    }

    public static func userFacingMessage(for error: Error) -> String {
        if let coreErr = error as? CoreError {
            switch coreErr {
            case .InvalidInput(let detail):
                return redactText(detail)
            case .Network(let detail):
                return "网络连接异常：\(redactText(detail))"
            case .AuthFailed(let detail):
                return "认证已失效或账号密码错误：\(redactText(detail))"
            case .NoActiveServer:
                return "尚未连接媒体服务器，请先添加或选择一台服务器"
            case .Storage(let detail):
                return "本地安全存储异常：\(redactText(detail))"
            case .Pairing(let detail):
                return "局域网配对异常：\(redactText(detail))"
            case .UnsupportedMedia(let detail):
                return "当前媒体格式暂不支持直连播放：\(redactText(detail))"
            }
        }
        return redactText(error.localizedDescription)
    }
}

public enum FramaLog {
    private static let subsystem = "io.github.luissuarez.frama.apple"
    public static let core = Logger(subsystem: subsystem, category: "core")
    public static let player = Logger(subsystem: subsystem, category: "player")
    public static let ui = Logger(subsystem: subsystem, category: "ui")

    public static func info(_ logger: Logger = core, _ message: String) {
        let sanitized = FramaRedactor.redactText(message)
        logger.info("\(sanitized)")
    }

    public static func warning(_ logger: Logger = core, _ message: String) {
        let sanitized = FramaRedactor.redactText(message)
        logger.warning("\(sanitized)")
    }

    public static func error(_ logger: Logger = core, _ message: String) {
        let sanitized = FramaRedactor.redactText(message)
        logger.error("\(sanitized)")
    }
}
