import DotrinoNativeUI
import Foundation

/// El texto de lo que está llegando a un chat: por dónde viene, cómo va y, si no llega, por qué
/// (dueño, 2026-12-16). El mismo que la web (src/arriving.js), con las mismas claves `transfer.*`.
func arrivingText(_ x: MessengerEngine.Arriving, long: Bool) -> String {
    if x.processing { return t(long ? "conv.processing" : "list.processing") }
    let has = { (k: String) in I18n.dict[DotrinoLang.shared.code]?[k] != nil }
    let via = has("transfer.via.\(x.via)") ? t("transfer.via.\(x.via)") : ""
    let pct = "\(x.got * 100 / max(1, x.of))"
    let why: String
    if x.code == "mailbox-fetch-failed" {
        if x.status == 404 || x.status == 410 { why = t("transfer.why.gone") }
        else if let st = x.status { why = t("transfer.why.status", ["status": st]) }
        else { why = t("transfer.why.mailbox-failed") }
    } else if let c = x.code, has("transfer.why.\(c)") { why = t("transfer.why.\(c)") }
    else { why = t("transfer.why.other", ["code": x.code ?? "?"]) }
    let key = x.failed ? (x.retrying ? (long ? "transfer.retrying" : "transfer.retryingShort") : (long ? "transfer.failed" : "transfer.failedShort"))
                       : x.asking > 0 ? (long ? "transfer.asking" : "transfer.askingShort")
                       : (long ? "transfer.coming" : "transfer.comingShort")
    return t(key, ["via": via, "pct": pct, "why": why, "n": x.asking])
}
