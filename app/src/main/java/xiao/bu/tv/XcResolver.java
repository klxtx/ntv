package xiao.bu.tv;

import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.Charset;

/**
 * Xtream Codes (XC) 面板源解析器。
 *
 * 面板根地址 + 账号 + 密码 → 拼成 get.php 订阅直链（对齐极致 APK 的做法），
 * 下载得到的 M3U 归一化后回灌 PlaylistManager 现有解析链路；
 * 若 get.php 不可用则回退 player_api.php 分类 + 直播流归一化。
 * 下游解析/入库/分组导航/收藏零改动。
 *
 * 面板地址示例：http://host:port  或  http://host:port/path
 * 账号/密码从 Source 的独立字段读取，避免拼进 location 时的转义问题。
 */
final class XcResolver {
    private static final String TAG = "XcResolver";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    // 订阅数据量很大、下载慢，连接与读取超时都放宽到 10 分钟
    private static final int CONNECT_TIMEOUT = 600000;
    private static final int READ_TIMEOUT = 600000;
    private static final int MAX_JSON_BYTES = 64 * 1024 * 1024;

    private XcResolver() {}

    /** 把 XC 面板源解析成 M3U 字节；失败抛 IOException 由上层走缓存回退。 */
    static byte[] resolve(String location, String username, String password) throws IOException {
        String base = normalizeBase(location);
        if (base.length() == 0) throw new IOException("XC 面板地址为空");

        // 订阅直链模式：location 本身就是完整 M3U 订阅地址（账号密码已含在 URL 里），
        // 先规范化参数（旧链接可能是 mhop=k8m 等错误参数），再直接下载。
        if (isSubscriptionLink(base)) {
            return resolveSubscription(normalizeSubscriptionUrl(base));
        }

        // 面板根地址模式：账号密码原样拼成 get.php 订阅直链去拉取。
        if (username == null || username.trim().length() == 0)
            throw new IOException("XC 账号为空");
        if (password == null || password.trim().length() == 0)
            throw new IOException("XC 密码为空");

        String user = Uri.encode(username.trim());
        String pass = Uri.encode(password.trim());
        String subscription = base + "/get.php?username=" + user + "&password=" + pass + "&type=m3u";
        try {
            return resolveSubscription(subscription);
        } catch (IOException subscriptionError) {
            // 兼容兜底：部分面板 get.php 不可用，回退 player_api.php 归一化。
            Log.w(TAG, "get.php failed (" + subscriptionError.getMessage() + "), fallback to player_api.php");
            return resolveByApi(base, user, pass);
        }
    }

    /** 直接下载 get.php 订阅链接返回的 M3U，回灌现有解析链路。 */
    private static byte[] resolveSubscription(String url) throws IOException {
        String m3u = httpGet(url);
        if (m3u.length() == 0 || m3u.indexOf("#EXTM3U") < 0)
            throw new IOException("XC 订阅链接未返回有效 M3U（请检查账号是否有效或链接是否过期）");
        // 诊断：统计有效频道行（#EXTINF 后的 http 地址行）。返回了头但 0 频道时，
        // 把原文前 400 字符回显到错误信息，便于定位服务端到底返回了什么。
        int urlLines = 0;
        String[] lines = m3u.split("\n");
        for (String line : lines) {
            String t = line.trim();
            if (t.length() > 0 && (t.startsWith("http://") || t.startsWith("https://"))) {
                urlLines++;
            }
        }
        Log.i(TAG, "resolved subscription " + m3u.length() + " chars, " + urlLines + " url lines from " + url);
        if (urlLines == 0) {
            int previewLen = Math.min(400, m3u.length());
            String preview = m3u.substring(0, previewLen).replace("\r", " ").replace("\n", " ");
            throw new IOException("XC 订阅返回 0 个频道，原文开头：" + preview);
        }
        return m3u.getBytes(UTF8);
    }

    /**
     * 规范化订阅链接：把 get.php?... 里的参数统一成 username/password/type=m3u，
     * 兼容用户之前填的 mhop=k8m 等错误参数版本。账号密码从原链接查询串里读取。
     */
    private static String normalizeSubscriptionUrl(String url) {
        try {
            Uri parsed = Uri.parse(url);
            String user = parsed.getQueryParameter("username");
            String pass = parsed.getQueryParameter("password");
            if (user == null || user.length() == 0 || pass == null || pass.length() == 0)
                return url;
            int q = url.indexOf('?');
            String origin = q > 0 ? url.substring(0, q) : url;
            if (!origin.toLowerCase().contains("get.php")) return url;
            return origin + "?username=" + Uri.encode(user) + "&password=" + Uri.encode(pass) + "&type=m3u";
        } catch (Exception ignored) {
            return url;
        }
    }

    /** 兜底：player_api.php 分类 + 直播流归一化成 M3U。 */
    private static byte[] resolveByApi(String base, String user, String pass) throws IOException {
        String api = base + "/player_api.php?username=" + user + "&password=" + pass + "&action=";

        String categoriesJson = httpGet(api + "get_live_categories");
        String streamsJson = httpGet(api + "get_live_streams");
        if (categoriesJson.length() == 0 || streamsJson.length() == 0)
            throw new IOException("XC 面板未返回有效数据");

        JSONArray categories;
        JSONArray streams;
        try {
            categories = new JSONArray(categoriesJson);
            streams = new JSONArray(streamsJson);
        } catch (JSONException error) {
            throw new IOException("XC 面板数据格式不正确：" + error.getMessage());
        }

        // category_id -> category_name
        java.util.Map<String, String> groupNames = new java.util.HashMap<String, String>();
        for (int i = 0; i < categories.length(); i++) {
            JSONObject item = categories.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("category_id", "");
            String name = item.optString("category_name", "");
            if (id.length() > 0 && name.length() > 0) groupNames.put(id, name);
        }

        StringBuilder m3u = new StringBuilder(4096);
        m3u.append("#EXTM3U").append('\n');
        int count = 0;
        for (int i = 0; i < streams.length(); i++) {
            JSONObject stream = streams.optJSONObject(i);
            if (stream == null) continue;
            String streamId = stream.optString("stream_id", "");
            String name = stream.optString("name", "");
            if (streamId.length() == 0 || name.length() == 0) continue;
            String categoryId = stream.optString("category_id", "");
            String group = groupNames.get(categoryId);
            if (group == null || group.length() == 0) group = "XC直播";
            String container = stream.optString("container_extension", "ts");
            if (container.length() == 0) container = "ts";
            String logo = stream.optString("stream_icon", "");
            String epgId = stream.optString("epg_channel_id", "");

            String url = base + "/live/" + user + "/" + pass + "/" + streamId + "." + container;
            m3u.append("#EXTINF:-1 tvg-id=\"").append(clean(epgId))
                    .append("\" tvg-logo=\"").append(clean(logo))
                    .append("\" group-title=\"").append(clean(group)).append("\",")
                    .append(clean(name)).append('\n');
            m3u.append(url).append('\n');
            count++;
        }
        if (count == 0) throw new IOException("XC 面板没有返回直播频道（请检查账号是否有效或是否过期）");
        Log.i(TAG, "resolved " + count + " channels from " + base);
        return m3u.toString().getBytes(UTF8);
    }

    /**
     * 判断是不是 XC 的 M3U 订阅直链（而非面板根地址）。
     * 典型：get.php?...  或  /live/...  或带 type=m3u/m3u8/m3u_plus 参数的链接。
     * 这类链接直接返回 M3U，账号密码已含在 URL 里，不要再拼 player_api.php。
     */
    private static boolean isSubscriptionLink(String url) {
        String lower = url.toLowerCase();
        if (lower.contains("get.php")) return true;
        if (lower.contains("player_api.php")) return false;
        if (lower.contains("type=m3u") || lower.contains("type=m3u8")
                || lower.contains("m3u_plus") || lower.contains("output=")) return true;
        // 带 username/password 查询参数且指向 .m3u/.m3u8 文件
        if (lower.contains("username=") && (lower.endsWith(".m3u") || lower.endsWith(".m3u8")))
            return true;
        return false;
    }

    /** 去掉地址末尾的斜杠，并保证带 http(s) 协议头。 */
    private static String normalizeBase(String value) {
        String base = value == null ? "" : value.trim();
        if (base.length() == 0) return "";
        if (!base.startsWith("http://") && !base.startsWith("https://"))
            base = "http://" + base;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base;
    }

    /** 清掉会破坏 M3U 行结构/EXTINF 属性的字符。 */
    private static String clean(String value) {
        if (value == null) return "";
        return value.replace("\r", "").replace("\n", "")
                .replace("\"", "").replace(",", " ").trim();
    }

    private static String httpGet(String urlString) throws IOException {
        HttpURLConnection connection = NetworkClient.open(new URL(urlString));
        connection.setConnectTimeout(CONNECT_TIMEOUT);
        connection.setReadTimeout(READ_TIMEOUT);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", "kzb/1.5");
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300)
                throw new IOException("XC 接口 HTTP " + status);
            InputStream input = connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) > 0) {
                total += read;
                if (total > MAX_JSON_BYTES) throw new IOException("XC 面板响应过大");
                output.write(buffer, 0, read);
            }
            input.close();
            return new String(output.toByteArray(), UTF8).trim();
        } finally {
            connection.disconnect();
        }
    }
}
