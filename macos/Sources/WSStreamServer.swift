//
//  WSStreamServer.swift — minimal RFC 6455 WebSocket broadcaster for live fMP4.
//
//  Sets TCP_NODELAY on every client socket, caches the initial ftyp+moov box
//  plus a JSON "hello" frame so newly connected TVs start on the next live
//  keyframe fragment in < 70 ms.
//

import Foundation
import CommonCrypto

final class WSStreamServer {

    private static let wsGUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

    private final class Client {
        let id: Int
        let fd: Int32
        let sendLock = NSLock()
        var readyForFrags = false
        var closed = false

        init(id: Int, fd: Int32) {
            self.id = id
            self.fd = fd
        }

        func sendFrame(opcode: UInt8, payload: Data) -> Bool {
            var frame = Data(capacity: payload.count + 10)
            frame.append(0x80 | (opcode & 0x0F))
            let n = payload.count
            if n < 126 {
                frame.append(UInt8(n))
            } else if n < 65536 {
                frame.append(126)
                frame.append(UInt8((n >> 8) & 0xFF))
                frame.append(UInt8(n & 0xFF))
            } else {
                frame.append(127)
                var u = UInt64(n).bigEndian
                withUnsafeBytes(of: &u) { frame.append(contentsOf: $0) }
            }
            frame.append(payload)

            sendLock.lock()
            defer { sendLock.unlock() }
            if closed { return false }
            let ok = WSStreamServer.writeAll(fd: fd, data: frame)
            if !ok { closed = true }
            return ok
        }

        func closeSocket() {
            sendLock.lock()
            let already = closed
            closed = true
            sendLock.unlock()
            if !already {
                shutdown(fd, SHUT_RDWR)
                close(fd)
            }
        }
    }

    private let port: UInt16
    private var listenFD: Int32 = -1
    private var running = false
    private let lock = NSLock()
    private var nextClientId = 1
    private var clients: [Client] = []
    private var initSegment: Data?
    private var helloJSON: String = ""
    private var pingJSON: String = ""

    var onClientCountChange: ((Int) -> Void)?
    var onLog: ((String) -> Void)?

    init(port: UInt16, helloJSON: String, pingJSON: String? = nil) {
        self.port = port
        self.helloJSON = helloJSON
        self.pingJSON = pingJSON ?? "{\"ok\":true,\"name\":\"Mac 電腦\"}"
    }

    func start() throws {
        signal(SIGPIPE, SIG_IGN)
        listenFD = socket(AF_INET, SOCK_STREAM, 0)
        guard listenFD >= 0 else { throw DLNAError.network("無法建立 WebSocket socket。") }

        var yes: Int32 = 1
        setsockopt(listenFD, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        addr.sin_addr.s_addr = INADDR_ANY

        let bound = withUnsafePointer(to: &addr) { p in
            p.withMemoryRebound(to: sockaddr.self, capacity: 1) { sa in
                bind(listenFD, sa, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0 else {
            close(listenFD)
            throw DLNAError.network("連接埠 \(port) 已被占用 — 請先關閉其他 MirrorCast 或測試伺服器。")
        }
        guard listen(listenFD, 8) == 0 else {
            close(listenFD)
            throw DLNAError.network("無法開啟 WebSocket 連接埠。")
        }

        running = true
        let acceptThread = Thread { [weak self] in self?.acceptLoop() }
        acceptThread.name = "MirrorCast.WS.Accept"
        acceptThread.start()
        MCLog.write("WSStreamServer listening on :\(port)")
    }

    func stop() {
        running = false
        if listenFD >= 0 { close(listenFD); listenFD = -1 }
        lock.lock()
        let current = clients
        clients.removeAll()
        lock.unlock()
        for c in current { c.closeSocket() }
    }

    func pushSegment(_ seg: Data, isInit: Bool) {
        var targets: [Client] = []
        var helloData: Data?
        lock.lock()
        if isInit {
            initSegment = seg
            helloData = Data(helloJSON.utf8)
            for c in clients where !c.readyForFrags {
                targets.append(c)
            }
        } else {
            for c in clients where c.readyForFrags {
                targets.append(c)
            }
        }
        lock.unlock()

        if targets.isEmpty { return }

        var dead: [Int] = []
        var becameReady: [Int] = []
        for c in targets {
            if isInit {
                if let hd = helloData, !hd.isEmpty, !c.sendFrame(opcode: 0x1, payload: hd) {
                    dead.append(c.id)
                    continue
                }
                if c.sendFrame(opcode: 0x2, payload: seg) {
                    becameReady.append(c.id)
                } else {
                    dead.append(c.id)
                }
            } else {
                if !c.sendFrame(opcode: 0x2, payload: seg) {
                    dead.append(c.id)
                }
            }
        }

        if !becameReady.isEmpty {
            lock.lock()
            for c in clients where becameReady.contains(c.id) {
                c.readyForFrags = true
            }
            lock.unlock()
        }
        for id in dead { removeClient(id: id) }
    }

    // MARK: - Accept / Handshake

    private func acceptLoop() {
        while running {
            let clientFD = accept(listenFD, nil, nil)
            if clientFD < 0 {
                if running { usleep(100_000) }
                continue
            }
            var one: Int32 = 1
            setsockopt(clientFD, IPPROTO_TCP, TCP_NODELAY, &one, socklen_t(MemoryLayout<Int32>.size))
            var timeout = timeval(tv_sec: 10, tv_usec: 0)
            setsockopt(clientFD, SOL_SOCKET, SO_SNDTIMEO, &timeout, socklen_t(MemoryLayout<timeval>.size))

            let t = Thread { [weak self] in self?.handleClient(clientFD) }
            t.name = "MirrorCast.WS.Client"
            t.start()
        }
    }

    private func handleClient(_ fd: Int32) {
        guard let req = readRequest(fd) else {
            close(fd)
            return
        }
        if req.hasPrefix("GET /mc-ping") || req.hasPrefix("OPTIONS /mc-ping") {
            let body = Data(pingJSON.utf8)
            let resp =
                "HTTP/1.1 200 OK\r\n" +
                "Content-Type: application/json; charset=utf-8\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Access-Control-Allow-Methods: GET, OPTIONS\r\n" +
                "Cache-Control: no-store\r\n" +
                "Content-Length: \(body.count)\r\n" +
                "Connection: close\r\n\r\n"
            _ = Self.writeAll(fd: fd, data: Data(resp.utf8))
            if req.hasPrefix("GET /mc-ping") {
                _ = Self.writeAll(fd: fd, data: body)
            }
            close(fd)
            return
        }
        guard req.range(of: "Upgrade: websocket", options: .caseInsensitive) != nil,
              let key = rxFirst(req, #"(?im)^Sec-WebSocket-Key:[ \t]*([^\r\n]+)"#)?.trimmingCharacters(in: .whitespacesAndNewlines),
              !key.isEmpty else {
            let bad = "HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            _ = Self.writeAll(fd: fd, data: Data(bad.utf8))
            close(fd)
            return
        }

        let acceptKey = Self.websocketAccept(for: key)
        let resp =
            "HTTP/1.1 101 Switching Protocols\r\n" +
            "Upgrade: websocket\r\n" +
            "Connection: Upgrade\r\n" +
            "Sec-WebSocket-Accept: \(acceptKey)\r\n\r\n"
        guard Self.writeAll(fd: fd, data: Data(resp.utf8)) else {
            close(fd)
            return
        }

        lock.lock()
        let cid = nextClientId
        nextClientId += 1
        let client = Client(id: cid, fd: fd)
        let cachedInit = initSegment
        let hello = helloJSON
        clients.append(client)
        let count = clients.count
        lock.unlock()

        MCLog.write("WS client #\(cid) connected (total=\(count))")
        onLog?("電視接收器已連線（#\(cid)）")
        DispatchQueue.main.async { [weak self] in self?.onClientCountChange?(count) }

        if let cachedInit {
            var ok = true
            if !hello.isEmpty {
                ok = client.sendFrame(opcode: 0x1, payload: Data(hello.utf8))
            }
            if ok {
                ok = client.sendFrame(opcode: 0x2, payload: cachedInit)
            }
            if ok {
                lock.lock()
                client.readyForFrags = true
                lock.unlock()
            } else {
                removeClient(id: cid)
                return
            }
        }

        readLoop(client)
        removeClient(id: cid)
    }

    private func removeClient(id: Int) {
        var removed: Client?
        var newCount = 0
        lock.lock()
        if let idx = clients.firstIndex(where: { $0.id == id }) {
            removed = clients.remove(at: idx)
        }
        newCount = clients.count
        lock.unlock()

        if let c = removed {
            c.closeSocket()
            MCLog.write("WS client #\(id) disconnected (remaining=\(newCount))")
            onLog?("電視接收器已斷線（#\(id)）")
            DispatchQueue.main.async { [weak self] in self?.onClientCountChange?(newCount) }
        }
    }

    private func readLoop(_ client: Client) {
        var hdr = [UInt8](repeating: 0, count: 2)
        while running && !client.closed {
            guard Self.readExact(fd: client.fd, into: &hdr, count: 2) else { break }
            let opcode = hdr[0] & 0x0F
            let masked = (hdr[1] & 0x80) != 0
            var length = UInt64(hdr[1] & 0x7F)
            if length == 126 {
                var ext = [UInt8](repeating: 0, count: 2)
                guard Self.readExact(fd: client.fd, into: &ext, count: 2) else { break }
                length = (UInt64(ext[0]) << 8) | UInt64(ext[1])
            } else if length == 127 {
                var ext = [UInt8](repeating: 0, count: 8)
                guard Self.readExact(fd: client.fd, into: &ext, count: 8) else { break }
                length = 0
                for b in ext { length = (length << 8) | UInt64(b) }
            }
            var mask = [UInt8](repeating: 0, count: 4)
            if masked {
                guard Self.readExact(fd: client.fd, into: &mask, count: 4) else { break }
            }
            guard length <= 1024 * 1024 else { break }
            var payload = [UInt8](repeating: 0, count: Int(length))
            if length > 0 {
                guard Self.readExact(fd: client.fd, into: &payload, count: Int(length)) else { break }
                if masked {
                    for i in 0..<payload.count { payload[i] ^= mask[i & 3] }
                }
            }
            if opcode == 0x8 { // close
                _ = client.sendFrame(opcode: 0x8, payload: Data())
                break
            } else if opcode == 0x9 { // ping -> pong
                _ = client.sendFrame(opcode: 0xA, payload: Data(payload))
            }
        }
    }

    // MARK: - Helpers

    private func readRequest(_ fd: Int32) -> String? {
        var buffer = [UInt8]()
        var chunk = [UInt8](repeating: 0, count: 2048)
        while buffer.count < 16 * 1024 {
            let n = read(fd, &chunk, chunk.count)
            if n <= 0 { return nil }
            buffer.append(contentsOf: chunk[0..<n])
            if let text = String(bytes: buffer, encoding: .utf8), text.contains("\r\n\r\n") {
                return text
            }
        }
        return String(bytes: buffer, encoding: .utf8)
    }

    private static func readExact(fd: Int32, into buf: inout [UInt8], count: Int) -> Bool {
        var got = 0
        return buf.withUnsafeMutableBytes { raw -> Bool in
            guard let base = raw.baseAddress else { return false }
            while got < count {
                let n = read(fd, base.advanced(by: got), count - got)
                if n <= 0 { return false }
                got += n
            }
            return true
        }
    }

    @discardableResult
    static func writeAll(fd: Int32, data: Data) -> Bool {
        var sent = 0
        return data.withUnsafeBytes { raw -> Bool in
            guard let base = raw.baseAddress else { return false }
            while sent < data.count {
                let n = write(fd, base.advanced(by: sent), data.count - sent)
                if n <= 0 { return false }
                sent += n
            }
            return true
        }
    }

    private static func websocketAccept(for key: String) -> String {
        let input = Data((key + wsGUID).utf8)
        var digest = [UInt8](repeating: 0, count: Int(CC_SHA1_DIGEST_LENGTH))
        input.withUnsafeBytes { raw in
            _ = CC_SHA1(raw.baseAddress, CC_LONG(input.count), &digest)
        }
        return Data(digest).base64EncodedString()
    }
}
