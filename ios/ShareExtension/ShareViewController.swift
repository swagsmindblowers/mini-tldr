import UIKit
import UniformTypeIdentifiers

/// iOS Share -> Skim. v1 handles text and links; it hands them to the app as skim://share?text=...
/// shortcut: files/PDFs/images need an App Group container + a Rust reader, add when we can test on a device.
class ShareViewController: UIViewController {
  override func viewDidAppear(_ animated: Bool) {
    super.viewDidAppear(animated)
    Task {
      let text = await sharedText()
      guard let text, !text.isEmpty,
            let q = text.addingPercentEncoding(withAllowedCharacters: .urlQueryAllowed),
            let url = URL(string: "skim://share?text=\(q)") else {
        return finish("Skim can summarize text and links for now.")
      }
      open(url)
      extensionContext?.completeRequest(returningItems: nil)
    }
  }

  private func sharedText() async -> String? {
    for item in extensionContext?.inputItems as? [NSExtensionItem] ?? [] {
      for p in item.attachments ?? [] {
        if p.hasItemConformingToTypeIdentifier(UTType.url.identifier),
           let u = try? await p.loadItem(forTypeIdentifier: UTType.url.identifier) as? URL { return u.absoluteString }
        if p.hasItemConformingToTypeIdentifier(UTType.plainText.identifier),
           let t = try? await p.loadItem(forTypeIdentifier: UTType.plainText.identifier) as? String { return t }
      }
    }
    return nil
  }

  // Extensions have no UIApplication.shared; walk the responder chain to reach openURL.
  private func open(_ url: URL) {
    var r: UIResponder? = self
    while let n = r {
      if let app = n as? UIApplication { app.open(url); return }
      r = n.next
    }
  }

  private func finish(_ msg: String) {
    let a = UIAlertController(title: "Skim", message: msg, preferredStyle: .alert)
    a.addAction(UIAlertAction(title: "OK", style: .default) { _ in self.extensionContext?.completeRequest(returningItems: nil) })
    present(a, animated: true)
  }
}
