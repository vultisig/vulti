import AppKit
let args = CommandLine.arguments; let out = args[1]; let files = Array(args[2...])
let w = 330, h = 717, cols = 7
let rows = (files.count + cols - 1) / cols
let img = NSImage(size: NSSize(width: w*cols, height: h*rows))
img.lockFocus()
NSColor.gray.setFill(); NSRect(x:0,y:0,width:w*cols,height:h*rows).fill()
for (i,f) in files.enumerated() { if let im = NSImage(contentsOfFile: f) {
  let c = i % cols, r = i / cols
  im.draw(in: NSRect(x: c*w+4, y: (rows-1-r)*h+4, width: w-8, height: h-8)) } }
img.unlockFocus()
let rep = NSBitmapImageRep(data: img.tiffRepresentation!)!
try! rep.representation(using: .jpeg, properties: [.compressionFactor: 0.7])!.write(to: URL(fileURLWithPath: out))
