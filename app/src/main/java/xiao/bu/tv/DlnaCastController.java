package xiao.bu.tv;

import android.content.Context;
import android.text.TextUtils;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Singleton orchestration for DLNA casting (this device -> smart TV).
 * Owns the discovered device, the active AVTransport control point and the
 * current cast state. All blocking work happens on the caller's thread; the
 * web-control bridge already dispatches control() off the UI thread.
 */
final class DlnaCastController {
    private static final DlnaCastController INSTANCE = new DlnaCastController();

    private volatile DlnaDevice selected;
    private volatile DlnaControlPoint control;
    private volatile String playingUrl = "";
    private volatile String playingTitle = "";
    /** True when the current session is served through the local cast relay. */
    private volatile boolean relayMode;
    /** Upstream actually feeding the relay (for re-arm on channel switch). */
    private volatile String relayUpstream = "";
    private volatile String relayHeaders = "";
    /** LAN IP handed to the TV; part of the pushed URL. */
    private volatile String relayLanIp = "";

    private DlnaCastController() { }

    static DlnaCastController get() {
        return INSTANCE;
    }

    /** Scan the LAN for MediaRenderers. Blocking (~5s). Returns a JSON array. */
    JSONArray scan(Context context) {
        List<DlnaDevice> devices = SsdpDiscovery.discover(context, 5000);
        JSONArray array = new JSONArray();
        for (int i = 0; i < devices.size(); i++) {
            DlnaDevice d = devices.get(i);
            JSONObject item = new JSONObject();
            try {
                item.put("uuid", d.uuid)
                        .put("name", d.friendlyName)
                        .put("model", d.modelName);

                // Attach a control point so a later cast by index can reuse it.
                item.put("_index", i);
                array.put(item);
            } catch (Throwable ignored) { }
        }
        // Keep the device list for index-based cast.
        synchronized (this) {
            lastDevices = devices;
        }
        return array;
    }

    private volatile List<DlnaDevice> lastDevices;

    /** Cast by device index from the last scan. */
    boolean cast(Context context, int index, String url, String title) throws Throwable {
        DlnaDevice device = null;
        synchronized (this) {
            if (lastDevices != null && index >= 0 && index < lastDevices.size()) {
                device = lastDevices.get(index);
            }
        }
        if (device == null) {
            // Empty/stale list: do a fresh scan and take the first renderer.
            scan(context);
            synchronized (this) {
                if (lastDevices != null && !lastDevices.isEmpty()) device = lastDevices.get(0);
            }
        }
        if (device == null || !device.valid()) {
            throw new IllegalStateException("未发现可用的智能电视，请确认同一局域网");
        }
        if (!isDlnaCastable(url)) {
            throw new IllegalStateException("当前频道源不支持投屏（需直链 HTTP/HLS）");
        }
        DlnaControlPoint point = new DlnaControlPoint(device);
        point.play(url, title);
        this.control = point;
        this.selected = device;
        this.playingUrl = url;
        this.playingTitle = title == null ? "" : title;
        this.relayMode = false;
        return true;
    }

    /**
     * Phase 2: cast ANY source through the local relay. The TV pulls a plain LAN
     * URL; the relay pulls the real upstream (P2P 9101 with no headers, or an
     * auth HTTP/HLS source with its Referer/UA/Cookie). Blocking — call off UI.
     *
     * @param upstreamUrl real URL to pull, or a 127.0.0.1:9101 relay URL
     * @param headers     IJK-style header block for auth sources, may be null
     * @param lanIp       this device's LAN IP reachable by the TV
     */
    boolean castViaRelay(Context context, int index, String upstreamUrl,
                         String headers, String lanIp, String title) throws Throwable {
        DlnaDevice device = resolveDevice(context, index);
        if (device == null || !device.valid()) {
            throw new IllegalStateException("未发现可用的智能电视，请确认同一局域网");
        }
        if (TextUtils.isEmpty(upstreamUrl)) {
            throw new IllegalStateException("当前频道没有可投屏的流地址");
        }
        if (TextUtils.isEmpty(lanIp)) {
            throw new IllegalStateException("无法获取局域网地址，请连接 WiFi 后重试");
        }
        CastRelay relay = CastRelay.get();
        relay.ensureStarted();
        relay.arm(upstreamUrl, headers);
        // Give the relay a moment to open the upstream before asking the TV to pull.
        relay.awaitFirstByte(2500L);

        String tvUrl = relay.tvUrl(lanIp) + "?r=" + System.currentTimeMillis();
        DlnaControlPoint point = new DlnaControlPoint(device);
        point.play(tvUrl, title);
        this.control = point;
        this.selected = device;
        this.playingUrl = upstreamUrl;
        this.playingTitle = title == null ? "" : title;
        this.relayMode = true;
        this.relayUpstream = upstreamUrl;
        this.relayHeaders = headers == null ? "" : headers;
        this.relayLanIp = lanIp;
        return true;
    }

    /**
     * Phase 2: re-point a live relay session at a new channel and re-Play on the
     * SAME TV with a fresh nonce. Returns false when no relay session is active.
     * Blocking — call off UI.
     */
    boolean recastViaRelay(String upstreamUrl, String headers, String title) throws Throwable {
        DlnaControlPoint point = control;
        if (!relayMode || point == null || TextUtils.isEmpty(upstreamUrl)) return false;
        CastRelay relay = CastRelay.get();
        relay.ensureStarted();
        relay.arm(upstreamUrl, headers);
        relay.awaitFirstByte(2500L);
        String tvUrl = relay.tvUrl(relayLanIp) + "?r=" + System.currentTimeMillis();
        point.play(tvUrl, title);
        this.playingUrl = upstreamUrl;
        this.playingTitle = title == null ? "" : title;
        this.relayUpstream = upstreamUrl;
        this.relayHeaders = headers == null ? "" : headers;
        return true;
    }

    /** Resolve a device by index from the last scan, scanning fresh if stale. */
    private DlnaDevice resolveDevice(Context context, int index) throws Throwable {
        synchronized (this) {
            if (lastDevices != null && index >= 0 && index < lastDevices.size()) {
                return lastDevices.get(index);
            }
        }
        scan(context);
        synchronized (this) {
            if (lastDevices != null && !lastDevices.isEmpty()) {
                return lastDevices.get(Math.max(0, Math.min(index, lastDevices.size() - 1)));
            }
        }
        return null;
    }

    /** Relative volume with an absolute round-trip: GetVolume then SetVolume. */
    int adjustVolume(int delta) throws Throwable {
        DlnaControlPoint point = control;
        if (point == null) return -1;
        int current = point.getVolume();
        if (current < 0) return -1; // renderer does not support GetVolume
        int next = Math.max(0, Math.min(100, current + delta));
        point.setVolume(next);
        return next;
    }

    boolean stop() {
        DlnaControlPoint point = control;
        if (point == null) return false;
        try { point.stop(); }
        catch (Throwable ignored) { }
        if (relayMode) {
            try { CastRelay.get().disarm(); }
            catch (Throwable ignored) { }
        }
        clear();
        return true;
    }

    // Relative volume needs a GetVolume round-trip; deferred to phase 2
    // to avoid assuming the TV's current absolute level.

    /** Lightweight, no network. Safe to call on the UI thread. */
    boolean isActive() {
        return control != null;
    }

    JSONObject state() {
        JSONObject out = new JSONObject();
        try {
            boolean active = control != null;
            String transport = active ? control.transportState() : "";
            int volume = -1;
            if (active && control != null) {
                try { volume = control.getVolume(); }
                catch (Throwable ignored) { }
            }
            out.put("active", active)
                    .put("device", selected == null ? "" : selected.friendlyName)
                    .put("url", playingUrl)
                    .put("title", playingTitle)
                    .put("transport", transport == null ? "" : transport)
                    .put("relay", relayMode)
                    .put("volume", volume);
        } catch (Throwable ignored) { }
        return out;
    }

    void clear() {
        control = null;
        selected = null;
        playingUrl = "";
        playingTitle = "";
        relayMode = false;
        relayUpstream = "";
        relayHeaders = "";
    }

    boolean isRelayMode() {
        return relayMode;
    }

    /** True when the URL can be handed straight to a TV (no local relay/private scheme). */
    static boolean isDlnaCastable(String url) {
        if (url == null) return false;
        String lower = url.toLowerCase(Locale.US).trim();
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) return false;
        // Local P2P relay / loopback / private proxy are not reachable by the TV.
        if (lower.contains("127.0.0.1") || lower.contains("localhost")) return false;
        // Need a media-ish path; skip pure config/api calls.
        return lower.contains(".m3u8") || lower.contains(".ts") || lower.contains(".mp4")
                || lower.contains(".mkv") || lower.contains(".avi") || lower.contains(".flv")
                || lower.contains(".mov") || lower.contains(".webm") || lower.contains("/live")
                || lower.contains("video") || lower.contains("stream");
    }
}
