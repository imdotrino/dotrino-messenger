import DotrinoNative
import Foundation

/// THE THREAD OF A PERSON WHO WRITES THROUGH ONE OF MY DEVICES: `<device key>#<chat id>`. The key has
/// no «#»; the id may, so it is cut at the FIRST. Same rules as the PWA (src/utils/chat.js) and
/// @dotrino/remote-agent (src/own.js).
struct Chat: Equatable {
    let id: String
    let title: String

    static func key(_ pub: String, _ id: String) -> String { pub + "#" + id }
    static func device(of key: String) -> String { key.firstIndex(of: "#").map { String(key[..<$0]) } ?? key }
    static func id(of key: String) -> String? {
        guard let i = key.firstIndex(of: "#") else { return nil }
        let id = String(key[key.index(after: i)...])
        return id.isEmpty ? nil : id
    }

    /// The `chat` of a message; nil if it is not there or cannot be understood.
    static func read(_ raw: JSON?) -> Chat? {
        guard let id = raw?["id"]?.string, (1...64).contains(id.unicodeScalars.count),
              id.unicodeScalars.allSatisfy({ (0x21...0x7e).contains($0.value) }) else { return nil }
        let clean = String((raw?["title"]?.string ?? "").unicodeScalars.filter { $0.value >= 0x20 && $0.value != 0x7f }.map(Character.init))
        let title = String(clean.trimmingCharacters(in: .whitespaces).prefix(80))
        return Chat(id: id, title: title.isEmpty ? id : title)
    }
}
