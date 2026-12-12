import DotrinoNative
import DotrinoNativeUI
import SwiftUI
import UserNotifications

@main
struct MessengerApp: App {
    @UIApplicationDelegateAdaptor(AppDelegate.self) private var delegate

    init() {
        // Before any key or store: the phone's Dotrino apps share keychain and files
        // (dotrino-native/docs/DISENO.md §2.1). Without the groups it stops here, instead of
        // silently becoming another device.
        do { try SharedStorage.share(keychainAccessGroup: "P7G853375S.com.dotrino.shared", appGroup: "group.com.dotrino") }
        catch { fatalError("shared storage: \(error)") }
        // The ecosystem's components with the home's look («Cool & Cozy»).
        DotrinoPalette.use(.coolAndCozy)
    }

    var body: some Scene { WindowGroup { RootView() } }
}

/// Only for what SwiftUI has no hook for: the APNs token, which the ring needs, and what happens
/// when a notice is tapped.
final class AppDelegate: NSObject, UIApplicationDelegate, UNUserNotificationCenterDelegate {
    func application(_ app: UIApplication, didFinishLaunchingWithOptions o: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        UNUserNotificationCenter.current().delegate = self
        return true
    }
    /// TAPPED: the notice opens the account it is of, and its conversation (owner, 2026-12-11: «la
    /// notificación debería abrir la cuenta que recibe los mensajes»).
    func userNotificationCenter(_ c: UNUserNotificationCenter, didReceive r: UNNotificationResponse) async {
        let info = r.notification.request.content.userInfo
        await AppModel.tapped(account: info["account"] as? String, contact: info["contact"] as? String)
    }
    /// With the app on screen, only what is for ANOTHER account is shown: what is for this one is
    /// already in the chat.
    func userNotificationCenter(_ c: UNUserNotificationCenter, willPresent n: UNNotification) async -> UNNotificationPresentationOptions {
        let account = n.request.content.userInfo["account"] as? String
        await AppModel.noteWaiting(account)
        return await AppModel.isOtherAccount(account) ? [.banner, .list, .sound] : []
    }
    func application(_ app: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken token: Data) {
        let t = DotrinoPush.token(token)
        Task { @MainActor in AppModel.pushToken(t) }
    }
    func application(_ app: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {
        print("messenger: APNs registration failed:", error)
    }
}

/// «Cool & Cozy», the home's and the PWA's (src/style.css :root). The same as colors.xml.
enum Palette {
    static let bg = Color(hex: 0xF4F7F9)
    static let card = Color(hex: 0xFFFFFF)
    static let card2 = Color(hex: 0xF1F4F6)
    static let line = Color(hex: 0xE3E9ED)
    static let line2 = Color(hex: 0xCFD8DE)
    static let text = Color(hex: 0x181C1E)
    static let muted = Color(hex: 0x4A5560)
    static let accent = Color(hex: 0x00658C)
    static let onAccent = Color.white
    static let online = Color(hex: 0x00897B)
    static let gold = Color(hex: 0xC98A00)
    static let danger = Color(hex: 0xBA1A1A)
}

extension Color {
    init(hex: UInt32) {
        self.init(red: Double((hex >> 16) & 0xFF) / 255, green: Double((hex >> 8) & 0xFF) / 255, blue: Double(hex & 0xFF) / 255)
    }
}
