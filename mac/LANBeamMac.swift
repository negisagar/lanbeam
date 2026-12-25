import AppKit
import Darwin
import Foundation

// MARK: - Protocol Helpers

private let magic = "LANBEAM1"
private let udpPort: UInt16 = 48721
private let mdnsType = "_lanbeam._tcp."

private func inferVideoMime(_ name: String) -> String {
    let lower = name.lowercased()
    if lower.hasSuffix(".mkv") { return "video/x-matroska" }
    if lower.hasSuffix(".webm") { return "video/webm" }
    if lower.hasSuffix(".mov") { return "video/quicktime" }
    if lower.hasSuffix(".avi") { return "video/x-msvideo" }
    if lower.hasSuffix(".ts") || lower.hasSuffix(".m2ts") { return "video/mp2t" }
    if lower.hasSuffix(".m4v") { return "video/x-m4v" }
    return "video/mp4"
}

private func formatBytes(_ bytes: Int64) -> String {
    if bytes < 1024 * 1024 { return String(format: "%.0f KB", Double(bytes) / 1024.0) }
    if bytes < 1024 * 1024 * 1024 { return String(format: "%.1f MB", Double(bytes) / (1024.0 * 1024.0)) }
    return String(format: "%.2f GB", Double(bytes) / (1024.0 * 1024.0 * 1024.0))
}

private func urlEncodePathComponent(_ s: String) -> String {
    var allowed = CharacterSet.urlPathAllowed
    allowed.remove(charactersIn: "/")
    return s.addingPercentEncoding(withAllowedCharacters: allowed) ?? s
}

private func randomToken() -> String {
    var bytes = [UInt8](repeating: 0, count: 12)
    for i in 0..<bytes.count { bytes[i] = UInt8.random(in: 0...255) }
    return bytes.map { String(format: "%02x", $0) }.joined()
}

struct NetworkEndpoints {
    let localIp: String
    let broadcasts: [String]
}

private func detectNetworkEndpoints() -> NetworkEndpoints? {
    var ifaddr: UnsafeMutablePointer<ifaddrs>?
    guard getifaddrs(&ifaddr) == 0, let first = ifaddr else { return nil }
    defer { freeifaddrs(first) }

    var preferredIp: String?
    var fallbackIp: String?
    var broadcasts = Set<String>()

    var ptr: UnsafeMutablePointer<ifaddrs>? = first
    while let cur = ptr {
        let iface = cur.pointee
        let flags = Int32(iface.ifa_flags)
        let up = (flags & IFF_UP) != 0
        let loop = (flags & IFF_LOOPBACK) != 0
        if up && !loop, let addr = iface.ifa_addr, addr.pointee.sa_family == UInt8(AF_INET) {
            var host = [CChar](repeating: 0, count: Int(NI_MAXHOST))
            if getnameinfo(addr, socklen_t(addr.pointee.sa_len), &host, socklen_t(host.count), nil, 0, NI_NUMERICHOST) == 0 {
                let ip = String(cString: host)
                let name = String(cString: iface.ifa_name)
                if !name.hasPrefix("utun") && !name.hasPrefix("awdl") && !name.hasPrefix("llw") {
                    if name == "en0" || name == "en1" {
                        if preferredIp == nil { preferredIp = ip }
                    } else if !ip.hasPrefix("169.254.") && fallbackIp == nil {
                        fallbackIp = ip
                    }
                    if (flags & IFF_BROADCAST) != 0, let dst = iface.ifa_dstaddr, dst.pointee.sa_family == UInt8(AF_INET) {
                        var bhost = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                        if getnameinfo(dst, socklen_t(dst.pointee.sa_len), &bhost, socklen_t(bhost.count), nil, 0, NI_NUMERICHOST) == 0 {
                            broadcasts.insert(String(cString: bhost))
                        }
                    }
                }
            }
        }
        ptr = iface.ifa_next
    }

    guard let ip = preferredIp ?? fallbackIp else { return nil }
    broadcasts.insert("255.255.255.255")
    return NetworkEndpoints(localIp: ip, broadcasts: Array(broadcasts))
}

// MARK: - Single-File HTTP Range Server

final class SingleFileHttpServer {
    struct Target {
        let url: URL
        let name: String
        let mime: String
        let size: Int64
    }

    private let video: Target
    private let subtitle: Target?
    let token: String = randomToken()
    private let queue = DispatchQueue(label: "lanbeam.http", attributes: .concurrent)
    private var listenFd: Int32 = -1
    private var running = false
    private(set) var boundPort: UInt16 = 0
    private let lock = NSLock()
    private var activeCount = 0
    var onClientsChanged: ((Int) -> Void)?

    init(video: Target, subtitle: Target?) {
        self.video = video
        self.subtitle = subtitle
    }

    func start() -> UInt16? {
        let fd = Darwin.socket(AF_INET, SOCK_STREAM, 0)
        guard fd >= 0 else { return nil }

        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: INADDR_ANY)

        let bindOk = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bindOk == 0, Darwin.listen(fd, 16) == 0 else {
            Darwin.close(fd)
            return nil
        }

        var bound = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        _ = withUnsafeMutablePointer(to: &bound) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getsockname(fd, $0, &len)
            }
        }
        boundPort = UInt16(bigEndian: bound.sin_port)
        listenFd = fd
        running = true

        DispatchQueue.global(qos: .userInitiated).async { [weak self] in
            self?.acceptLoop()
        }
        return boundPort
    }

    func stop() {
        running = false
        if listenFd >= 0 {
            Darwin.shutdown(listenFd, SHUT_RDWR)
            Darwin.close(listenFd)
            listenFd = -1
        }
    }

    private func acceptLoop() {
        while running && listenFd >= 0 {
            var caddr = sockaddr_in()
            var clen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let clientFd = withUnsafeMutablePointer(to: &caddr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                    Darwin.accept(listenFd, $0, &clen)
                }
            }
            if clientFd < 0 { break }
            var noSigPipe: Int32 = 1
            setsockopt(clientFd, SOL_SOCKET, SO_NOSIGPIPE, &noSigPipe, socklen_t(MemoryLayout<Int32>.size))
            queue.async { [weak self] in
                self?.handleClient(clientFd)
            }
        }
    }

    private func bumpClients(_ delta: Int) {
        lock.lock()
        activeCount = max(0, activeCount + delta)
        let snapshot = activeCount
        lock.unlock()
        DispatchQueue.main.async { [weak self] in
            self?.onClientsChanged?(snapshot)
        }
    }

    private func handleClient(_ fd: Int32) {
        bumpClients(1)
        defer {
            Darwin.close(fd)
            bumpClients(-1)
        }

        var rawReq = Data()
        var buf = [UInt8](repeating: 0, count: 4096)
        while rawReq.count < 32768 {
            let n = Darwin.recv(fd, &buf, buf.count, 0)
            if n <= 0 { break }
            rawReq.append(contentsOf: buf[0..<n])
            if rawReq.range(of: Data("\r\n\r\n".utf8)) != nil { break }
        }
        guard let reqStr = String(data: rawReq, encoding: .utf8) else { return }
        let lines = reqStr.components(separatedBy: "\r\n")
        guard let first = lines.first else { return }
        let parts = first.split(separator: " ")
        guard parts.count >= 2 else {
            writeAll(fd, Data("HTTP/1.1 400 Bad Request\r\nConnection: close\r\n\r\n".utf8))
            return
        }
        let method = parts[0].uppercased()
        var path = String(parts[1])
        if let q = path.firstIndex(of: "?") { path = String(path[..<q]) }

        guard method == "GET" || method == "HEAD" else {
            writeAll(fd, Data("HTTP/1.1 405 Method Not Allowed\r\nConnection: close\r\n\r\n".utf8))
            return
        }

        var rangeHeader: String?
        for line in lines.dropFirst() where line.lowercased().hasPrefix("range:") {
            rangeHeader = line.dropFirst(6).trimmingCharacters(in: .whitespaces)
        }

        let target: Target?
        let vPrefix = "/v/\(token)"
        let sPrefix = "/s/\(token)"
        if path == vPrefix || path.hasPrefix(vPrefix + "/") {
            target = video
        } else if let sub = subtitle, path == sPrefix || path.hasPrefix(sPrefix + "/") {
            target = sub
        } else if path.hasPrefix("/v/") || path.hasPrefix("/s/") {
            writeAll(fd, Data("HTTP/1.1 403 Forbidden\r\nConnection: close\r\n\r\nForbidden".utf8))
            return
        } else {
            writeAll(fd, Data("HTTP/1.1 404 Not Found\r\nConnection: close\r\n\r\nNot Found".utf8))
            return
        }

        guard let target else { return }
        serveTarget(fd, target: target, headOnly: method == "HEAD", rangeHeader: rangeHeader)
    }

    private func serveTarget(_ fd: Int32, target: Target, headOnly: Bool, rangeHeader: String?) {
        let total = target.size
        var start: Int64 = 0
        var end: Int64 = max(0, total - 1)
        var partial = false

        if let rh = rangeHeader, total > 0 {
            guard let parsed = parseRange(rh, total: total) else {
                writeAll(fd, Data("HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */\(total)\r\nConnection: close\r\n\r\n".utf8))
                return
            }
            start = parsed.0
            end = parsed.1
            partial = true
        }

        let length = total == 0 ? 0 : (end - start + 1)
        var hdr = partial ? "HTTP/1.1 206 Partial Content\r\n" : "HTTP/1.1 200 OK\r\n"
        hdr += "Content-Type: \(target.mime)\r\n"
        hdr += "Accept-Ranges: bytes\r\n"
        hdr += "Content-Length: \(length)\r\n"
        if partial {
            hdr += "Content-Range: bytes \(start)-\(end)/\(total)\r\n"
        }
        hdr += "Cache-Control: no-store\r\n"
        hdr += "Connection: close\r\n\r\n"
        guard writeAll(fd, Data(hdr.utf8)) else { return }
        if headOnly || length == 0 { return }

        guard let fh = try? FileHandle(forReadingFrom: target.url) else { return }
        defer { try? fh.close() }
        do {
            try fh.seek(toOffset: UInt64(start))
            var remaining = length
            while remaining > 0 && running {
                let toRead = Int(min(65536, remaining))
                guard let chunk = try fh.read(upToCount: toRead), !chunk.isEmpty else { break }
                if !writeAll(fd, chunk) { break }
                remaining -= Int64(chunk.count)
            }
        } catch {
            return
        }
    }

    private func parseRange(_ header: String, total: Int64) -> (Int64, Int64)? {
        let lower = header.trimmingCharacters(in: .whitespaces).lowercased()
        guard lower.hasPrefix("bytes=") else { return nil }
        var spec = String(lower.dropFirst(6)).trimmingCharacters(in: .whitespaces)
        if let comma = spec.firstIndex(of: ",") { spec = String(spec[..<comma]).trimmingCharacters(in: .whitespaces) }
        guard let dash = spec.firstIndex(of: "-") else { return nil }
        let a = String(spec[..<dash]).trimmingCharacters(in: .whitespaces)
        let b = String(spec[spec.index(after: dash)...]).trimmingCharacters(in: .whitespaces)

        if a.isEmpty {
            guard let suffix = Int64(b), suffix > 0 else { return nil }
            let start = max(0, total - suffix)
            return (start, total - 1)
        }
        guard let start = Int64(a), start >= 0, start < total else { return nil }
        let end = b.isEmpty ? (total - 1) : min(total - 1, Int64(b) ?? -1)
        guard end >= start else { return nil }
        return (start, end)
    }

    @discardableResult
    private func writeAll(_ fd: Int32, _ data: Data) -> Bool {
        return data.withUnsafeBytes { rawBuf in
            guard let base = rawBuf.baseAddress else { return true }
            var sent = 0
            while sent < data.count {
                let n = Darwin.send(fd, base.advanced(by: sent), data.count - sent, 0)
                if n <= 0 { return false }
                sent += n
            }
            return true
        }
    }
}

// MARK: - Discovery Broadcaster (UDP + NetService mDNS)

final class MacBroadcaster: NSObject, NetServiceDelegate {
    private let id: String
    private let deviceName: String
    private let video: SingleFileHttpServer.Target
    private let subtitle: SingleFileHttpServer.Target?
    private let ip: String
    private let broadcasts: [String]
    private let port: UInt16
    private let token: String

    private var timer: DispatchSourceTimer?
    private var probeFd: Int32 = -1
    private var netService: NetService?
    private var active = false

    init(id: String, deviceName: String, video: SingleFileHttpServer.Target, subtitle: SingleFileHttpServer.Target?,
         endpoints: NetworkEndpoints, port: UInt16, token: String) {
        self.id = id
        self.deviceName = deviceName
        self.video = video
        self.subtitle = subtitle
        self.ip = endpoints.localIp
        self.broadcasts = endpoints.broadcasts
        self.port = port
        self.token = token
    }

    func start() {
        active = true
        let t = DispatchSource.makeTimerSource(queue: DispatchQueue.global(qos: .utility))
        t.schedule(deadline: .now(), repeating: 1.5)
        t.setEventHandler { [weak self] in
            self?.sendAnnounce()
        }
        t.resume()
        timer = t

        DispatchQueue.global(qos: .utility).async { [weak self] in
            self?.probeLoop()
        }

        let shortId = String(id.prefix(6))
        let svc = NetService(domain: "local.", type: mdnsType, name: "LANBeam-\(shortId)", port: Int32(port))
        var txt: [String: Data] = [
            "id": Data(id.utf8),
            "device": Data(deviceName.utf8),
            "platform": Data("mac".utf8),
            "name": Data(video.name.utf8),
            "size": Data("\(video.size)".utf8),
            "mime": Data(video.mime.utf8),
            "token": Data(token.utf8)
        ]
        if let sub = subtitle {
            txt["subName"] = Data(sub.name.utf8)
        }
        svc.setTXTRecord(NetService.data(fromTXTRecord: txt))
        svc.delegate = self
        svc.publish()
        netService = svc
    }

    func stop() {
        active = false
        timer?.cancel()
        timer = nil
        if probeFd >= 0 {
            Darwin.close(probeFd)
            probeFd = -1
        }
        netService?.stop()
        netService = nil

        if let bye = makePayload(type: "bye") {
            sendBroadcast(bye)
            sendBroadcast(bye)
        }
    }

    private func makePayload(type: String) -> Data? {
        let videoUrl = "http://\(ip):\(port)/v/\(token)/\(urlEncodePathComponent(video.name))"
        let subUrl = subtitle.map { "http://\(ip):\(port)/s/\(token)/\(urlEncodePathComponent($0.name))" } ?? ""
        let dict: [String: Any] = [
            "magic": magic,
            "type": type,
            "id": id,
            "device": deviceName,
            "platform": "mac",
            "name": video.name,
            "size": video.size,
            "mime": video.mime,
            "ip": ip,
            "port": Int(port),
            "token": token,
            "url": videoUrl,
            "subName": subtitle?.name ?? "",
            "subUrl": subUrl
        ]
        return try? JSONSerialization.data(withJSONObject: dict)
    }

    private func sendAnnounce() {
        guard active, let payload = makePayload(type: "announce") else { return }
        sendBroadcast(payload)
    }

    private func sendBroadcast(_ data: Data) {
        let fd = Darwin.socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return }
        defer { Darwin.close(fd) }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_BROADCAST, &yes, socklen_t(MemoryLayout<Int32>.size))
        for bcast in broadcasts {
            sendUdp(fd: fd, data: data, ip: bcast, port: udpPort)
        }
    }

    private func sendUdp(fd: Int32, data: Data, ip: String, port: UInt16) {
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = port.bigEndian
        inet_pton(AF_INET, ip, &addr.sin_addr)
        data.withUnsafeBytes { raw in
            guard let ptr = raw.baseAddress else { return }
            withUnsafePointer(to: &addr) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { saddr in
                    _ = Darwin.sendto(fd, ptr, data.count, 0, saddr, socklen_t(MemoryLayout<sockaddr_in>.size))
                }
            }
        }
    }

    private func probeLoop() {
        let fd = Darwin.socket(AF_INET, SOCK_DGRAM, 0)
        guard fd >= 0 else { return }
        var yes: Int32 = 1
        setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &yes, socklen_t(MemoryLayout<Int32>.size))
        setsockopt(fd, SOL_SOCKET, SO_REUSEPORT, &yes, socklen_t(MemoryLayout<Int32>.size))

        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = udpPort.bigEndian
        addr.sin_addr = in_addr(s_addr: INADDR_ANY)

        let ok = withUnsafePointer(to: &addr) {
            $0.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                Darwin.bind(fd, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard ok == 0 else {
            Darwin.close(fd)
            return
        }
        probeFd = fd

        var buf = [UInt8](repeating: 0, count: 512)
        while active {
            var src = sockaddr_in()
            var srclen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let n = withUnsafeMutablePointer(to: &src) {
                $0.withMemoryRebound(to: sockaddr.self, capacity: 1) { saddr in
                    Darwin.recvfrom(fd, &buf, buf.count, 0, saddr, &srclen)
                }
            }
            if n <= 0 { break }
            let d = Data(buf[0..<n])
            if let obj = try? JSONSerialization.jsonObject(with: d) as? [String: Any],
               obj["magic"] as? String == magic,
               obj["type"] as? String == "probe",
               let payload = makePayload(type: "announce") {
                var hostBuf = [CChar](repeating: 0, count: Int(NI_MAXHOST))
                inet_ntop(AF_INET, &src.sin_addr, &hostBuf, socklen_t(hostBuf.count))
                let senderIp = String(cString: hostBuf)
                sendUdp(fd: fd, data: payload, ip: senderIp, port: udpPort)
            }
        }
    }
}

// MARK: - Menu-Bar Controller

final class AppDelegate: NSObject, NSApplicationDelegate {
    private var statusItem: NSStatusItem!
    private var statusMenuLine: NSMenuItem!
    private var subMenuLine: NSMenuItem!
    private var stopMenuItem: NSMenuItem!
    private var clearSubMenuItem: NSMenuItem!

    private var selectedVideo: SingleFileHttpServer.Target?
    private var selectedSub: SingleFileHttpServer.Target?
    private var server: SingleFileHttpServer?
    private var broadcaster: MacBroadcaster?
    private var sleepAssertion: NSObjectProtocol?
    private var activeClients = 0

    func applicationDidFinishLaunching(_ notification: Notification) {
        statusItem = NSStatusBar.system.statusItem(withLength: NSStatusItem.variableLength)
        if let btn = statusItem.button {
            btn.image = makeStatusIcon()
            btn.image?.isTemplate = true
            btn.toolTip = "LANBeam — Stream a video to OnePlus TV"
        }

        let menu = NSMenu()
        statusMenuLine = NSMenuItem(title: "Idle · No video shared", action: nil, keyEquivalent: "")
        statusMenuLine.isEnabled = false
        menu.addItem(statusMenuLine)

        subMenuLine = NSMenuItem(title: "Subtitle: None", action: nil, keyEquivalent: "")
        subMenuLine.isEnabled = false
        menu.addItem(subMenuLine)

        menu.addItem(.separator())
        menu.addItem(makeItem("Share Video File...", #selector(pickVideo), "o"))
        menu.addItem(makeItem("Attach .srt Subtitle...", #selector(pickSubtitle), "s"))
        clearSubMenuItem = makeItem("Remove Subtitle", #selector(clearSubtitle), "")
        clearSubMenuItem.isHidden = true
        menu.addItem(clearSubMenuItem)

        stopMenuItem = makeItem("Stop Sharing", #selector(stopSharing), "x")
        stopMenuItem.isHidden = true
        menu.addItem(stopMenuItem)

        menu.addItem(.separator())
        menu.addItem(makeItem("Quit LANBeam", #selector(quitApp), "q"))
        statusItem.menu = menu

        parseLaunchArguments()
    }

    private func makeItem(_ title: String, _ action: Selector, _ key: String) -> NSMenuItem {
        let item = NSMenuItem(title: title, action: action, keyEquivalent: key)
        item.target = self
        return item
    }

    func applicationWillTerminate(_ notification: Notification) {
        stopSharing()
    }

    func application(_ sender: NSApplication, openFiles filenames: [String]) {
        handleDroppedPaths(filenames)
        sender.reply(toOpenOrPrint: .success)
    }

    private func parseLaunchArguments() {
        let args = CommandLine.arguments
        var vidPath: String?
        var subPath: String?
        var i = 1
        while i < args.count {
            if args[i] == "--share" && i + 1 < args.count {
                vidPath = args[i + 1]
                i += 2
            } else if args[i] == "--sub" && i + 1 < args.count {
                subPath = args[i + 1]
                i += 2
            } else {
                i += 1
            }
        }
        if let v = vidPath {
            var paths = [v]
            if let s = subPath { paths.append(s) }
            handleDroppedPaths(paths)
        }
    }

    private func handleDroppedPaths(_ paths: [String]) {
        for path in paths {
            let url = URL(fileURLWithPath: path)
            let ext = url.pathExtension.lowercased()
            if ext == "srt" || ext == "vtt" {
                selectedSub = targetFor(url: url, mimeOverride: "application/x-subrip")
            } else {
                selectedVideo = targetFor(url: url, mimeOverride: nil)
            }
        }
        if selectedVideo != nil {
            startSharing()
        } else {
            refreshMenu()
        }
    }

    @objc private func pickVideo() {
        NSApp.activate(ignoringOtherApps: true)
        let panel = NSOpenPanel()
        panel.title = "Choose a video to stream to TV"
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        if panel.runModal() == .OK, let url = panel.url {
            selectedVideo = targetFor(url: url, mimeOverride: nil)
            startSharing()
        }
    }

    @objc private func pickSubtitle() {
        NSApp.activate(ignoringOtherApps: true)
        let panel = NSOpenPanel()
        panel.title = "Choose an .srt subtitle"
        panel.canChooseFiles = true
        panel.canChooseDirectories = false
        panel.allowsMultipleSelection = false
        if panel.runModal() == .OK, let url = panel.url {
            selectedSub = targetFor(url: url, mimeOverride: "application/x-subrip")
            if selectedVideo != nil {
                startSharing()
            } else {
                refreshMenu()
            }
        }
    }

    @objc private func clearSubtitle() {
        selectedSub = nil
        if selectedVideo != nil {
            startSharing()
        } else {
            refreshMenu()
        }
    }

    @objc private func stopSharing() {
        broadcaster?.stop()
        broadcaster = nil
        server?.stop()
        server = nil
        if let act = sleepAssertion {
            ProcessInfo.processInfo.endActivity(act)
            sleepAssertion = nil
        }
        activeClients = 0
        refreshMenu()
    }

    @objc private func quitApp() {
        stopSharing()
        NSApp.terminate(nil)
    }

    private func startSharing() {
        stopSharing()
        guard let video = selectedVideo else { return }
        guard let net = detectNetworkEndpoints() else {
            statusMenuLine.title = "Connect Mac to Wi-Fi first"
            return
        }
        let srv = SingleFileHttpServer(video: video, subtitle: selectedSub)
        guard let port = srv.start() else { return }
        srv.onClientsChanged = { [weak self] count in
            self?.activeClients = count
            self?.refreshMenu()
        }
        server = srv

        let hostName = Host.current().localizedName ?? "Mac"
        let bcast = MacBroadcaster(
            id: UUID().uuidString,
            deviceName: hostName,
            video: video,
            subtitle: selectedSub,
            endpoints: net,
            port: port,
            token: srv.token)
        bcast.start()
        broadcaster = bcast
        sleepAssertion = ProcessInfo.processInfo.beginActivity(
            options: [.userInitiated, .idleSystemSleepDisabled],
            reason: "LANBeam Wi-Fi media streaming")
        refreshMenu()
    }

    private func targetFor(url: URL, mimeOverride: String?) -> SingleFileHttpServer.Target? {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let sizeNum = attrs[.size] as? NSNumber else { return nil }
        let name = url.lastPathComponent
        return SingleFileHttpServer.Target(
            url: url,
            name: name,
            mime: mimeOverride ?? inferVideoMime(name),
            size: sizeNum.int64Value)
    }

    private func refreshMenu() {
        if server != nil, let video = selectedVideo {
            let conn = activeClients > 0 ? " · Streaming (\(activeClients))" : " · Ready on Wi-Fi"
            statusMenuLine.title = "Live: \(video.name) (\(formatBytes(video.size)))\(conn)"
            stopMenuItem.isHidden = false
            if let btn = statusItem.button {
                btn.title = activeClients > 0 ? " ▶" : " •"
            }
        } else {
            statusMenuLine.title = "Idle · No video shared"
            stopMenuItem.isHidden = true
            statusItem.button?.title = ""
        }
        if let sub = selectedSub {
            subMenuLine.title = "Subtitle: \(sub.name)"
            clearSubMenuItem.isHidden = false
        } else {
            subMenuLine.title = "Subtitle: None"
            clearSubMenuItem.isHidden = true
        }
    }

    private func makeStatusIcon() -> NSImage {
        let size = NSSize(width: 18, height: 18)
        let img = NSImage(size: size, flipped: false) { rect in
            NSColor.black.setStroke()
            NSColor.black.setFill()
            let arcLeft = NSBezierPath()
            arcLeft.lineWidth = 1.6
            arcLeft.lineCapStyle = .round
            arcLeft.appendArc(withCenter: NSPoint(x: 9, y: 9), radius: 6.8, startAngle: 145, endAngle: 215)
            arcLeft.stroke()

            let arcRight = NSBezierPath()
            arcRight.lineWidth = 1.6
            arcRight.lineCapStyle = .round
            arcRight.appendArc(withCenter: NSPoint(x: 9, y: 9), radius: 6.8, startAngle: 325, endAngle: 35)
            arcRight.stroke()

            let tri = NSBezierPath()
            tri.move(to: NSPoint(x: 6.8, y: 5.3))
            tri.line(to: NSPoint(x: 12.8, y: 9.0))
            tri.line(to: NSPoint(x: 6.8, y: 12.7))
            tri.close()
            tri.fill()
            return true
        }
        return img
    }
}

let app = NSApplication.shared
app.setActivationPolicy(.accessory)
let delegate = AppDelegate()
app.delegate = delegate
app.run()
