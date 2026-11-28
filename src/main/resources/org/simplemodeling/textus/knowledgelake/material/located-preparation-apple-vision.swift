import Foundation
import CoreGraphics
import ImageIO
import Vision
import UniformTypeIdentifiers

// Fixed host capability. All originals and PNGs remain in memory; input has no file selector.
enum PreparationError: Error { case invalidInput, invalidPage, rendering, recognition, outputLimit }
let inputLimit = 56 * 1024 * 1024
let outputLimit = 32 * 1024 * 1024
let maximumOriginal = 40_000_000
let maximumSide = 2048

func bitmap(_ width: Int, _ height: Int) throws -> CGContext {
    guard width > 0, height > 0, width <= maximumSide, height <= maximumSide,
          let context = CGContext(data: nil, width: width, height: height, bitsPerComponent: 8,
                                  bytesPerRow: 0, space: CGColorSpaceCreateDeviceRGB(),
                                  bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)
    else { throw PreparationError.rendering }
    context.setFillColor(red: 1, green: 1, blue: 1, alpha: 1)
    context.fill(CGRect(x: 0, y: 0, width: width, height: height))
    context.setFillColor(red: 0, green: 0, blue: 0, alpha: 1)
    return context
}

func render(_ page: CGPDFPage, _ rotation: Int) throws -> CGImage {
    let box = page.getBoxRect(.mediaBox)
    guard box.width.isFinite, box.height.isFinite, box.width > 0, box.height > 0,
          box.width <= 100000, box.height <= 100000 else { throw PreparationError.rendering }
    let angle = ((Int(page.rotationAngle) + rotation) % 360 + 360) % 360
    guard [0, 90, 180, 270].contains(angle) else { throw PreparationError.rendering }
    let logicalWidth = (angle == 90 || angle == 270) ? box.height : box.width
    let logicalHeight = (angle == 90 || angle == 270) ? box.width : box.height
    let scale = min(2.0, Double(maximumSide) / max(logicalWidth, logicalHeight))
    let width = max(1, Int(floor(logicalWidth * scale)))
    let height = max(1, Int(floor(logicalHeight * scale)))
    let context = try bitmap(width, height)
    // getDrawingTransform fits the logical page. Explicit CTM scale supplies raster resolution.
    context.scaleBy(x: CGFloat(width) / logicalWidth, y: CGFloat(height) / logicalHeight)
    context.concatenate(page.getDrawingTransform(.mediaBox,
        rect: CGRect(x: 0, y: 0, width: logicalWidth, height: logicalHeight),
        rotate: Int32(rotation), preserveAspectRatio: true))
    context.drawPDFPage(page)
    guard let image = context.makeImage() else { throw PreparationError.rendering }
    return image
}

func rotated(_ image: CGImage, _ rotation: Int) throws -> CGImage {
    if rotation == 0 { return image }
    let sideways = rotation == 90 || rotation == 270
    let width = sideways ? image.height : image.width
    let height = sideways ? image.width : image.height
    let context = try bitmap(width, height)
    context.translateBy(x: CGFloat(width) / 2, y: CGFloat(height) / 2)
    context.rotate(by: -CGFloat(rotation) * .pi / 180)
    context.draw(image, in: CGRect(x: -CGFloat(image.width) / 2, y: -CGFloat(image.height) / 2,
                                 width: CGFloat(image.width), height: CGFloat(image.height)))
    guard let result = context.makeImage() else { throw PreparationError.rendering }
    return result
}

func clipped(_ image: CGImage, _ region: [String: Any]?) throws -> CGImage {
    guard let region = region else { return image }
    guard Set(region.keys) == Set(["x", "y", "width", "height", "origin", "rotation"]),
          region["origin"] as? String == "top-left",
          let x = region["x"] as? Double, let y = region["y"] as? Double,
          let width = region["width"] as? Double, let height = region["height"] as? Double,
          [x, y, width, height].allSatisfy({ $0.isFinite }), x >= 0, y >= 0,
          width > 0, height > 0, x + width <= 1, y + height <= 1 else { throw PreparationError.invalidInput }
    // CGImage cropping uses top-left pixel coordinates, independently of CGContext's PDF coordinates.
    let left = floor(x * Double(image.width)), top = floor(y * Double(image.height))
    let right = min(Double(image.width), ceil((x + width) * Double(image.width)))
    let bottom = min(Double(image.height), ceil((y + height) * Double(image.height)))
    guard right > left, bottom > top,
          let result = image.cropping(to: CGRect(x: left, y: top, width: right-left, height: bottom-top))
    else { throw PreparationError.rendering }
    return result
}

func png(_ image: CGImage) throws -> Data {
    let data = NSMutableData()
    guard let destination = CGImageDestinationCreateWithData(data, UTType.png.identifier as CFString, 1, nil)
    else { throw PreparationError.rendering }
    CGImageDestinationAddImage(destination, image, nil)
    guard CGImageDestinationFinalize(destination) else { throw PreparationError.rendering }
    return data as Data
}

func readings(_ image: CGImage) throws -> ([[String: String]], Int) {
    let request = VNRecognizeTextRequest()
    request.recognitionLevel = .accurate
    request.usesLanguageCorrection = false
    try VNImageRequestHandler(cgImage: image, options: [:]).perform([request])
    guard let results = request.results, results.count <= 1024 else { throw PreparationError.recognition }
    let values = try results.map { observation -> [String: String] in
        guard let candidate = observation.topCandidates(1).first else { throw PreparationError.recognition }
        let text = candidate.string.components(separatedBy: .controlCharacters).joined(separator: " ")
        guard !text.isEmpty, text.utf16.count <= 4096 else { throw PreparationError.recognition }
        return ["text": text, "uncertainty": "unreviewed; Vision confidence \(candidate.confidence)"]
    }
    return (values, request.revision)
}

do {
    // Read one bounded chunk more than the limit; never consume unbounded stdin.
    var input = Data()
    while input.count <= inputLimit {
        guard let chunk = try FileHandle.standardInput.read(upToCount: min(65536, inputLimit + 1 - input.count)), !chunk.isEmpty else { break }
        input.append(chunk)
    }
    guard input.count <= inputLimit,
          let request = try JSONSerialization.jsonObject(with: input) as? [String: Any],
          Set(request.keys) == Set(["schema", "mediaType", "originalBase64", "locations"]),
          request["schema"] as? String == "textus.located-preparation-worker-input/1",
          let media = request["mediaType"] as? String,
          let encoded = request["originalBase64"] as? String,
          let original = Data(base64Encoded: encoded), !original.isEmpty, original.count <= maximumOriginal,
          let locations = request["locations"] as? [[String: Any]], !locations.isEmpty, locations.count <= 128
    else { throw PreparationError.invalidInput }
    let document: CGPDFDocument?
    let raster: CGImage?
    let count: Int
    if media == "application/pdf" {
        guard let provider = CGDataProvider(data: original as CFData), let pdf = CGPDFDocument(provider),
              !pdf.isEncrypted, pdf.numberOfPages > 0 else { throw PreparationError.invalidInput }
        document = pdf; raster = nil; count = pdf.numberOfPages
    } else {
        guard ["image/png", "image/jpeg", "image/webp", "image/tiff"].contains(media),
              let source = CGImageSourceCreateWithData(original as CFData, nil), CGImageSourceGetCount(source) == 1,
              let sourceType = CGImageSourceGetType(source),
              UTType(sourceType as String)?.preferredMIMEType == media,
              let image = CGImageSourceCreateThumbnailAtIndex(source, 0, [
                kCGImageSourceCreateThumbnailFromImageAlways: true,
                kCGImageSourceCreateThumbnailWithTransform: true,
                kCGImageSourceThumbnailMaxPixelSize: maximumSide] as CFDictionary)
        else { throw PreparationError.invalidInput }
        document = nil; raster = image; count = 1
    }
    // Validate every physical page before any OCR; preserve caller order and duplicates.
    guard locations.allSatisfy({ location in
        guard let page = location["page"] as? Int else { return false }
        return page >= 1 && page <= count
    }) else { throw PreparationError.invalidPage }
    var units: [[String: Any]] = []
    var revision: Int?
    var retainedBytes = 0
    for location in locations {
        let unit: [String: Any] = try autoreleasepool {
            guard let page = location["page"] as? Int else { throw PreparationError.invalidPage }
            let region = location["region"] as? [String: Any]
            let rotation = region?["rotation"] as? Int ?? 0
            guard [0, 90, 180, 270].contains(rotation) else { throw PreparationError.invalidInput }
            let full: CGImage
            if let document = document {
                guard let selected = document.page(at: page) else { throw PreparationError.invalidPage }
                full = try render(selected, rotation)
            } else if let raster = raster { full = try rotated(raster, rotation) }
            else { throw PreparationError.rendering }
            let image = try clipped(full, region)
            let (ocr, observedRevision) = try readings(image)
            revision = observedRevision
            let bytes = try png(image)
            let encoded = bytes.base64EncodedString()
            retainedBytes += encoded.utf8.count + (try JSONSerialization.data(withJSONObject: ocr)).count
            guard retainedBytes <= outputLimit - 65536 else { throw PreparationError.outputLimit }
            return ["location": location, "pngBase64": encoded, "ocrReadings": ocr]
        }
        units.append(unit)
    }
    guard let revision = revision else { throw PreparationError.recognition }
    let result: [String: Any] = ["schema": "textus.located-preparation-worker-output/1", "pageCount": count,
        "engine": "Apple CoreGraphics/ImageIO + Vision revision \(revision)",
        "profile": "local-accurate-no-language-correction; max-side=2048; PDF-scale<=2; top-left-crop; unreviewed",
        "units": units]
    let output = try JSONSerialization.data(withJSONObject: result, options: [.sortedKeys])
    guard output.count <= outputLimit else { throw PreparationError.outputLimit }
    try FileHandle.standardOutput.write(contentsOf: output)
} catch {
    // No source bytes, paths or OCR readings are copied into error diagnostics.
    FileHandle.standardError.write(Data("Located preparation could not produce bounded evidence.\n".utf8))
    exit(2)
}
