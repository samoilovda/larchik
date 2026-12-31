import PDFKit
import CoreGraphics

func document(_ name: String) -> PDFDocument {
    PDFDocument(url: URL(fileURLWithPath: name))!
}

func render(_ page: PDFPage) -> [UInt8] {
    let pdf = page.pageRef!
    let crop = pdf.getBoxRect(.cropBox)
    let sideways = page.rotation % 180 != 0
    let w = Int(sideways ? crop.height : crop.width)
    let h = Int(sideways ? crop.width : crop.height)
    var data = [UInt8](repeating: 255, count: w * h * 4)
    data.withUnsafeMutableBytes { bytes in
        let context = CGContext(data: bytes.baseAddress, width: w, height: h, bitsPerComponent: 8,
                                bytesPerRow: 4 * w, space: CGColorSpaceCreateDeviceRGB(),
                                bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue)!
        let bounds = CGRect(x: 0, y: 0, width: w, height: h)
        context.interpolationQuality = .none
        context.concatenate(pdf.getDrawingTransform(.cropBox, rect: bounds, rotate: 0, preserveAspectRatio: true))
        context.drawPDFPage(pdf)
    }
    return data
}

let args = CommandLine.arguments
let original = document(args[2])
let changed = document(args[3])
switch args[1] {
case "pages":
    let order = args.dropFirst(4).map { Int($0)! - 1 }
    precondition(changed.pageCount == order.count)
    for (i, j) in order.enumerated() {
        let a = original.page(at: j)!
        let b = changed.page(at: i)!
        precondition(a.string == b.string, "text differs on page \(i+1)")
        precondition(render(a) == render(b), "pixels differ on page \(i+1)")
    }
    print("PDFKit \(original.pageCount) -> \(changed.pageCount), text and pixels match")
case "links":
    let page = changed.page(at: 0)!
    precondition(page.string!.contains("кириллицы"))
    let links = page.annotations.filter { $0.type == "Link" }
    let targets = links.compactMap { ($0.action as? PDFActionGoTo)?.destination.page ?? $0.destination?.page }
    precondition(links.contains { $0.url != nil || $0.action is PDFActionURL })
    if changed.pageCount == 1 {
        precondition(links.count == 1)
    } else {
        precondition(targets.first == changed.page(at: changed.pageCount - 1))
    }
    let root = changed.outlineRoot!
    precondition(root.numberOfChildren == changed.pageCount)
    for i in 0..<changed.pageCount {
        precondition(root.child(at: i)?.destination?.page == changed.page(at: i))
    }
case "stamp":
    precondition(changed.pageCount == original.pageCount)
    for i in 0..<changed.pageCount {
        let a = original.page(at: i)!
        let b = changed.page(at: i)!
        let old = render(a)
        let pixels = render(b)
        if i == 4 { precondition(pixels == old); continue }
        let w = i % 2 == 0 ? 200 : 300
        let h = i % 2 == 0 ? 300 : 200
        for y in 0..<h {
            for x in 0..<w {
                let p = (y * w + x) * 4
                if x >= w / 10 && x < 4 * w / 10 && y >= h / 5 && y < 3 * h / 5 {
                    if y < 2 * h / 5 {
                        precondition(pixels[p] == 255 && pixels[p+1] == 0, "red \(i) \(x) \(y) \(pixels[p...p+3])")
                    } else {
                        precondition(pixels[p+2] == 255 && (125...130).contains(pixels[p]), "blue \(i) \(x) \(y) \(pixels[p...p+3])")
                    }
                } else {
                    precondition(pixels[p] == old[p] && pixels[p+1] == old[p+1] && pixels[p+2] == old[p+2])
                }
            }
        }
    }
default: fatalError()
}
