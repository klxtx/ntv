package xiao.bu.tv;

import android.content.Context;
import android.net.wifi.WifiManager;
import android.util.Log;

import org.xmlpull.v1.XmlPullParser;
import org.xmlpull.v1.XmlPullParserFactory;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URL;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * SSDP discovery of DLNA MediaRenderers on the LAN. Sends one M-SEARCH for
 * MediaRenderer:1, collects each device's LOCATION (description.xml URL), then
 * fetches that XML to extract the AVTransport SOAP control endpoint.
 *
 * <p>All work is done on the calling thread (must NOT be the UI thread).
 * A short-lived WifiManager MulticastLock is held only during discovery,
 * because some routers/ROMs drop multicast without it.
 */
final class SsdpDiscovery {
    private static final String TAG = "DlnaDiscovery";
    private static final String MCAST_ADDR = "239.255.255.250";
    private static final int MCAST_PORT = 1900;
    private static final String ST = "urn:schemas-upnp-org:device:MediaRenderer:1";
    private static final String AVTRANSPORT_TYPE =
            "urn:schemas-upnp-org:service:AVTransport:1";

    /** Discover renderers. Blocking; call from a worker thread. */
    static List<DlnaDevice> discover(Context context, int timeoutMs) {
        List<DlnaDevice> result = new ArrayList<DlnaDevice>();
        WifiManager.MulticastLock lock = acquireMulticast(context);
        DatagramSocket socket = null;
        try {
            socket = new DatagramSocket(null);
            socket.setReuseAddress(true);
            socket.bind(new InetSocketAddress(0));
            socket.setSoTimeout(1000);

            String request = "M-SEARCH * HTTP/1.1\r\n"
                    + "HOST: " + MCAST_ADDR + ":" + MCAST_PORT + "\r\n"
                    + "MAN: \"ssdp:discover\"\r\n"
                    + "MX: 2\r\n"
                    + "ST: " + ST + "\r\n"
                    + "\r\n";
            byte[] bytes = request.getBytes("UTF-8");
            // Send twice, a few hundred ms apart: first probe is often lost.
            InetAddress group = InetAddress.getByName(MCAST_ADDR);
            for (int i = 0; i < 2; i++) {
                socket.send(new DatagramPacket(bytes, bytes.length, group, MCAST_PORT));
                Thread.sleep(300);
            }

            long deadline = System.currentTimeMillis() + timeoutMs;
            Map<String, String> locations = new LinkedHashMap<String, String>();
            byte[] buf = new byte[2048];
            while (System.currentTimeMillis() < deadline) {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                try {
                    socket.receive(packet);
                } catch (java.net.SocketTimeoutException timeout) {
                    continue;
                }
                String message = new String(packet.getData(), packet.getOffset(),
                        packet.getLength(), "UTF-8");
                String location = header(message, "LOCATION");
                if (location == null) continue;
                String st = header(message, "ST");
                // Accept MediaRenderer and root devices; description parse filters further.
                if (st != null && st.toLowerCase(Locale.US).contains("mediarenderer")) {
                    locations.put(location, location);
                }
            }

            for (String location : locations.keySet()) {
                DlnaDevice device = parseDescription(location);
                if (device != null && device.valid()) result.add(device);
            }
            Log.i(TAG, "SSDP found " + result.size() + " renderer(s)");
        } catch (Throwable error) {
            Log.w(TAG, "SSDP discovery failed", error);
        } finally {
            if (socket != null) socket.close();
            releaseMulticast(lock);
        }
        return result;
    }

    private static WifiManager.MulticastLock acquireMulticast(Context context) {
        try {
            WifiManager wifi = (WifiManager) context.getApplicationContext()
                    .getSystemService(Context.WIFI_SERVICE);
            if (wifi == null) return null;
            WifiManager.MulticastLock lock = wifi.createMulticastLock("ntv-dlna-scan");
            lock.setReferenceCounted(true);
            lock.acquire();
            return lock;
        } catch (Throwable error) {
            Log.w(TAG, "MulticastLock unavailable", error);
            return null;
        }
    }

    private static void releaseMulticast(WifiManager.MulticastLock lock) {
        if (lock == null) return;
        try { if (lock.isHeld()) lock.release(); }
        catch (Throwable ignored) { }
    }

    /** Case-insensitive HTTP header extraction. */
    private static String header(String message, String name) {
        String[] lines = message.split("\r?\n");
        for (String line : lines) {
            int colon = line.indexOf(':');
            if (colon > 0 && line.substring(0, colon).trim().equalsIgnoreCase(name)) {
                return line.substring(colon + 1).trim();
            }
        }
        return null;
    }

    private static DlnaDevice parseDescription(String location) {
        HttpURLConnection connection = null;
        InputStream in = null;
        try {
            URL url = new URL(location);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(3000);
            connection.setReadTimeout(3000);
            connection.setRequestMethod("GET");
            in = new BufferedInputStream(connection.getInputStream());

            XmlPullParserFactory factory = XmlPullParserFactory.newInstance();
            factory.setNamespaceAware(false);
            XmlPullParser parser = factory.newPullParser();
            parser.setInput(in, "UTF-8");

            String friendlyName = "", modelName = "", uuid = "", controlPath = "";
            boolean inDevice = false;
            boolean inService = false;
            boolean inAvTransport = false;
            int event = parser.getEventType();
            while (event != XmlPullParser.END_DOCUMENT) {
                if (event == XmlPullParser.START_TAG) {
                    String tag = parser.getName();
                    if ("device".equals(tag)) inDevice = true;
                    else if ("service".equals(tag)) { inService = true; inAvTransport = false; }
                    if (inDevice && !inService && "friendlyName".equals(tag)) friendlyName = parser.nextText();
                    else if (inDevice && !inService && "modelName".equals(tag)) modelName = parser.nextText();
                    else if (inDevice && !inService && "UDN".equals(tag)) {
                        String udn = parser.nextText();
                        if (udn != null && udn.startsWith("uuid:")) uuid = udn.substring(5);
                    } else if (inService && "serviceType".equals(tag)) {
                        String text = parser.nextText();
                        if (text != null && text.trim().equalsIgnoreCase(AVTRANSPORT_TYPE)) {
                            inAvTransport = true;
                        }
                    } else if (inService && inAvTransport && "controlURL".equals(tag)) {
                        controlPath = parser.nextText();
                    }
                } else if (event == XmlPullParser.END_TAG) {
                    if ("service".equals(parser.getName())) { inService = false; inAvTransport = false; }
                    else if ("device".equals(parser.getName())) inDevice = false;
                }
                event = parser.next();
            }
            if (controlPath == null || controlPath.length() == 0) return null;
            String controlUrl = resolveUrl(location, controlPath.trim());
            return new DlnaDevice(uuid, friendlyName, modelName, controlUrl);
        } catch (Throwable error) {
            Log.w(TAG, "Parse description failed: " + location, error);
            return null;
        } finally {
            if (in != null) try { in.close(); } catch (Throwable ignored) { }
            if (connection != null) connection.disconnect();
        }
    }

    static String resolveUrl(String base, String relative) {
        try {
            return new URL(new URL(base), relative).toString();
        } catch (Throwable error) {
            return relative;
        }
    }
}
