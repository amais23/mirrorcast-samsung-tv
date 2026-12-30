/* Strict ES5 for 2015 Samsung Tizen 2.3 compatibility */
(function () {
    "use strict";

    var VIDEO_MIMES = [
        'video/mp4; codecs="avc1.4D4029"',
        'video/mp4; codecs="avc1.4D401F"',
        'video/mp4; codecs="avc1.42E01F"'
    ];
    var AUDIO_MIME = 'audio/mp4; codecs="mp4a.40.2"';

    var SOURCES = [
        { id: "mac", label: "Mac 電腦", defaultHost: "192.168.0.244:8790", key: "mcast_v2_host_mac" },
        { id: "s24", label: "Galaxy S24 手機", defaultHost: "192.168.0.168:8790", key: "mcast_v2_host_s24" }
    ];
    var KEY_SOURCE_IDX = "mcast_v2_source_idx";
    var KEY_LAST_HOST = "mcast_v2_last_host";
    var DEFAULT_PORT = "8790";

    var scanOverlayEl = document.getElementById("scan-overlay");
    var scanStatusEl = document.getElementById("scan-status");
    var scanDetailEl = document.getElementById("scan-detail");
    var scanKnownEl = document.getElementById("scan-known");
    var menuEl = document.getElementById("menu");
    var hudEl = document.getElementById("hud");
    var hudModeEl = document.getElementById("hud-mode");
    var hudStateEl = document.getElementById("hud-state");
    var hudTimeEl = document.getElementById("hud-time");
    var sourceValueEl = document.getElementById("source-value");
    var hostInput = document.getElementById("host-input");
    var btnPlayEl = document.getElementById("btn-play");
    var logBoxEl = document.getElementById("log-box");
    var mseVideo = document.getElementById("mse-video");
    var rows = [
        document.getElementById("row-auto"),
        document.getElementById("row-0"),
        document.getElementById("row-1"),
        document.getElementById("row-2")
    ];

    var focusIndex = 0;
    var sourceIndex = 0;
    var uiScreen = "scan";
    var autoMode = true;
    var activeHost = "";
    var activeLabel = "";
    var autoRetryCount = 0;
    var scanGen = 0;
    var scanTimer = null;
    var activeXhrs = [];
    var wantPlaying = false;
    var hudVisible = true;
    var hudAutoHidden = false;
    var hudHideTimer = null;
    var statusTimer = null;
    var reconnectTimer = null;
    var editingHost = false;
    var logs = [];

    var activeWs = null;
    var activeMse = null;
    var activeObjUrl = null;
    var videoTrack = null;
    var audioTrack = null;
    var videoTid = null;
    var audioTid = null;
    var initDone = false;
    var pendingHello = null;
    var segCount = 0;
    var sessionGen = 0;
    var mutedFallback = false;
    var baseTfdt = {};
    var rateSupported = true;
    var deviceNoRate = false;
    var lastHighLagSyncAt = 0;
    var rateBoostActive = false;
    var rateBoostStartTime = 0;
    var rateBoostStartBuf = 0;
    var highLagTicks = 0;
    var stallTicks = 0;
    var lastPlayTime = 0;
    var lastSegForStall = 0;
    var fastReconnectTimer = null;

    /* Pure-ES5 ISO BMFF splitter so Tizen 2.3 plays H.264 and AAC in separate SourceBuffers */
    function concatUint8(parts) {
        var total = 0;
        var i;
        for (i = 0; i < parts.length; i++) {
            total += parts[i].byteLength;
        }
        var out = new Uint8Array(total);
        var off = 0;
        for (i = 0; i < parts.length; i++) {
            out.set(parts[i], off);
            off += parts[i].byteLength;
        }
        return out;
    }

    function makeMp4Box(typeCode, parts) {
        var bodyLen = 0;
        var i;
        for (i = 0; i < parts.length; i++) {
            bodyLen += parts[i].byteLength;
        }
        var out = new Uint8Array(8 + bodyLen);
        var dv = new DataView(out.buffer);
        dv.setUint32(0, 8 + bodyLen, false);
        dv.setUint32(4, typeCode, false);
        var off = 8;
        for (i = 0; i < parts.length; i++) {
            out.set(parts[i], off);
            off += parts[i].byteLength;
        }
        return out;
    }

    function splitInitSegment(arrayBuffer) {
        var src = new Uint8Array(arrayBuffer);
        var dv = new DataView(arrayBuffer);
        var ftyp = null;
        var mvhd = null;
        var udta = null;
        var traks = [];
        var trexs = [];
        var p = 0;
        var total = arrayBuffer.byteLength;

        while (p + 8 <= total) {
            var bsz = dv.getUint32(p, false);
            var btp = dv.getUint32(p + 4, false);
            if (bsz < 8 || p + bsz > total) {
                break;
            }
            if (btp === 0x66747970) { /* ftyp */
                ftyp = src.subarray(p, p + bsz);
            } else if (btp === 0x6D6F6F76) { /* moov */
                var q = p + 8;
                var moovEnd = p + bsz;
                while (q + 8 <= moovEnd) {
                    var csz = dv.getUint32(q, false);
                    var ctp = dv.getUint32(q + 4, false);
                    if (csz < 8 || q + csz > moovEnd) {
                        break;
                    }
                    if (ctp === 0x6D766864) { /* mvhd */
                        mvhd = src.subarray(q, q + csz);
                    } else if (ctp === 0x75647461) { /* udta */
                        udta = src.subarray(q, q + csz);
                    } else if (ctp === 0x7472616B) { /* trak */
                        var tq = q + 8;
                        var tEnd = q + csz;
                        var tid = null;
                        var hdlrType = 0;
                        while (tq + 8 <= tEnd) {
                            var tsz = dv.getUint32(tq, false);
                            var ttp = dv.getUint32(tq + 4, false);
                            if (tsz < 8 || tq + tsz > tEnd) {
                                break;
                            }
                            if (ttp === 0x746B6864 && tsz >= 24) { /* tkhd */
                                var tver = dv.getUint8(tq + 8);
                                tid = tver === 0 ? dv.getUint32(tq + 20, false) : dv.getUint32(tq + 28, false);
                            } else if (ttp === 0x6D646961) { /* mdia */
                                var mq = tq + 8;
                                var mEnd = tq + tsz;
                                while (mq + 8 <= mEnd) {
                                    var msz = dv.getUint32(mq, false);
                                    var mtp = dv.getUint32(mq + 4, false);
                                    if (msz < 8 || mq + msz > mEnd) {
                                        break;
                                    }
                                    if (mtp === 0x68646C72 && msz >= 20) { /* hdlr */
                                        hdlrType = dv.getUint32(mq + 16, false);
                                    }
                                    mq += msz;
                                }
                            }
                            tq += tsz;
                        }
                        if (tid !== null) {
                            traks.push({ tid: tid, hdlr: hdlrType, bytes: src.subarray(q, q + csz) });
                        }
                    } else if (ctp === 0x6D766578) { /* mvex */
                        var xq = q + 8;
                        var xEnd = q + csz;
                        while (xq + 8 <= xEnd) {
                            var xsz = dv.getUint32(xq, false);
                            var xtp = dv.getUint32(xq + 4, false);
                            if (xsz < 8 || xq + xsz > xEnd) {
                                break;
                            }
                            if (xtp === 0x74726578 && xsz >= 16) { /* trex */
                                trexs.push({ tid: dv.getUint32(xq + 12, false), bytes: src.subarray(xq, xq + xsz) });
                            }
                            xq += xsz;
                        }
                    }
                    q += csz;
                }
            }
            p += bsz;
        }

        if (!ftyp || !mvhd || traks.length === 0) {
            return null;
        }

        var vTrak = null;
        var aTrak = null;
        var i;
        for (i = 0; i < traks.length; i++) {
            if (traks[i].hdlr === 0x76696465) { /* vide */
                vTrak = traks[i];
            } else if (traks[i].hdlr === 0x736F756E) { /* soun */
                aTrak = traks[i];
            }
        }
        if (!vTrak) {
            vTrak = traks[0];
        }

        function findTrex(tid) {
            var j;
            for (j = 0; j < trexs.length; j++) {
                if (trexs[j].tid === tid) {
                    return trexs[j].bytes;
                }
            }
            return null;
        }

        var vParts = [mvhd, vTrak.bytes];
        var vTrex = findTrex(vTrak.tid);
        if (vTrex) {
            vParts.push(makeMp4Box(0x6D766578, [vTrex]));
        }
        if (udta) {
            vParts.push(udta);
        }
        var videoInit = concatUint8([ftyp, makeMp4Box(0x6D6F6F76, vParts)]);

        var audioInit = null;
        if (aTrak) {
            var aParts = [mvhd, aTrak.bytes];
            var aTrex = findTrex(aTrak.tid);
            if (aTrex) {
                aParts.push(makeMp4Box(0x6D766578, [aTrex]));
            }
            if (udta) {
                aParts.push(udta);
            }
            audioInit = concatUint8([ftyp, makeMp4Box(0x6D6F6F76, aParts)]);
        }

        return {
            videoInit: videoInit,
            audioInit: audioInit,
            videoTid: vTrak.tid,
            audioTid: aTrak ? aTrak.tid : null
        };
    }

    function splitMediaSegment(arrayBuffer, vTid, aTid, tfdtBases) {
        var src = new Uint8Array(arrayBuffer);
        var dv = new DataView(arrayBuffer);
        var total = arrayBuffer.byteLength;
        if (total < 16 || dv.getUint32(4, false) !== 0x6D6F6F66) { /* moof */
            return { videoSeg: null, audioSeg: null };
        }
        var moofSize = dv.getUint32(0, false);
        if (moofSize < 16 || moofSize > total) {
            return { videoSeg: null, audioSeg: null };
        }

        var mfhd = null;
        var videoSeg = null;
        var audioSeg = null;
        var p = 8;

        while (p + 8 <= moofSize) {
            var bsz = dv.getUint32(p, false);
            var btp = dv.getUint32(p + 4, false);
            if (bsz < 8 || p + bsz > moofSize) {
                break;
            }
            if (btp === 0x6D666864) { /* mfhd */
                mfhd = src.subarray(p, p + bsz);
            }
            p += bsz;
        }
        if (!mfhd) {
            return { videoSeg: null, audioSeg: null };
        }

        p = 8;
        while (p + 8 <= moofSize) {
            var trafSize = dv.getUint32(p, false);
            var trafType = dv.getUint32(p + 4, false);
            if (trafSize < 8 || p + trafSize > moofSize) {
                break;
            }
            if (trafType === 0x74726166) { /* traf */
                var trafCopy = new Uint8Array(trafSize);
                trafCopy.set(src.subarray(p, p + trafSize), 0);
                var tdv = new DataView(trafCopy.buffer);

                var tid = null;
                var defaultSampleSize = 0;
                var dataOffset = 0;
                var trunOffInTraf = -1;
                var dataOffsetRelTrun = -1;
                var payloadLen = 0;

                var q = 8;
                while (q + 8 <= trafSize) {
                    var csz = tdv.getUint32(q, false);
                    var ctp = tdv.getUint32(q + 4, false);
                    if (csz < 8 || q + csz > trafSize) {
                        break;
                    }
                    if (ctp === 0x74666864 && csz >= 16) { /* tfhd */
                        var tFlags = tdv.getUint32(q + 8, false) & 0xFFFFFF;
                        tid = tdv.getUint32(q + 12, false);
                        var fOff = q + 16;
                        if (tFlags & 0x000001) { fOff += 8; }
                        if (tFlags & 0x000002) { fOff += 4; }
                        if (tFlags & 0x000008) { fOff += 4; }
                        if ((tFlags & 0x000010) && fOff + 4 <= q + csz) {
                            defaultSampleSize = tdv.getUint32(fOff, false);
                        }
                    } else if (ctp === 0x74666474 && tid !== null) { /* tfdt */
                        var ver = tdv.getUint8(q + 8);
                        var key = String(tid);
                        if (ver === 1 && csz >= 20) {
                            var hi = tdv.getUint32(q + 12, false);
                            var lo = tdv.getUint32(q + 16, false);
                            var val = hi * 4294967296 + lo;
                            if (typeof tfdtBases[key] === "undefined") {
                                tfdtBases[key] = val;
                            }
                            var nv = val >= tfdtBases[key] ? val - tfdtBases[key] : 0;
                            var nHi = Math.floor(nv / 4294967296);
                            var nLo = (nv - nHi * 4294967296) >>> 0;
                            tdv.setUint32(q + 12, nHi, false);
                            tdv.setUint32(q + 16, nLo, false);
                        } else if (ver === 0 && csz >= 16) {
                            var v0 = tdv.getUint32(q + 12, false);
                            if (typeof tfdtBases[key] === "undefined") {
                                tfdtBases[key] = v0;
                            }
                            var nv0 = v0 >= tfdtBases[key] ? (v0 - tfdtBases[key]) >>> 0 : 0;
                            tdv.setUint32(q + 12, nv0, false);
                        }
                    } else if (ctp === 0x7472756E && csz >= 16) { /* trun */
                        trunOffInTraf = q;
                        var rFlags = tdv.getUint32(q + 8, false) & 0xFFFFFF;
                        var cnt = tdv.getUint32(q + 12, false);
                        var rOff = q + 16;
                        if (rFlags & 0x000001) {
                            dataOffsetRelTrun = rOff - q;
                            dataOffset = tdv.getInt32(rOff, false);
                            rOff += 4;
                        }
                        if (rFlags & 0x000004) {
                            rOff += 4;
                        }
                        var sIdx;
                        for (sIdx = 0; sIdx < cnt; sIdx++) {
                            if (rFlags & 0x000100) { rOff += 4; }
                            if (rFlags & 0x000200) {
                                if (rOff + 4 <= q + csz) {
                                    payloadLen += tdv.getUint32(rOff, false);
                                }
                                rOff += 4;
                            } else {
                                payloadLen += defaultSampleSize;
                            }
                            if (rFlags & 0x000400) { rOff += 4; }
                            if (rFlags & 0x000800) { rOff += 4; }
                        }
                    }
                    q += csz;
                }

                if (tid !== null && payloadLen > 0 && dataOffset >= 0 && dataOffset + payloadLen <= total) {
                    var newMoof = makeMp4Box(0x6D6F6F66, [mfhd, trafCopy]);
                    if (trunOffInTraf >= 0 && dataOffsetRelTrun >= 0) {
                        var patchPos = 8 + mfhd.byteLength + trunOffInTraf + dataOffsetRelTrun;
                        new DataView(newMoof.buffer).setInt32(patchPos, newMoof.byteLength + 8, false);
                    }
                    var payload = src.subarray(dataOffset, dataOffset + payloadLen);
                    var newMdat = makeMp4Box(0x6D646174, [payload]);
                    var fullSeg = concatUint8([newMoof, newMdat]);
                    if (tid === vTid) {
                        videoSeg = fullSeg;
                    } else if (aTid !== null && tid === aTid) {
                        audioSeg = fullSeg;
                    }
                }
            }
            p += trafSize;
        }

        return { videoSeg: videoSeg, audioSeg: audioSeg };
    }

    function trimText(s) {
        return String(s || "").replace(/^\s+|\s+$/g, "");
    }

    function normalizeHost(raw, fallback) {
        var s = trimText(raw);
        s = s.replace(/^https?:\/\//i, "").replace(/^wss?:\/\//i, "");
        var slash = s.indexOf("/");
        if (slash >= 0) {
            s = s.substring(0, slash);
        }
        return s || fallback;
    }

    function getHostForSource(idx) {
        var src = SOURCES[idx];
        try {
            var saved = window.localStorage.getItem(src.key);
            if (saved && saved.length > 0) {
                return saved;
            }
        } catch (e) {
            /* ignore */
        }
        return src.defaultHost;
    }

    function saveHostForSource(idx, val) {
        var src = SOURCES[idx];
        var clean = normalizeHost(val, src.defaultHost);
        try {
            window.localStorage.setItem(src.key, clean);
        } catch (e) {
            /* ignore */
        }
        return clean;
    }

    function loadPrefs() {
        try {
            var idxStr = window.localStorage.getItem(KEY_SOURCE_IDX);
            if (idxStr !== null) {
                var idx = parseInt(idxStr, 10);
                if (!isNaN(idx) && idx >= 0 && idx < SOURCES.length) {
                    sourceIndex = idx;
                }
            }
        } catch (e) {
            /* ignore */
        }
        hostInput.value = getHostForSource(sourceIndex);
    }

    function saveSourceIndex() {
        try {
            window.localStorage.setItem(KEY_SOURCE_IDX, String(sourceIndex));
        } catch (e) {
            /* ignore */
        }
    }

    function appendLog(msg) {
        var d = new Date();
        var hh = ("0" + d.getHours()).slice(-2);
        var mm = ("0" + d.getMinutes()).slice(-2);
        var ss = ("0" + d.getSeconds()).slice(-2);
        logs.push("[" + hh + ":" + mm + ":" + ss + "] " + msg);
        while (logs.length > 6) {
            logs.shift();
        }
        logBoxEl.textContent = logs.join("\n");
    }

    function setHudState(msg) {
        hudStateEl.textContent = "狀態：" + msg;
    }

    function setHudInfo(msg) {
        hudTimeEl.textContent = "資訊：" + msg;
    }

    function showScanScreen() {
        scanOverlayEl.className = "";
        menuEl.className = "hidden";
        hudEl.className = "hidden";
    }

    function showMenu() {
        scanOverlayEl.className = "hidden";
        menuEl.className = "";
        hudEl.className = "hidden";
    }

    function showPlayerHud() {
        scanOverlayEl.className = "hidden";
        menuEl.className = "hidden";
        hudEl.className = hudVisible ? "" : "hidden";
    }

    function getLastHost() {
        try {
            var v = window.localStorage.getItem(KEY_LAST_HOST);
            if (v && v.length > 0) {
                return v;
            }
        } catch (e) {
            /* ignore */
        }
        return "";
    }

    function saveLastHost(host) {
        try {
            window.localStorage.setItem(KEY_LAST_HOST, host);
        } catch (e) {
            /* ignore */
        }
    }

    function getKnownHosts() {
        var list = [];
        var seen = {};
        function add(h) {
            var clean = normalizeHost(h, "");
            if (clean && !seen[clean]) {
                seen[clean] = true;
                list.push(clean);
            }
        }
        add(getLastHost());
        var i;
        for (i = 0; i < SOURCES.length; i++) {
            add(getHostForSource(i));
        }
        return list;
    }

    function getSubnetInfo() {
        var prefix = "192.168.0.";
        var myOctet = 50;
        var got = false;
        try {
            if (typeof webapis !== "undefined" && webapis.network && typeof webapis.network.getIp === "function") {
                var tvIp = webapis.network.getIp();
                if (tvIp) {
                    var parts = String(tvIp).split(".");
                    if (parts.length === 4) {
                        prefix = parts[0] + "." + parts[1] + "." + parts[2] + ".";
                        var last = parseInt(parts[3], 10);
                        if (!isNaN(last)) {
                            myOctet = last;
                        }
                        got = true;
                    }
                }
            }
        } catch (eNet) {
            /* ignore */
        }
        if (!got) {
            var refHost = getLastHost() || getHostForSource(0);
            var ipOnly = refHost.split(":")[0];
            var rp = ipOnly.split(".");
            if (rp.length === 4) {
                prefix = rp[0] + "." + rp[1] + "." + rp[2] + ".";
            }
        }
        return { prefix: prefix, myOctet: myOctet };
    }

    function updateScanKnownText() {
        var macH = getHostForSource(0);
        var s24H = getHostForSource(1);
        scanKnownEl.textContent = "已記住：Mac " + macH + "  ·  S24 " + s24H;
    }

    function stopAutoScan() {
        scanGen += 1;
        if (scanTimer !== null) {
            window.clearTimeout(scanTimer);
            scanTimer = null;
        }
        var i;
        for (i = 0; i < activeXhrs.length; i++) {
            try {
                activeXhrs[i].onreadystatechange = null;
                activeXhrs[i].abort();
            } catch (eAb) {
                /* ignore */
            }
        }
        activeXhrs = [];
    }

    function probeHost(gen, host, timeoutMs, cb) {
        if (gen !== scanGen) {
            return;
        }
        var xhr;
        try {
            xhr = new XMLHttpRequest();
        } catch (eX) {
            cb(null);
            return;
        }
        var done = false;
        var guard = window.setTimeout(function () {
            if (done) {
                return;
            }
            done = true;
            removeXhr(xhr);
            try { xhr.abort(); } catch (eA) { /* ignore */ }
            if (gen === scanGen) {
                cb(null);
            }
        }, timeoutMs);

        function removeXhr(target) {
            var k;
            for (k = activeXhrs.length - 1; k >= 0; k--) {
                if (activeXhrs[k] === target) {
                    activeXhrs.splice(k, 1);
                }
            }
        }

        activeXhrs.push(xhr);
        xhr.onreadystatechange = function () {
            if (done || xhr.readyState !== 4) {
                return;
            }
            done = true;
            window.clearTimeout(guard);
            removeXhr(xhr);
            if (gen !== scanGen) {
                return;
            }
            if (xhr.status === 200 && xhr.responseText) {
                try {
                    var obj = JSON.parse(xhr.responseText);
                    if (obj && obj.ok === true) {
                        cb({
                            host: host,
                            name: obj.name || host,
                            res: obj.res || ""
                        });
                        return;
                    }
                } catch (eP) {
                    /* ignore */
                }
            }
            cb(null);
        };

        try {
            xhr.open("GET", "http://" + host + "/mc-ping?t=" + (new Date().getTime()), true);
            xhr.timeout = timeoutMs;
            xhr.send();
        } catch (eS) {
            if (!done) {
                done = true;
                window.clearTimeout(guard);
                removeXhr(xhr);
                if (gen === scanGen) {
                    cb(null);
                }
            }
        }
    }

    function probeHostList(gen, hosts, timeoutMs, onDone) {
        if (gen !== scanGen || hosts.length === 0) {
            if (gen === scanGen) {
                onDone(null);
            }
            return;
        }
        var remaining = hosts.length;
        var finished = false;
        var i;
        for (i = 0; i < hosts.length; i++) {
            probeHost(gen, hosts[i], timeoutMs, function (hit) {
                if (finished || gen !== scanGen) {
                    return;
                }
                if (hit) {
                    finished = true;
                    onDone(hit);
                    return;
                }
                remaining -= 1;
                if (remaining <= 0) {
                    finished = true;
                    onDone(null);
                }
            });
        }
    }

    function onSenderFound(gen, hit) {
        if (gen !== scanGen) {
            return;
        }
        stopAutoScan();
        saveLastHost(hit.host);
        var nm = String(hit.name || "").toLowerCase();
        if (nm.indexOf("mac") >= 0) {
            saveHostForSource(0, hit.host);
        } else if (nm.indexOf("s24") >= 0 || nm.indexOf("galaxy") >= 0) {
            saveHostForSource(1, hit.host);
        }
        hostInput.value = getHostForSource(sourceIndex);
        activeHost = hit.host;
        activeLabel = hit.name;
        autoMode = true;
        autoRetryCount = 0;
        wantPlaying = true;
        uiScreen = "playing";
        appendLog("已自動找到：" + hit.name + "（" + hit.host + "）");
        connectSession();
    }

    function runScanCycle(gen) {
        if (gen !== scanGen) {
            return;
        }
        var known = getKnownHosts();
        var sub = getSubnetInfo();
        updateScanKnownText();
        scanStatusEl.textContent = "正在自動搜尋區網內的 Mac / Galaxy S24…";
        scanDetailEl.textContent = "先檢查已記住裝置…";

        probeHostList(gen, known, 650, function (hit) {
            if (gen !== scanGen) {
                return;
            }
            if (hit) {
                onSenderFound(gen, hit);
                return;
            }

            var knownMap = {};
            var k;
            for (k = 0; k < known.length; k++) {
                knownMap[known[k]] = true;
            }
            var sweep = [];
            var oct;
            for (oct = 1; oct <= 254; oct++) {
                if (oct === sub.myOctet) {
                    continue;
                }
                var candidate = sub.prefix + oct + ":" + DEFAULT_PORT;
                if (!knownMap[candidate]) {
                    sweep.push(candidate);
                }
            }

            var cursor = 0;
            var batchNum = 0;
            var batchSize = 20;

            function nextBatch() {
                if (gen !== scanGen) {
                    return;
                }
                if (cursor >= sweep.length) {
                    scanDetailEl.textContent = "尚未偵測到發射端，1.2 秒後重新搜尋…";
                    scanTimer = window.setTimeout(function () {
                        scanTimer = null;
                        runScanCycle(gen);
                    }, 1200);
                    return;
                }
                batchNum += 1;
                if (batchNum > 1 && (batchNum - 1) % 4 === 0) {
                    probeHostList(gen, known, 500, function (kHit) {
                        if (gen !== scanGen) {
                            return;
                        }
                        if (kHit) {
                            onSenderFound(gen, kHit);
                            return;
                        }
                        doSweepBatch();
                    });
                } else {
                    doSweepBatch();
                }
            }

            function doSweepBatch() {
                if (gen !== scanGen) {
                    return;
                }
                var slice = sweep.slice(cursor, cursor + batchSize);
                cursor += batchSize;
                var pct = Math.min(100, Math.round((cursor / sweep.length) * 100));
                scanDetailEl.textContent = "正在掃描區網 " + sub.prefix + "x（" + pct + "%）… 開啟 Mac 或手機即可自動連線";
                probeHostList(gen, slice, 400, function (sHit) {
                    if (gen !== scanGen) {
                        return;
                    }
                    if (sHit) {
                        onSenderFound(gen, sHit);
                        return;
                    }
                    nextBatch();
                });
            }

            nextBatch();
        });
    }

    function startAutoScan() {
        stopAutoScan();
        wantPlaying = false;
        autoMode = true;
        autoRetryCount = 0;
        activeHost = "";
        activeLabel = "";
        uiScreen = "scan";
        clearTimers();
        teardownSession();
        mseVideo.className = "player-layer hidden";
        updateScanKnownText();
        showScanScreen();
        updateUi();
        runScanCycle(scanGen);
    }

    function openManualMenu() {
        stopAutoScan();
        wantPlaying = false;
        autoMode = false;
        uiScreen = "menu";
        clearTimers();
        teardownSession();
        mseVideo.className = "player-layer hidden";
        hostInput.value = getHostForSource(sourceIndex);
        focusIndex = 0;
        showMenu();
        updateUi();
    }

    function updateUi() {
        var i;
        for (i = 0; i < rows.length; i++) {
            var isBtn = rows[i].className.indexOf("btn-row") >= 0;
            if (i === focusIndex) {
                rows[i].className = isBtn ? "row btn-row focused" : "row focused";
            } else {
                rows[i].className = isBtn ? "row btn-row" : "row";
            }
        }
        sourceValueEl.textContent = "◀  [" + (sourceIndex + 1) + "/" + SOURCES.length + "] " + SOURCES[sourceIndex].label + "  ▶";
        if (wantPlaying) {
            btnPlayEl.textContent = "停止接收";
            btnPlayEl.className = "btn stopping";
        } else {
            btnPlayEl.textContent = "手動開始接收投影";
            btnPlayEl.className = "btn";
        }
    }

    function getUrlApi() {
        return window.URL || window.webkitURL || null;
    }

    function getMediaSourceCtor() {
        return window.MediaSource || window.WebKitMediaSource || null;
    }

    function isMimeSupported(MseCtor, mime) {
        if (!MseCtor || typeof MseCtor.isTypeSupported !== "function") {
            return false;
        }
        try {
            return !!MseCtor.isTypeSupported(mime);
        } catch (e) {
            return false;
        }
    }

    function pickVideoMime(MseCtor) {
        var i;
        for (i = 0; i < VIDEO_MIMES.length; i++) {
            if (isMimeSupported(MseCtor, VIDEO_MIMES[i])) {
                return VIDEO_MIMES[i];
            }
        }
        return VIDEO_MIMES[VIDEO_MIMES.length - 1];
    }

    function getTrackBufferedEnd(track, curTime) {
        if (!track || !track.sb) {
            return null;
        }
        try {
            var b = track.sb.buffered;
            if (!b || b.length === 0) {
                return null;
            }
            var i;
            for (i = 0; i < b.length; i++) {
                if (curTime >= b.start(i) - 0.25 && curTime <= b.end(i) + 0.25) {
                    return b.end(i);
                }
            }
            return b.end(b.length - 1);
        } catch (e) {
            return null;
        }
    }

    function clearTimers() {
        if (reconnectTimer !== null) {
            window.clearTimeout(reconnectTimer);
            reconnectTimer = null;
        }
        if (fastReconnectTimer !== null) {
            window.clearTimeout(fastReconnectTimer);
            fastReconnectTimer = null;
        }
        if (statusTimer !== null) {
            window.clearInterval(statusTimer);
            statusTimer = null;
        }
        if (hudHideTimer !== null) {
            window.clearTimeout(hudHideTimer);
            hudHideTimer = null;
        }
    }

    function teardownSession() {
        sessionGen += 1;
        if (fastReconnectTimer !== null) {
            window.clearTimeout(fastReconnectTimer);
            fastReconnectTimer = null;
        }
        if (statusTimer !== null) {
            window.clearInterval(statusTimer);
            statusTimer = null;
        }
        if (hudHideTimer !== null) {
            window.clearTimeout(hudHideTimer);
            hudHideTimer = null;
        }
        try {
            mseVideo.playbackRate = 1.0;
        } catch (eRate) {
            /* ignore */
        }
        if (activeWs !== null) {
            try {
                activeWs.onopen = null;
                activeWs.onmessage = null;
                activeWs.onerror = null;
                activeWs.onclose = null;
                activeWs.close();
            } catch (eWs) {
                /* ignore */
            }
            activeWs = null;
        }
        mseVideo.onloadedmetadata = null;
        mseVideo.onloadeddata = null;
        mseVideo.oncanplay = null;
        mseVideo.onplaying = null;
        mseVideo.onerror = null;
        try {
            mseVideo.pause();
        } catch (eP) {
            /* ignore */
        }
        try {
            mseVideo.removeAttribute("src");
            if (typeof mseVideo.load === "function") {
                mseVideo.load();
            }
        } catch (eL) {
            /* ignore */
        }
        if (activeObjUrl !== null) {
            var urlApi = getUrlApi();
            if (urlApi && typeof urlApi.revokeObjectURL === "function") {
                try {
                    urlApi.revokeObjectURL(activeObjUrl);
                } catch (eR) {
                    /* ignore */
                }
            }
            activeObjUrl = null;
        }
        videoTrack = null;
        audioTrack = null;
        videoTid = null;
        audioTid = null;
        initDone = false;
        activeMse = null;
        pendingHello = null;
        segCount = 0;
        baseTfdt = {};
        rateSupported = !deviceNoRate;
        rateBoostActive = false;
        rateBoostStartTime = 0;
        rateBoostStartBuf = 0;
        highLagTicks = 0;
        stallTicks = 0;
        lastPlayTime = 0;
        lastSegForStall = 0;
    }

    function stopPlay(silent) {
        wantPlaying = false;
        clearTimers();
        teardownSession();
        mseVideo.className = "player-layer hidden";
        showMenu();
        updateUi();
        if (!silent) {
            appendLog("已停止接收");
        }
    }

    function scheduleReconnect(reason) {
        if (!wantPlaying) {
            return;
        }
        teardownSession();
        if (reconnectTimer !== null) {
            window.clearTimeout(reconnectTimer);
            reconnectTimer = null;
        }
        if (autoMode) {
            if (autoRetryCount < 1 && activeHost) {
                autoRetryCount += 1;
                setHudState("連線暫時中斷，重新連線中…");
                setHudInfo(reason || activeHost);
                hudVisible = true;
                hudAutoHidden = false;
                showPlayerHud();
                reconnectTimer = window.setTimeout(function () {
                    reconnectTimer = null;
                    if (wantPlaying && autoMode) {
                        connectSession();
                    }
                }, 1200);
            } else {
                appendLog((reason || "發射端已結束") + "，回到自動搜尋");
                startAutoScan();
            }
            return;
        }
        setHudState("等待發射端開始投影…（每 2 秒自動重連）");
        setHudInfo(reason || "尚未連上");
        hudVisible = true;
        hudAutoHidden = false;
        showPlayerHud();
        reconnectTimer = window.setTimeout(function () {
            reconnectTimer = null;
            if (wantPlaying) {
                connectSession();
            }
        }, 2000);
    }

    function fastReconnect(reason) {
        if (!wantPlaying) {
            return;
        }
        teardownSession();
        if (reconnectTimer !== null) {
            window.clearTimeout(reconnectTimer);
            reconnectTimer = null;
        }
        if (fastReconnectTimer !== null) {
            window.clearTimeout(fastReconnectTimer);
            fastReconnectTimer = null;
        }
        appendLog(reason || "同步即時畫面中…");
        setHudState("同步即時畫面中…");
        setHudInfo(reason || "重新對齊即時邊緣");
        fastReconnectTimer = window.setTimeout(function () {
            fastReconnectTimer = null;
            if (wantPlaying) {
                connectSession();
            }
        }, 80);
    }

    function tryPlayVideo() {
        try {
            var p = mseVideo.play();
            if (p && typeof p["catch"] === "function") {
                p["catch"](function () {
                    if (!mseVideo.muted) {
                        mutedFallback = true;
                        mseVideo.muted = true;
                        appendLog("自動播放需要靜音，已暫時靜音");
                        try {
                            var p2 = mseVideo.play();
                            if (p2 && typeof p2["catch"] === "function") {
                                p2["catch"](function () { /* ignore */ });
                            }
                        } catch (e2) {
                            /* ignore */
                        }
                    }
                });
            }
        } catch (e) {
            /* ignore */
        }
    }

    function makeTrack(gen, name, sb) {
        var track = {
            name: name,
            sb: sb,
            queue: [],
            appending: false
        };
        sb.addEventListener("error", function () {
            if (gen === sessionGen) {
                appendLog(name + " SourceBuffer 錯誤，重新連線中…");
                scheduleReconnect("解碼器重設");
            }
        });
        sb.addEventListener("updateend", function () {
            if (gen !== sessionGen || (track !== videoTrack && track !== audioTrack)) {
                return;
            }
            track.appending = false;
            pumpTrack(gen, track);
        });
        return track;
    }

    function pumpTrack(gen, track) {
        if (gen !== sessionGen || !track) {
            return;
        }
        if (!activeMse || activeMse.readyState !== "open" || track.appending || track.sb.updating) {
            return;
        }
        if (track.queue.length === 0) {
            return;
        }
        var data = track.queue.shift();
        track.appending = true;
        try {
            track.sb.appendBuffer(data);
        } catch (err) {
            track.appending = false;
            if (err && err.name === "QuotaExceededError") {
                appendLog(track.name + " 緩衝已滿，自動重連刷新…");
                scheduleReconnect("緩衝刷新中");
            } else if (err && err.name === "TypeError") {
                try {
                    track.appending = true;
                    track.sb.appendBuffer(data.buffer.slice(data.byteOffset, data.byteOffset + data.byteLength));
                } catch (err2) {
                    track.appending = false;
                    appendLog(track.name + " 寫入失敗：" + (err2.message || String(err2)));
                    scheduleReconnect("資料重試中");
                }
            } else {
                appendLog(track.name + " 寫入異常：" + (err.message || String(err)));
                scheduleReconnect("資料重試中");
            }
        }
    }

    function connectSession() {
        var MseCtor = getMediaSourceCtor();
        var urlApi = getUrlApi();
        if (!MseCtor || !urlApi || typeof WebSocket === "undefined") {
            appendLog("錯誤：此電視不支援 MSE 或 WebSocket");
            stopPlay(true);
            return;
        }

        teardownSession();
        var gen = sessionGen;
        var host;
        var srcLabel;
        if (autoMode && activeHost) {
            host = activeHost;
            srcLabel = activeLabel || activeHost;
        } else {
            var src = SOURCES[sourceIndex];
            host = saveHostForSource(sourceIndex, hostInput.value);
            hostInput.value = host;
            srcLabel = src.label;
            activeHost = host;
            activeLabel = srcLabel;
        }
        var wsUrl = "ws://" + host + "/ws-fmp4-av";
        uiScreen = "playing";

        mutedFallback = false;
        hudAutoHidden = false;
        hudVisible = true;
        mseVideo.muted = false;
        mseVideo.volume = 1.0;
        mseVideo.className = "player-layer";
        hudModeEl.textContent = "來源：" + srcLabel + " (" + host + ")";
        setHudState("連線中…");
        setHudInfo("等待發射端回應");
        showPlayerHud();
        updateUi();

        mseVideo.onloadedmetadata = function () {
            if (gen === sessionGen) { tryPlayVideo(); }
        };
        mseVideo.onloadeddata = function () {
            if (gen === sessionGen) { tryPlayVideo(); }
        };
        mseVideo.oncanplay = function () {
            if (gen === sessionGen) { tryPlayVideo(); }
        };
        mseVideo.onplaying = function () {
            if (gen === sessionGen) {
                autoRetryCount = 0;
                setHudState(audioTrack ? "投影中（雙軌含聲音）" : "投影中（純影像）");
            }
        };
        mseVideo.onerror = function () {
            if (gen === sessionGen) {
                var code = mseVideo.error ? mseVideo.error.code : "?";
                appendLog("影片錯誤 code=" + code + "，2 秒後重連");
                scheduleReconnect("播放錯誤 " + code);
            }
        };

        var ms = new MseCtor();
        activeMse = ms;
        var wsStarted = false;

        var onSourceOpen = function () {
            if (gen !== sessionGen || wsStarted) {
                return;
            }
            wsStarted = true;
            var ws;
            try {
                ws = new WebSocket(wsUrl);
            } catch (wsErr) {
                appendLog("連線失敗：" + (wsErr.message || String(wsErr)));
                scheduleReconnect("無法建立連線");
                return;
            }
            activeWs = ws;
            ws.binaryType = "arraybuffer";

            ws.onopen = function () {
                if (gen !== sessionGen || activeWs !== ws) {
                    return;
                }
                appendLog("已連線：" + wsUrl);
                setHudState("等待畫面資料…");
            };

            ws.onmessage = function (ev) {
                if (gen !== sessionGen || activeWs !== ws || !ev.data) {
                    return;
                }
                if (typeof ev.data === "string") {
                    try {
                        var info = JSON.parse(ev.data);
                        if (info && info.type === "hello") {
                            pendingHello = info;
                            if (info.name) {
                                activeLabel = info.name;
                            }
                            if (info.name || info.res) {
                                hudModeEl.textContent = "來源：" + (info.name || srcLabel) + (info.res ? " · " + info.res : "");
                            }
                        }
                    } catch (eJson) {
                        /* ignore */
                    }
                    return;
                }

                if (!initDone) {
                    var initRes = splitInitSegment(ev.data);
                    if (!initRes) {
                        appendLog("等待初始化封包…");
                        return;
                    }
                    initDone = true;
                    videoTid = initRes.videoTid;
                    audioTid = initRes.audioTid;
                    var vMime = pickVideoMime(MseCtor);
                    try {
                        videoTrack = makeTrack(gen, "V", ms.addSourceBuffer(vMime));
                        videoTrack.queue.push(initRes.videoInit);
                        pumpTrack(gen, videoTrack);
                    } catch (vErr) {
                        appendLog("建立影像解碼器失敗：" + (vErr.message || String(vErr)));
                        scheduleReconnect("影像解碼器錯誤");
                        return;
                    }
                    if (initRes.audioInit && (!pendingHello || pendingHello.hasAudio !== false)) {
                        try {
                            audioTrack = makeTrack(gen, "A", ms.addSourceBuffer(AUDIO_MIME));
                            audioTrack.queue.push(initRes.audioInit);
                            pumpTrack(gen, audioTrack);
                            appendLog("已啟用獨立雙軌：H.264 + AAC 聲音");
                        } catch (aErr) {
                            audioTrack = null;
                            audioTid = null;
                            appendLog("音訊軌略過：" + (aErr.message || String(aErr)));
                        }
                    } else {
                        appendLog("已啟用純影像模式");
                    }
                    return;
                }

                segCount += 1;
                var segs = splitMediaSegment(ev.data, videoTid, audioTid, baseTfdt);
                if (segs.videoSeg && videoTrack) {
                    videoTrack.queue.push(segs.videoSeg);
                    if (videoTrack.queue.length > 40) {
                        videoTrack.queue.splice(0, videoTrack.queue.length - 20);
                    }
                    pumpTrack(gen, videoTrack);
                }
                if (segs.audioSeg && audioTrack) {
                    audioTrack.queue.push(segs.audioSeg);
                    if (audioTrack.queue.length > 60) {
                        audioTrack.queue.splice(0, audioTrack.queue.length - 30);
                    }
                    pumpTrack(gen, audioTrack);
                }
            };

            ws.onerror = function () {
                if (gen === sessionGen && activeWs === ws) {
                    appendLog("連線中斷或發射端未開啟");
                }
            };

            ws.onclose = function () {
                if (gen === sessionGen && activeWs === ws) {
                    activeWs = null;
                    scheduleReconnect("已斷線，等待重新連線");
                }
            };
        };

        ms.addEventListener("sourceopen", onSourceOpen);
        ms.addEventListener("webkitsourceopen", onSourceOpen);

        activeObjUrl = urlApi.createObjectURL(ms);
        mseVideo.src = activeObjUrl;

        tryPlayVideo();

        statusTimer = window.setInterval(function () {
            if (gen !== sessionGen || !wantPlaying) {
                return;
            }
            if (mseVideo.paused && mseVideo.readyState >= 2) {
                tryPlayVideo();
            }
            var t = mseVideo.currentTime || 0;
            var vEnd = getTrackBufferedEnd(videoTrack, t);
            var aEnd = audioTrack ? getTrackBufferedEnd(audioTrack, t) : null;
            var liveEnd = (vEnd !== null && aEnd !== null) ? Math.min(vEnd, aEnd) : vEnd;
            var bufAhead = liveEnd !== null ? (liveEnd - t) : null;

            if (bufAhead !== null && t > 1.5 && !mseVideo.paused && mseVideo.readyState >= 3) {
                var nowMs = new Date().getTime();
                var curRate = 1.0;
                try {
                    curRate = mseVideo.playbackRate || 1.0;
                } catch (eCr) {
                    curRate = 1.0;
                }

                if (rateSupported) {
                    var desiredRate = curRate;
                    if (bufAhead > 1.10) {
                        desiredRate = 1.12;
                    } else if (bufAhead > 0.65) {
                        desiredRate = 1.06;
                    } else if (bufAhead <= 0.40) {
                        desiredRate = 1.0;
                    } else {
                        desiredRate = rateBoostActive ? 1.06 : 1.0;
                    }

                    if (Math.abs(desiredRate - curRate) > 0.005) {
                        try {
                            mseVideo.playbackRate = desiredRate;
                        } catch (ePr) {
                            rateSupported = false;
                            desiredRate = 1.0;
                        }
                    }

                    if (desiredRate > 1.0 && rateSupported) {
                        if (!rateBoostActive) {
                            rateBoostActive = true;
                            rateBoostStartTime = nowMs;
                            rateBoostStartBuf = bufAhead;
                        } else if (nowMs - rateBoostStartTime >= 3500) {
                            if (bufAhead >= rateBoostStartBuf - 0.15) {
                                rateSupported = false;
                                deviceNoRate = true;
                                rateBoostActive = false;
                                try {
                                    mseVideo.playbackRate = 1.0;
                                } catch (eReset) {
                                    /* ignore */
                                }
                                appendLog("此電視不支援變速追趕，改用高延遲自動同步");
                            } else {
                                rateBoostStartTime = nowMs;
                                rateBoostStartBuf = bufAhead;
                            }
                        }
                    } else {
                        rateBoostActive = false;
                    }
                }

                var lagCeiling = rateSupported ? 2.2 : 0.75;
                var lagReset = rateSupported ? 1.8 : 0.60;
                if (bufAhead > lagCeiling) {
                    highLagTicks += 1;
                } else if (bufAhead < lagReset) {
                    highLagTicks = 0;
                }
                if (highLagTicks >= 8) {
                    if (bufAhead > 2.2 || (nowMs - lastHighLagSyncAt >= 30000)) {
                        lastHighLagSyncAt = nowMs;
                        fastReconnect("緩衝達 +" + bufAhead.toFixed(1) + "s，自動同步即時畫面");
                        return;
                    } else {
                        highLagTicks = 8;
                    }
                }
            }

            if (t > 1.5 && !mseVideo.paused && segCount > lastSegForStall) {
                var dtPlay = t - lastPlayTime;
                var lowBuf = (bufAhead !== null && bufAhead < 0.08);
                if (dtPlay < 0.14 || lowBuf) {
                    stallTicks += 1;
                } else if (dtPlay >= 0.25 && (bufAhead === null || bufAhead >= 0.15)) {
                    stallTicks = 0;
                }
                lastPlayTime = t;
                lastSegForStall = segCount;
                if (stallTicks >= 8) {
                    fastReconnect("緩衝耗盡卡頓，自動重建順暢串流");
                    return;
                }
            }

            if (t > 0.3) {
                var modeLabel = audioTrack ? (mutedFallback ? "投影中（已暫時靜音）" : "投影中（雙軌含聲音）") : "投影中（純影像）";
                var showRate = 1.0;
                try {
                    showRate = mseVideo.playbackRate || 1.0;
                } catch (eSr) {
                    showRate = 1.0;
                }
                var bufText = bufAhead !== null ? ("+" + Math.max(0, bufAhead).toFixed(2) + "s") : "-";
                var rateText = showRate.toFixed(2) + "x" + (rateSupported ? "" : "(固定)");
                setHudState(modeLabel);
                setHudInfo("已播 " + t.toFixed(1) + "s · 緩衝 " + bufText + " · " + rateText + " · 封包 " + segCount);
                if (!hudAutoHidden && hudHideTimer === null && hudVisible) {
                    hudHideTimer = window.setTimeout(function () {
                        hudHideTimer = null;
                        if (gen === sessionGen && wantPlaying && !hudAutoHidden) {
                            hudAutoHidden = true;
                            hudVisible = false;
                            showPlayerHud();
                        }
                    }, 3000);
                }
            } else {
                var bufRange = "0-0";
                try {
                    if (videoTrack && videoTrack.sb && videoTrack.sb.buffered && videoTrack.sb.buffered.length > 0) {
                        var bl = videoTrack.sb.buffered.length;
                        bufRange = videoTrack.sb.buffered.start(0).toFixed(1) + "-" + videoTrack.sb.buffered.end(bl - 1).toFixed(1);
                    }
                } catch (eBuf) {
                    /* ignore */
                }
                setHudInfo("已收封包 " + segCount + " · buf=" + bufRange + " · rs=" + mseVideo.readyState);
            }
        }, 400);
    }

    function startPlay() {
        stopAutoScan();
        autoMode = false;
        autoRetryCount = 0;
        wantPlaying = true;
        uiScreen = "playing";
        connectSession();
    }

    function switchSource(nextIdx) {
        saveHostForSource(sourceIndex, hostInput.value);
        sourceIndex = (nextIdx + SOURCES.length) % SOURCES.length;
        saveSourceIndex();
        hostInput.value = getHostForSource(sourceIndex);
        updateUi();
        appendLog("已切換來源：" + SOURCES[sourceIndex].label + " (" + hostInput.value + ")");
    }

    function registerKeys() {
        if (typeof tizen === "undefined" || !tizen.tvinputdevice) {
            return;
        }
        var keys = ["0", "1", "2", "MediaPlay", "MediaStop", "Info"];
        var i;
        for (i = 0; i < keys.length; i++) {
            try {
                tizen.tvinputdevice.registerKey(keys[i]);
            } catch (e) {
                /* ignore */
            }
        }
    }

    function exitApp() {
        stopPlay(true);
        try {
            if (typeof tizen !== "undefined" && tizen.application) {
                tizen.application.getCurrentApplication().exit();
            }
        } catch (e) {
            /* ignore */
        }
    }

    function handleKey(e) {
        var code = e.keyCode;

        if (uiScreen === "scan") {
            if (code === 13 || code === 415) {
                openManualMenu();
            } else if (code === 10009 || code === 27 || code === 8) {
                exitApp();
            }
            return;
        }

        if (uiScreen === "playing" || wantPlaying) {
            if (code === 10009 || code === 27 || code === 8 || code === 413) {
                appendLog("已停止接收，回到自動搜尋");
                startAutoScan();
            } else if (code === 13 || code === 48 || code === 457) {
                hudVisible = !hudVisible;
                hudAutoHidden = true;
                if (hudHideTimer !== null) {
                    window.clearTimeout(hudHideTimer);
                    hudHideTimer = null;
                }
                showPlayerHud();
            } else if (code === 39) {
                fastReconnect("手動同步即時畫面");
            }
            return;
        }

        if (!editingHost && (code === 49 || code === 50)) {
            switchSource(code - 49);
            return;
        }

        if (code === 10009 || code === 27 || (code === 8 && !editingHost)) {
            if (editingHost) {
                editingHost = false;
                hostInput.blur();
                return;
            }
            startAutoScan();
            return;
        }

        if (editingHost) {
            if (code === 13 || code === 40) {
                editingHost = false;
                hostInput.blur();
                hostInput.value = saveHostForSource(sourceIndex, hostInput.value);
                focusIndex = 3;
                updateUi();
            } else if (code === 38) {
                editingHost = false;
                hostInput.blur();
                hostInput.value = saveHostForSource(sourceIndex, hostInput.value);
                focusIndex = 1;
                updateUi();
            }
            return;
        }

        if (code === 38) {
            focusIndex = (focusIndex + rows.length - 1) % rows.length;
            updateUi();
        } else if (code === 40) {
            focusIndex = (focusIndex + 1) % rows.length;
            updateUi();
        } else if (code === 37 && focusIndex === 1) {
            switchSource(sourceIndex - 1);
        } else if (code === 39 && focusIndex === 1) {
            switchSource(sourceIndex + 1);
        } else if (code === 13 || code === 415) {
            if (focusIndex === 0) {
                startAutoScan();
            } else if (focusIndex === 1) {
                switchSource(sourceIndex + 1);
            } else if (focusIndex === 2) {
                editingHost = true;
                hostInput.focus();
            } else if (focusIndex === 3) {
                startPlay();
            }
        }
    }

    hostInput.addEventListener("blur", function () {
        editingHost = false;
        hostInput.value = saveHostForSource(sourceIndex, hostInput.value);
    });

    document.addEventListener("keydown", handleKey);

    loadPrefs();
    registerKeys();
    updateUi();
    appendLog("就緒。開啟 Mac 或 Galaxy S24 即會自動連線。");
    startAutoScan();
}());
