import Foundation
import UIKit
import Vision
import VisionKit
import Capacitor

/// SteadyCent's own iPhone features, called from the app as Capacitor.Plugins.SteadyNative:
///  - scanDocument(): Apple's document scanner (finds the receipt's edges, straightens and cleans it up).
///    Resolves { pages: [base64 JPEG] }, rejects with code "cancelled" if the person backs out.
///  - recognizeText({ image: base64 }): Apple's on-device text recognition (Vision). Nothing leaves the phone.
///    Resolves { text } with one printed line per row, left to right, so a name and its price stay together.
///  - isAvailable(): { scanner: Bool, text: Bool }
@objc(SteadyNativePlugin)
public class SteadyNativePlugin: CAPPlugin, CAPBridgedPlugin, VNDocumentCameraViewControllerDelegate {
    public let identifier = "SteadyNativePlugin"
    public let jsName = "SteadyNative"
    public let pluginMethods: [CAPPluginMethod] = [
        CAPPluginMethod(name: "isAvailable", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "scanDocument", returnType: CAPPluginReturnPromise),
        CAPPluginMethod(name: "recognizeText", returnType: CAPPluginReturnPromise)
    ]

    private var scanCall: CAPPluginCall?

    @objc func isAvailable(_ call: CAPPluginCall) {
        call.resolve(["scanner": VNDocumentCameraViewController.isSupported, "text": true])
    }

    // MARK: document scanner

    @objc func scanDocument(_ call: CAPPluginCall) {
        guard VNDocumentCameraViewController.isSupported else {
            call.reject("The document scanner isn't available on this device.", "unavailable")
            return
        }
        DispatchQueue.main.async {
            guard let presenter = self.bridge?.viewController else {
                call.reject("Couldn't open the scanner.", "failed")
                return
            }
            self.scanCall = call
            let scanner = VNDocumentCameraViewController()
            scanner.delegate = self
            scanner.modalPresentationStyle = .fullScreen
            presenter.present(scanner, animated: true)
        }
    }

    public func documentCameraViewController(_ controller: VNDocumentCameraViewController, didFinishWith scan: VNDocumentCameraScan) {
        let call = scanCall
        scanCall = nil
        let count = min(scan.pageCount, 6)
        var images: [UIImage] = []
        for i in 0..<count { images.append(scan.imageOfPage(at: i)) }
        controller.dismiss(animated: true) {
            DispatchQueue.global(qos: .userInitiated).async {
                var pages: [String] = []
                for img in images {
                    let small = SteadyNativePlugin.downscale(img, maxPixels: 6_000_000)
                    if let data = small.jpegData(compressionQuality: 0.85) {
                        pages.append(data.base64EncodedString())
                    }
                }
                if pages.isEmpty {
                    call?.reject("No pages were scanned.", "failed")
                } else {
                    call?.resolve(["pages": pages])
                }
            }
        }
    }

    public func documentCameraViewControllerDidCancel(_ controller: VNDocumentCameraViewController) {
        let call = scanCall
        scanCall = nil
        controller.dismiss(animated: true) { call?.reject("Cancelled", "cancelled") }
    }

    public func documentCameraViewController(_ controller: VNDocumentCameraViewController, didFailWithError error: Error) {
        let call = scanCall
        scanCall = nil
        controller.dismiss(animated: true) { call?.reject(error.localizedDescription, "failed") }
    }

    // MARK: text recognition

    @objc func recognizeText(_ call: CAPPluginCall) {
        guard let b64 = call.getString("image"),
              let data = Data(base64Encoded: b64, options: .ignoreUnknownCharacters),
              let image = UIImage(data: data),
              let cg = image.cgImage else {
            call.reject("That image couldn't be read.", "bad_image")
            return
        }
        let orientation = CGImagePropertyOrientation(image.imageOrientation)
        DispatchQueue.global(qos: .userInitiated).async {
            let request = VNRecognizeTextRequest()
            request.recognitionLevel = .accurate
            request.usesLanguageCorrection = false   // keep prices and codes exactly as printed
            request.minimumTextHeight = 0.006
            let handler = VNImageRequestHandler(cgImage: cg, orientation: orientation, options: [:])
            do {
                try handler.perform([request])
            } catch {
                call.reject("Text recognition failed.", "failed")
                return
            }
            struct Word { let text: String; let x: CGFloat; let midY: CGFloat; let height: CGFloat }
            var words: [Word] = []
            for obs in request.results ?? [] {
                guard let best = obs.topCandidates(1).first else { continue }
                let box = obs.boundingBox   // normalised, origin bottom-left
                words.append(Word(text: best.string, x: box.minX, midY: box.midY, height: box.height))
            }
            // Group pieces that sit on the same printed row (Vision often splits a name from its price).
            words.sort { $0.midY > $1.midY }
            var rows: [[Word]] = []
            for w in words {
                if var last = rows.last, let ref = last.first,
                   abs(ref.midY - w.midY) < max(ref.height, w.height) * 0.55 {
                    last.append(w)
                    rows[rows.count - 1] = last
                } else {
                    rows.append([w])
                }
            }
            let text = rows
                .map { $0.sorted { $0.x < $1.x }.map { $0.text }.joined(separator: "  ") }
                .joined(separator: "\n")
            call.resolve(["text": text, "lines": rows.count])
        }
    }

    // MARK: helpers

    static func downscale(_ image: UIImage, maxPixels: CGFloat) -> UIImage {
        let w = image.size.width * image.scale, h = image.size.height * image.scale
        if w * h <= maxPixels { return image }
        let f = sqrt(maxPixels / (w * h))
        let size = CGSize(width: floor(w * f), height: floor(h * f))
        let format = UIGraphicsImageRendererFormat.default()
        format.scale = 1
        return UIGraphicsImageRenderer(size: size, format: format).image { _ in
            image.draw(in: CGRect(origin: .zero, size: size))
        }
    }
}

extension CGImagePropertyOrientation {
    init(_ o: UIImage.Orientation) {
        switch o {
        case .up: self = .up
        case .upMirrored: self = .upMirrored
        case .down: self = .down
        case .downMirrored: self = .downMirrored
        case .left: self = .left
        case .leftMirrored: self = .leftMirrored
        case .right: self = .right
        case .rightMirrored: self = .rightMirrored
        @unknown default: self = .up
        }
    }
}
