package tw.mirrorcast.tv;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.MulticastSocket;
import java.net.NetworkInterface;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class DlnaClient {
    public static final class Device {
        public final String ip;
        public final String location;
        public final String name;
        public final String controlUrl;
        public final String serviceType;

        public Device(String ip, String location, String name, String controlUrl, String serviceType) {
            this.ip = ip;
            this.location = location;
            this.name = name;
            this.controlUrl = controlUrl;
            this.serviceType = serviceType;
        }
    }

    public static Device describeFromIp(String ip) throws Exception {
        String cleanIp = ip.trim();
        String loc = cleanIp.startsWith("http") ? cleanIp : ("http://" + cleanIp + ":9197/dmr");
        return describe(loc, cleanIp);
    }

    public static Device describe(String location, String fallbackIp) throws Exception {
        URL u = new URL(location);
        String xml = httpGet(u, 5000);
        String name = firstMatch(xml, "<friendlyName>([^<]*)</friendlyName>");
        if (name == null || name.trim().isEmpty()) name = fallbackIp;
        String base = u.getProtocol() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");

        Pattern svcPat = Pattern.compile("<service>(.*?)</service>", Pattern.DOTALL | Pattern.CASE_INSENSITIVE);
        Matcher m = svcPat.matcher(xml);
        while (m.find()) {
            String block = m.group(1);
            String stype = firstMatch(block, "<serviceType>([^<]*)</serviceType>");
            if (stype != null && stype.contains("AVTransport")) {
                String ctrl = firstMatch(block, "<controlURL>([^<]*)</controlURL>");
                if (ctrl != null) {
                    ctrl = ctrl.trim();
                    if (!ctrl.toLowerCase().startsWith("http")) {
                        ctrl = base + (ctrl.startsWith("/") ? ctrl : "/" + ctrl);
                    }
                    return new Device(u.getHost(), location, name.trim(), ctrl, stype.trim());
                }
            }
        }
        throw new Exception(name + " 未提供 AVTransport 服務");
    }

    public static List<Device> discover(int timeoutMs) {
        Map<String, String> found = new LinkedHashMap<>();
        String msg = "M-SEARCH * HTTP/1.1\r\n"
                + "HOST: 239.255.255.250:1900\r\n"
                + "MAN: \"ssdp:discover\"\r\n"
                + "MX: 2\r\n"
                + "ST: urn:schemas-upnp-org:device:MediaRenderer:1\r\n\r\n";
        byte[] payload = msg.getBytes(StandardCharsets.UTF_8);

        MulticastSocket sock = null;
        try {
            sock = new MulticastSocket(null);
            sock.setReuseAddress(true);
            sock.bind(new InetSocketAddress(0));
            sock.setSoTimeout(700);
            InetAddress group = InetAddress.getByName("239.255.255.250");

            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            if (ifaces != null) {
                for (NetworkInterface ni : Collections.list(ifaces)) {
                    if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                    boolean hasV4 = false;
                    for (InetAddress a : Collections.list(ni.getInetAddresses())) {
                        if (a instanceof Inet4Address) { hasV4 = true; break; }
                    }
                    if (!hasV4) continue;
                    try {
                        sock.setNetworkInterface(ni);
                        sock.send(new DatagramPacket(payload, payload.length, group, 1900));
                    } catch (Exception ignored) { }
                }
            }

            long deadline = System.currentTimeMillis() + timeoutMs;
            byte[] buf = new byte[4096];
            while (System.currentTimeMillis() < deadline) {
                try {
                    DatagramPacket pkt = new DatagramPacket(buf, buf.length);
                    sock.receive(pkt);
                    String text = new String(pkt.getData(), 0, pkt.getLength(), StandardCharsets.UTF_8);
                    String loc = firstMatch(text, "(?im)^LOCATION:\\s*(\\S+)");
                    if (loc != null && !found.containsKey(loc)) {
                        found.put(loc, pkt.getAddress().getHostAddress());
                    }
                } catch (Exception ignored) { }
            }
        } catch (Exception ignored) {
        } finally {
            if (sock != null) sock.close();
        }

        List<Device> out = new ArrayList<>();
        for (Map.Entry<String, String> e : found.entrySet()) {
            try {
                out.add(describe(e.getKey(), e.getValue()));
            } catch (Exception ignored) { }
        }
        return out;
    }

    public static void play(Device dev, String streamUrl, String title, long fakeSize, String duration, String dlnaFlags) throws Exception {
        String mime = "video/vnd.dlna.mpeg-tts";
        String didl = "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\"><dc:title>" + xmlEsc(title) + "</dc:title>"
                + "<upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"http-get:*:" + mime + ":" + dlnaFlags + "\" size=\"" + fakeSize
                + "\" duration=\"" + duration + "\">" + xmlEsc(streamUrl) + "</res></item></DIDL-Lite>";
        try { soap(dev, "Stop", ""); } catch (Exception ignored) { }
        Thread.sleep(700);
        soap(dev, "SetAVTransportURI",
                "<CurrentURI>" + xmlEsc(streamUrl) + "</CurrentURI>"
                        + "<CurrentURIMetaData>" + xmlEsc(didl) + "</CurrentURIMetaData>");
        soap(dev, "Play", "<Speed>1</Speed>");
    }

    public static void stop(Device dev) {
        try { soap(dev, "Stop", ""); } catch (Exception ignored) { }
    }

    public static String transportState(Device dev) {
        try {
            String xml = soap(dev, "GetTransportInfo", "");
            String st = firstMatch(xml, "<CurrentTransportState>([^<]*)</CurrentTransportState>");
            return st != null ? st : "?";
        } catch (Exception e) {
            return "?";
        }
    }

    public static String localIpTowards(String peerIp) {
        try (DatagramSocket s = new DatagramSocket()) {
            s.connect(InetAddress.getByName(peerIp), 9);
            InetAddress addr = s.getLocalAddress();
            if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                return addr.getHostAddress();
            }
        } catch (Exception ignored) { }
        try {
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Exception ignored) { }
        return "127.0.0.1";
    }

    private static String soap(Device dev, String action, String body) throws Exception {
        String env = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                + "<s:Body><u:" + action + " xmlns:u=\"" + dev.serviceType + "\">"
                + "<InstanceID>0</InstanceID>" + body + "</u:" + action + "></s:Body></s:Envelope>";
        HttpURLConnection conn = (HttpURLConnection) new URL(dev.controlUrl).openConnection();
        conn.setConnectTimeout(6000);
        conn.setReadTimeout(8000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
        conn.setRequestProperty("SOAPAction", "\"" + dev.serviceType + "#" + action + "\"");
        conn.setRequestProperty("User-Agent", "MirrorCast-Android/1.0");
        byte[] reqBytes = env.getBytes(StandardCharsets.UTF_8);
        conn.setFixedLengthStreamingMode(reqBytes.length);
        try (OutputStream os = conn.getOutputStream()) {
            os.write(reqBytes);
        }
        int code = conn.getResponseCode();
        InputStream is = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
        String resp = readAll(is);
        conn.disconnect();
        if (code >= 400) {
            String errCode = firstMatch(resp, "<errorCode>(\\d+)</errorCode>");
            throw new Exception("電視拒絕 " + action + "（HTTP " + code + (errCode != null ? " / UPnP " + errCode : "") + "）");
        }
        return resp;
    }

    private static String httpGet(URL url, int timeoutMs) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) url.openConnection();
        conn.setConnectTimeout(timeoutMs);
        conn.setReadTimeout(timeoutMs);
        conn.setRequestProperty("User-Agent", "MirrorCast-Android/1.0");
        String body = readAll(conn.getInputStream());
        conn.disconnect();
        return body;
    }

    private static String readAll(InputStream is) throws Exception {
        if (is == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader br = new BufferedReader(new InputStreamReader(is, StandardCharsets.UTF_8))) {
            String line;
            while ((line = br.readLine()) != null) sb.append(line).append('\n');
        }
        return sb.toString();
    }

    private static String firstMatch(String text, String pattern) {
        if (text == null) return null;
        Matcher m = Pattern.compile(pattern, Pattern.CASE_INSENSITIVE | Pattern.DOTALL).matcher(text);
        return m.find() ? m.group(1) : null;
    }

    private static String xmlEsc(String s) {
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;");
    }
}
