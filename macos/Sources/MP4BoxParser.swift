//
//  MP4BoxParser.swift — incremental ISO BMFF box accumulator for live fMP4.
//
//  Groups the initial ftyp + moov into a single init segment, then emits each
//  complete moof + mdat pair as a self-contained binary WebSocket frame so
//  strict MSE parsers (like 2015 Samsung Tizen 2.3) never see split boxes.
//

import Foundation

final class MP4BoxParser {
    private var buffer = Data()
    private var initBuffer = Data()
    private var fragBuffer = Data()
    private var initSent = false
    private let onSegment: (Data, Bool) -> Void

    init(onSegment: @escaping (Data, Bool) -> Void) {
        self.onSegment = onSegment
    }

    func feed(_ chunk: Data) {
        buffer.append(chunk)
        while true {
            guard buffer.count >= 8 else { break }
            let startIdx = buffer.startIndex
            let b0 = UInt32(buffer[startIdx])
            let b1 = UInt32(buffer[startIdx + 1])
            let b2 = UInt32(buffer[startIdx + 2])
            let b3 = UInt32(buffer[startIdx + 3])
            var boxSize = UInt64((b0 << 24) | (b1 << 16) | (b2 << 8) | b3)
            var headerLen = 8
            if boxSize == 1 {
                guard buffer.count >= 16 else { break }
                var ext: UInt64 = 0
                for i in 0..<8 {
                    ext = (ext << 8) | UInt64(buffer[startIdx + 8 + i])
                }
                boxSize = ext
                headerLen = 16
            }
            guard boxSize >= UInt64(headerLen), boxSize <= 64 * 1024 * 1024 else {
                MCLog.write("MP4BoxParser invalid boxSize=\(boxSize), resetting")
                buffer.removeAll()
                break
            }
            guard UInt64(buffer.count) >= boxSize else { break }
            let boxType = String(decoding: buffer[(startIdx + 4)..<(startIdx + 8)], as: UTF8.self)
            let boxEnd = startIdx + Int(boxSize)
            let boxData = Data(buffer[startIdx..<boxEnd])
            buffer.removeSubrange(startIdx..<boxEnd)
            handleBox(type: boxType, data: boxData)
        }
    }

    private func handleBox(type: String, data: Data) {
        if !initSent {
            initBuffer.append(data)
            if type == "moov" {
                let seg = initBuffer
                initBuffer.removeAll(keepingCapacity: false)
                initSent = true
                onSegment(seg, true)
            }
            return
        }
        if type == "moof" {
            fragBuffer = data
        } else if type == "mdat" && !fragBuffer.isEmpty {
            fragBuffer.append(data)
            let seg = fragBuffer
            fragBuffer.removeAll(keepingCapacity: true)
            onSegment(seg, false)
        } else {
            onSegment(data, false)
        }
    }
}
