package xiao.bu.tv;

import android.util.Log;

import java.io.BufferedInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/**
 * Minimal UPnP AVTransport ControlPoint. Pushes a media URL to a DLNA
 * MediaRenderer (smart TV) with SetAVTransportURI + Play, and exposes the
 * transport controls used by the cast UI (stop / volume / status).
 *
 * <p>Everything is synchronous; callers must run these methods off the UI
 * thread. No new library dependency: plain HttpURLConnection + string SOAP.
 */
final class DlnaControlPoint {
    private static final String TAG = "DlnaControlPoint";
    private static final String AVT = "urn:schemas-upnp-org:service:AVTransport:1";
    private static final int TIMEOUT = 5000;

    private final DlnaDevice device;

    DlnaControlPoint(DlnaDevice device) {
        this.device = device;
    }

    DlnaDevice device() {
        return device;
    }

    /** Push the URL and start playback. Returns true on SOAP success for both calls. */
    boolean play(String mediaUrl, String title) throws DlnaException {
        String meta = didl(mediaUrl, title);
        soap("SetAVTransportURI", setUriXml(mediaUrl, meta));
        soap("Play", playXml());
        Log.i(TAG, "DLNA play -> " + device.friendlyName + " : " + mediaUrl);
        return true;
    }

    boolean stop() throws DlnaException {
        soap("Stop", simpleXml("Stop"));
        return true;
    }

    boolean pause() throws DlnaException {
        soap("Pause", simpleXml("Pause"));
        return true;
    }

    /** 0-100 volume, clamped. */
    boolean setVolume(int volume) throws DlnaException {
        if (volume < 0) volume = 0;
        if (volume > 100) volume = 100;
        soap("SetVolume", simpleXml("SetVolume",
                "<InstanceID>0</InstanceID>",
                "<Channel>Master</Channel>",
                "<DesiredVolume>" + volume + "</DesiredVolume>"));
        return true;
    }

    /** Current 0-100 volume, or -1 if unsupported/unavailable. */
    int getVolume() throws DlnaException {
        String body = soap("GetVolume", simpleXml("GetVolume",
                "<Channel>Master</Channel>"));
        String value = tagValue(body, "CurrentVolume");
        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** Returns "PLAYING" / "PAUSED_PLAYBACK" / "STOPPED" / "NO_MEDIA" / "" on error. */
    String transportState() {
        try {
            String body = soap("GetTransportInfo", simpleXml("GetTransportInfo"));
            return tagValue(body, "CurrentTransportState");
        } catch (DlnaException error) {
            Log.w(TAG, "GetTransportInfo failed", error);
            return "";
        }
    }

    private String soap(String action, String body) throws DlnaException {
        HttpURLConnection connection = null;
        try {
            URL url = new URL(device.controlUrl);
            connection = (HttpURLConnection) url.openConnection();
            connection.setConnectTimeout(TIMEOUT);
            connection.setReadTimeout(TIMEOUT);
            connection.setRequestMethod("POST");
            connection.setDoOutput(true);
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"");
            connection.setRequestProperty("SOAPACTION", "\"" + AVT + "#" + action + "\"");
            connection.setRequestProperty("Connection", "close");

            String envelope = "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<s:Envelope xmlns:s=\"http://schemas.xmlsoap.org/soap/envelope/\" "
                    + "s:encodingStyle=\"http://schemas.xmlsoap.org/soap/encoding/\">"
                    + "<s:Body>" + body + "</s:Body></s:Envelope>";
            byte[] bytes = envelope.getBytes("UTF-8");
            connection.setFixedLengthStreamingMode(bytes.length);
            OutputStream out = connection.getOutputStream();
            try { out.write(bytes); out.flush(); }
            finally { out.close(); }

            int code = connection.getResponseCode();
            String response = readAll(connection);
            if (code < 200 || code >= 300) {
                throw new DlnaException("SOAP " + action + " HTTP " + code);
            }
            if (response.contains("<s:Fault>") || response.contains("UPnPError")) {
                String detail = tagValue(response, "errorDescription");
                throw new DlnaException("SOAP " + action + " fault: " + detail);
            }
            return response;
        } catch (DlnaException error) {
            throw error;
        } catch (Throwable error) {
            throw new DlnaException("SOAP " + action + " failed: " + error.getMessage(), error);
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static String readAll(HttpURLConnection connection) {
        InputStream in = connection.getErrorStream();
        if (in == null) {
            try { in = connection.getInputStream(); }
            catch (Throwable ignored) { return ""; }
        }
        StringBuilder sb = new StringBuilder();
        BufferedInputStream buffered = new BufferedInputStream(in);
        byte[] buf = new byte[4096];
        try {
            int n;
            while ((n = buffered.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
        } catch (Throwable ignored) { }
        finally { try { buffered.close(); } catch (Throwable ignored) { } }
        return sb.toString();
    }

    private static String setUriXml(String url, String meta) {
        return "<u:SetAVTransportURI xmlns:u=\"" + AVT + "\">"
                + "<InstanceID>0</InstanceID>"
                + "<CurrentURI>" + escape(url) + "</CurrentURI>"
                + "<CurrentURIMetaData>" + escape(meta) + "</CurrentURIMetaData>"
                + "</u:SetAVTransportURI>";
    }

    private static String playXml() {
        return "<u:Play xmlns:u=\"" + AVT + "\">"
                + "<InstanceID>0</InstanceID><Speed>1</Speed>"
                + "</u:Play>";
    }

    private static String simpleXml(String action) {
        return "<u:" + action + " xmlns:u=\"" + AVT + "\">"
                + "<InstanceID>0</InstanceID>"
                + "</u:" + action + ">";
    }

    private static String simpleXml(String action, String... args) {
        StringBuilder sb = new StringBuilder();
        sb.append("<u:").append(action).append(" xmlns:u=\"").append(AVT).append("\">");
        for (String arg : args) sb.append(arg);
        sb.append("</u:").append(action).append(">");
        return sb.toString();
    }

    /** DIDL-Lite metadata. Needed by many TVs to actually start playback. */
    private static String didl(String url, String title) {
        String safeTitle = escape(title == null || title.length() == 0 ? "直播" : title);
        String protocol = protocolInfo(url);
        return "<DIDL-Lite xmlns=\"urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/\" "
                + "xmlns:dc=\"http://purl.org/dc/elements/1.1/\" "
                + "xmlns:upnp=\"urn:schemas-upnp-org:metadata-1-0/upnp/\">"
                + "<item id=\"0\" parentID=\"-1\" restricted=\"1\">"
                + "<dc:title>" + safeTitle + "</dc:title>"
                + "<upnp:class>object.item.videoItem</upnp:class>"
                + "<res protocolInfo=\"" + protocol + "\">" + escape(url) + "</res>"
                + "</item></DIDL-Lite>";
    }

    private static String protocolInfo(String url) {
        if (url == null) return "http-get:*:video/mp4:*";
        String lower = url.toLowerCase();
        if (lower.contains(".m3u8")) return "http-get:*:application/vnd.apple.mpegurl:*";
        if (lower.contains(".ts")) return "http-get:*:video/mp2t:*";
        return "http-get:*:video/mp4:*";
    }

    private static String tagValue(String xml, String tag) {
        if (xml == null) return "";
        int start = xml.indexOf("<" + tag + ">");
        if (start < 0) start = xml.indexOf("<" + tag + " ");
        if (start < 0) return "";
        int gt = xml.indexOf('>', start);
        int end = xml.indexOf("</" + tag + ">", gt);
        if (gt < 0 || end < 0) return "";
        return xml.substring(gt + 1, end).trim();
    }

    private static String escape(String text) {
        if (text == null) return "";
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
                .replace("\"", "&quot;").replace("'", "&apos;");
    }

    static final class DlnaException extends Exception {
        DlnaException(String message) { super(message); }
        DlnaException(String message, Throwable cause) { super(message, cause); }
    }
}
