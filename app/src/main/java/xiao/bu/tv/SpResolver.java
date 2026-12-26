package xiao.bu.tv;

import android.net.Uri;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UnsupportedEncodingException;
import java.net.HttpURLConnection;
import java.net.URI;
import java.net.URLEncoder;
import java.net.URL;
import java.nio.charset.Charset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TimeZone;

/**
 * Stalker Portal (SP) 门户源解析器。
 *
 * 严格对齐极致 APK 脱壳版（com.player.jizhi，o5/d.java + v3/i.java）的加载流程：
 *   v3/i.k(url)        → 只保留 scheme://host:port，丢掉 /c 子路径（作为候选之一）
 *   o5/d.f()           → Cookie = "mac=<MAC>;stb_lang=en;timezone=<TZ>"（多模式兼容）
 *   o5/d.e()           → handshake 后把 token 放进 Authorization: Bearer
 *   o5/d.d()           → get_genres
 *   o5/d.b()           → get_all_channels
 *   q5/f.java:570      → create_link 换一次性播放链接
 *
 * 规模优化（vc361，用户反馈"有的账号几万个列表"）：
 * 解析阶段只拉 get_genres + get_all_channels 出列表，不再对每个频道 create_link
 * （几万频道 = 几万次请求，且 play_token 有时效，提前生成到切台时多已过期）。
 * 每个 localhost/ch/ 占位频道写成一个 sp:// 占位地址，携带 base/mac/cmd 上下文；
 * 分隔符用 "."（base64url 不含 "."），不能用 "|"——手机端地址校验把 "|" 当非法字符，
 * 会导致整批占位频道全部被判"格式错误"（vc362 修复）。
 * 切台播放时由 MainActivity 调 resolvePlayback() 现场 handshake + 单个 create_link。
 * 归一化成标准 M3U 回灌 PlaylistManager 现有 parse 链路 —— 下游零改动。
 */
final class SpResolver {
    private static final String TAG = "SpResolver";
    private static final Charset UTF8 = Charset.forName("UTF-8");
    private static final String SP_PREFIX = "sp://";
    private static final String SP_SEP = ".";
    private static final int CONNECT_TIMEOUT = 20000;
    // 实测慢面板 get_all_channels 可能超过 3 分钟；放宽到 5 分钟（300s）。
    private static final int READ_TIMEOUT = 300000;
    private static final int MAX_JSON_BYTES = 64 * 1024 * 1024;
    private static final String UA = "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 "
            + "(KHTML, like Gecko) Chrome/120.0 Safari/537.36";

    /** 一次尝试的上下文（base + mac + token + cookie 模式）。 */
    private static final class Ctx {
        String base;
        String mac;
        String token = "";
        int cookieMode; // 0=极致编码(mac;stb_lang;timezone URLEncoder), 1=原样, 2=mac;token
    }

    private SpResolver() {}

    /** 把 SP 门户源解析成 M3U 字节；失败抛 IOException 由上层走缓存回退。 */
    static byte[] resolve(String location, String mac) throws IOException {
        String full = normalizeBase(location);
        if (full.length() == 0) throw new IOException("SP 门户地址为空");
        if (mac == null || mac.trim().length() == 0)
            throw new IOException("SP MAC 为空");
        String deviceMac = mac.trim();

        List<String> bases = candidateBases(full);
        // 实测 liononono 面板只有 mac;token 可用，且完整路径优先；mac;token 提前避免无效组合空等超时
        int[] modes = {2, 1, 0}; // mac;token(验证有效) / 原样 / 极致编码
        StringBuilder diagnostics = new StringBuilder();
        IOException last = null;

        for (String base : bases) {
            for (int mode : modes) {
                Ctx ctx = new Ctx();
                ctx.base = base;
                ctx.mac = deviceMac;
                ctx.cookieMode = mode;
                try {
                    byte[] m3u = resolveWith(ctx);
                    if (m3u != null && m3u.length > 0) {
                        Log.i(TAG, "resolved via base=" + base + " mode=" + mode);
                        return m3u;
                    }
                } catch (IOException error) {
                    last = error;
                    if (diagnostics.length() < 400) {
                        if (diagnostics.length() > 0) diagnostics.append(" | ");
                        diagnostics.append(base).append("#").append(mode)
                                .append(":").append(shortMsg(error.getMessage()));
                    }
                }
            }
        }
        String detail = diagnostics.length() > 0 ? "（" + diagnostics + "）" : "";
        throw new IOException("SP 门户未返回频道数据，已尝试全部组合" + detail);
    }

    /**
     * 解析阶段：handshake → account_info/get_profile → genres → channels → M3U。
     * 只出列表、不做 create_link；localhost/ch/ 频道写成 sp:// 占位地址（切台时现场换）。
     */
    private static byte[] resolveWith(Ctx ctx) throws IOException {
        String portal = ctx.base + "/portal.php?";

        // 1) handshake：拿 token（{"js":{"token":"..."}}）
        String handshake = httpGet(portal + "type=stb&action=handshake", ctx);
        ctx.token = parseToken(handshake);
        if (ctx.token.length() == 0)
            throw new IOException("handshake 未拿到 token，原文：" + preview(handshake, 120));

        // 2) 账号检测（极致 o5/d.c）：account_info + get_profile，失败不致命
        String accountJson = "";
        String profile = "";
        try { accountJson = httpGet(portal + "type=account_info&action=get_main_info", ctx); } catch (IOException ignored) {}
        try { profile = httpGet(portal + "type=stb&action=get_profile", ctx); } catch (IOException ignored) {}

        // 3) 分组 + 频道
        String genresJson = httpGet(portal + "type=itv&action=get_genres", ctx);
        String channelsJson = httpGet(portal + "type=itv&action=get_all_channels", ctx);
        if (channelsJson.length() == 0) {
            String hint = profileHint(profile);
            if (hint.length() == 0) hint = profileHint(accountJson);
            throw new IOException("SP 频道返回空" + hint);
        }

        JSONArray channels = parseArray(channelsJson, "SP 频道");
        JSONArray genres = genresJson.length() > 0
                ? parseArray(genresJson, "SP 分组") : new JSONArray();

        Map<String, String> groupNames = new HashMap<String, String>();
        for (int i = 0; i < genres.length(); i++) {
            JSONObject item = genres.optJSONObject(i);
            if (item == null) continue;
            String id = item.optString("id", "");
            String title = item.optString("title", "");
            if (id.length() > 0 && title.length() > 0) groupNames.put(id, title);
        }

        // 出列表：零 create_link。localhost/ch/ 占位频道写成 sp:// 占位地址。
        // 解析阶段不做任何逐频道网络请求 —— 几万频道秒出，play_token 也不会过期。
        StringBuilder m3u = new StringBuilder(4096);
        m3u.append("#EXTM3U").append('\n');
        int count = 0;
        int pendingLinks = 0;
        for (int i = 0; i < channels.length(); i++) {
            JSONObject ch = channels.optJSONObject(i);
            if (ch == null) continue;
            String id = ch.optString("id", "");
            String name = ch.optString("name", "");
            if (id.length() == 0 && name.length() == 0) continue;
            String cmd = ch.optString("cmd", "");
            if (cmd.length() == 0 && ch.optString("url", "").length() == 0) continue;
            String genreId = ch.optString("tv_genre_id", "");
            String group = groupNames.get(genreId);
            if (group == null || group.length() == 0)
                group = ch.optString("tv_genre_title", "");
            if (group.length() == 0) group = "SP直播";

            String url = channelUrl(ch, ctx, id);
            if (SP_PREFIX.equalsIgnoreCase(url.substring(0, Math.min(5, url.length()))))
                pendingLinks++;
            String logo = ch.optString("logo", ch.optString("stream_icon", ""));
            m3u.append("#EXTINF:-1 tvg-id=\"").append(clean(id))
                    .append("\" tvg-logo=\"").append(clean(logo))
                    .append("\" group-title=\"").append(clean(group)).append("\",")
                    .append(clean(name)).append('\n');
            m3u.append(url).append('\n');
            count++;
        }
        if (count == 0)
            throw new IOException("SP 频道里没有可播项，原文开头：" + preview(channelsJson, 300));
        Log.i(TAG, "resolved " + count + " channels (" + pendingLinks
                + " need on-demand create_link) from " + ctx.base + " mode=" + ctx.cookieMode);
        return m3u.toString().getBytes(UTF8);
    }

    /**
     * 列表阶段的频道地址策略（零网络请求）：
     *  - cmd 里已是完整 http(s) 直链 → 直接用（无需 create_link）；
     *  - localhost/ch/ 占位符 → 生成 sp:// 占位地址，携带 base/mac/cmd，切台时现场 create_link；
     *  - 其它 → 规则拼 /stream/channelid/{id}?mac= 兜底。
     */
    private static String channelUrl(JSONObject ch, Ctx ctx, String id) {
        String cmd = ch.optString("cmd", "");
        String cleanCmd = cmd.replace("ffmpeg ", "").replace("auto ", "").trim();
        String fromCmd = firstHttpUrl(cleanCmd);
        if (fromCmd.length() > 0 && !isLocalChannelPlaceholder(fromCmd)) return fromCmd;

        String direct = firstHttpUrl(ch.optString("url", ch.optString("stream_url", "")));
        if (direct.length() > 0 && !isLocalChannelPlaceholder(direct)) return direct;

        if (isLocalChannelPlaceholder(cmd))
            return spPlaceholder(ctx, cmd.length() > 0 ? cmd : cleanCmd);

        return ctx.base + "/stream/channelid/" + Uri.encode(id) + "?mac=" + Uri.encode(ctx.mac);
    }

    private static boolean isLocalChannelPlaceholder(String value) {
        if (value == null) return false;
        String lower = value.toLowerCase(Locale.US);
        return lower.contains("localhost/ch/") || lower.contains("127.0.0.1/ch/");
    }

    // ---------------- sp:// 占位地址（切台时现场 create_link） ----------------

    /** 判断是否为 SP 待解析占位地址。 */
    static boolean isSpUrl(String url) {
        return url != null && url.toLowerCase(Locale.US).startsWith(SP_PREFIX);
    }

    /**
     * 编码 sp:// 占位地址：sp://<base64url(base)>.<base64url(mac)>.<base64url(cmd)>。
     * 用 base64url 避免 URL 里的 / ? & = 破坏 scheme 解析与 Uri 处理；
     * 分隔符用 "." 而不是 "|"——手机端 parsePlaylistOnPhone 的地址校验会把 "|" 判非法，
     * 导致整批占位频道被跳过（vc362 修复）。
     */
    private static String spPlaceholder(Ctx ctx, String cmd) {
        return SP_PREFIX + b64(ctx.base) + SP_SEP + b64(ctx.mac) + SP_SEP + b64(cmd);
    }

    private static String b64(String value) {
        try {
            byte[] bytes = value.getBytes("UTF-8");
            return android.util.Base64.encodeToString(bytes,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
        } catch (UnsupportedEncodingException error) {
            return "";
        }
    }

    private static String unb64(String value) {
        try {
            byte[] bytes = android.util.Base64.decode(value,
                    android.util.Base64.URL_SAFE | android.util.Base64.NO_WRAP);
            return new String(bytes, "UTF-8");
        } catch (Exception error) {
            return "";
        }
    }

    /**
     * 切台时现场解析：handshake 拿新 token → create_link 换真实一次性播放地址。
     * 由 MainActivity.resolveFallbackUrl() 在拿到 sp:// 频道时调用（后台线程）。
     *
     * @return 可直接交给播放器的 http(s) 地址
     */
    static String resolvePlayback(String spUrl) throws IOException {
        if (!isSpUrl(spUrl)) throw new IOException("不是 SP 占位地址");
        String payload = spUrl.substring(SP_PREFIX.length());
        // vc362 起分隔符改为 "."；兼容 vc361 旧缓存里的 "|" 占位地址。
        String[] parts = payload.indexOf('|') >= 0
                ? payload.split("\\|", -1) : payload.split("\\.", -1);
        if (parts.length < 3) throw new IOException("SP 占位地址格式错误");
        String base = unb64(parts[0]);
        String mac = unb64(parts[1]);
        String cmd = unb64(parts[2]);
        if (base.length() == 0 || cmd.length() == 0)
            throw new IOException("SP 占位地址内容损坏");

        // 只按原列表验证有效的 base；mac;token 优先，失败再试其它 cookie 模式
        String portal = base + "/portal.php?";
        StringBuilder diag = new StringBuilder();
        int[] modes = {2, 1, 0};
        for (int mode : modes) {
            Ctx ctx = new Ctx();
            ctx.base = base;
            ctx.mac = mac;
            ctx.cookieMode = mode;
            try {
                String handshake = httpGet(portal + "type=stb&action=handshake", ctx);
                ctx.token = parseToken(handshake);
                if (ctx.token.length() == 0) throw new IOException("handshake 未拿到 token");

                String createLink = portal + "type=itv&action=create_link"
                        + "&forced_storage=0&disable_ad=0&download=0&force_ch_link_check=0&cmd="
                        + Uri.encode(cmd);
                String body = httpGet(createLink, ctx);
                String link = parseLink(body);
                if (link.length() > 0) {
                    Log.i(TAG, "resolvePlayback ok mode=" + mode + " -> " + link);
                    return link;
                }
                throw new IOException("create_link 未返回地址");
            } catch (IOException error) {
                if (diag.length() > 0) diag.append(" | ");
                diag.append('#').append(mode).append(':').append(shortMsg(error.getMessage()));
            }
        }
        throw new IOException("SP 播放地址获取失败（" + diag + "）");
    }

    // ---------------- 网络与解析工具 ----------------

    /** 候选 base：用户填的完整路径优先，其次极致 i.k 的根（去掉 /c 子路径）。 */
    private static List<String> candidateBases(String full) {
        LinkedHashSet<String> set = new LinkedHashSet<String>();
        set.add(full);
        String root = rootOnly(full);
        if (root.length() > 0) set.add(root);
        return new ArrayList<String>(set);
    }

    /** 等价极致 v3/i.k：只保留 scheme://host[:port]，丢掉 path/query。 */
    private static String rootOnly(String url) {
        try {
            URI uri = new URI(url);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) return "";
            StringBuilder sb = new StringBuilder();
            sb.append(scheme).append("://").append(host);
            if (uri.getPort() != -1) sb.append(':').append(uri.getPort());
            return sb.toString();
        } catch (Exception ignored) {
            return "";
        }
    }

    /** 按模式构造 Cookie，并按极致做法在模式0下 URLEncoder 编码整个值。 */
    private static String buildCookie(Ctx ctx) {
        if (ctx.cookieMode == 0) {
            String raw = "mac=" + ctx.mac + ";stb_lang=en;timezone="
                    + TimeZone.getDefault().getID();
            try {
                return URLEncoder.encode(raw, "UTF-8");
            } catch (UnsupportedEncodingException ignored) {
                return raw;
            }
        }
        if (ctx.cookieMode == 1) {
            return "mac=" + ctx.mac + ";stb_lang=en;timezone="
                    + TimeZone.getDefault().getID();
        }
        return "mac=" + ctx.mac + (ctx.token.length() > 0 ? "; token=" + ctx.token : "");
    }

    private static String httpGet(String urlString, Ctx ctx) throws IOException {
        HttpURLConnection connection = NetworkClient.open(new URL(urlString));
        connection.setConnectTimeout(CONNECT_TIMEOUT);
        connection.setReadTimeout(READ_TIMEOUT);
        connection.setInstanceFollowRedirects(true);
        connection.setRequestProperty("User-Agent", UA);
        connection.setRequestProperty("Cookie", buildCookie(ctx));
        // 极致 o5/d.e：token 只放 Authorization: Bearer
        if (ctx.token.length() > 0)
            connection.setRequestProperty("Authorization", "Bearer " + ctx.token);
        try {
            int status = connection.getResponseCode();
            if (status < 200 || status >= 300)
                throw new IOException("SP 接口 HTTP " + status);
            InputStream input = connection.getInputStream();
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int total = 0;
            int read;
            while ((read = input.read(buffer)) > 0) {
                total += read;
                if (total > MAX_JSON_BYTES) throw new IOException("SP 门户响应过大");
                output.write(buffer, 0, read);
            }
            input.close();
            return new String(output.toByteArray(), UTF8).trim();
        } finally {
            connection.disconnect();
        }
    }

    /** 从 cmd（可能形如 "ffmpeg http://host/..."）中提取首个 http(s) URL。 */
    private static String firstHttpUrl(String value) {
        if (value == null) return "";
        int http = value.indexOf("http://");
        int https = value.indexOf("https://");
        int start = -1;
        if (http >= 0 && https >= 0) start = Math.min(http, https);
        else if (http >= 0) start = http;
        else if (https >= 0) start = https;
        if (start < 0) return "";
        int end = value.length();
        for (int i = start; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == ' ' || c == '\t' || c == '\r' || c == '\n' || c == '"' || c == '\'') {
                end = i;
                break;
            }
        }
        return value.substring(start, end).trim();
    }

    /** create_link 应答：{"js":{"cmd":"..."}} / 纯 URL / {"link":...}，取首个 http(s)。 */
    private static String parseLink(String body) {
        String text = body == null ? "" : body.trim();
        if (text.length() == 0) return "";
        if (text.startsWith("{")) {
            try {
                JSONObject obj = new JSONObject(text);
                JSONObject js = obj.optJSONObject("js");
                JSONObject src = js != null ? js : obj;
                String[] keys = {"cmd", "link", "url"};
                for (String key : keys) {
                    String url = firstHttpUrl(src.optString(key, ""));
                    if (url.length() > 0) return url;
                }
                if (js != null) {
                    java.util.Iterator<String> it = js.keys();
                    while (it.hasNext()) {
                        String url = firstHttpUrl(js.optString(it.next(), ""));
                        if (url.length() > 0) return url;
                    }
                }
            } catch (JSONException ignored) {
            }
        }
        return firstHttpUrl(text);
    }

    /** handshake 应答：{"js":{"token":"..."}}，或纯 token。 */
    private static String parseToken(String body) {
        String text = body == null ? "" : body.trim();
        if (text.length() == 0) return "";
        try {
            JSONObject obj = new JSONObject(text);
            JSONObject js = obj.optJSONObject("js");
            JSONObject src = js != null ? js : obj;
            String token = src.optString("token", "");
            if (token.length() > 0) return token;
        } catch (JSONException ignored) {
        }
        if (text.length() >= 2 && text.startsWith("\"") && text.endsWith("\""))
            return text.substring(1, text.length() - 1);
        if (text.length() > 200 || text.contains("{") || text.contains("\n")) return "";
        return text;
    }

    /** 兼容直接数组、{"js":[..]}、{"js":{"data":[..]}}、{"data":[..]} 几种返回。 */
    private static JSONArray parseArray(String json, String label) throws IOException {
        try {
            String text = json.trim();
            if (text.startsWith("[")) return new JSONArray(text);
            JSONObject obj = new JSONObject(text);
            JSONObject js = obj.optJSONObject("js");
            if (js != null) {
                JSONArray arr = firstArray(js);
                if (arr != null) return arr;
            }
            JSONArray arr = firstArray(obj);
            if (arr != null) return arr;
            throw new IOException(label + "数据格式不正确");
        } catch (JSONException error) {
            throw new IOException(label + "数据格式不正确：" + error.getMessage());
        }
    }

    private static JSONArray firstArray(JSONObject obj) {
        String[] keys = {"data", "js", "channels", "items", "result", "genres"};
        for (String key : keys) {
            JSONArray arr = obj.optJSONArray(key);
            if (arr != null) return arr;
        }
        return null;
    }

    /** 从 get_profile / account_info 里挑鉴权状态字段，便于定位"账号未开通"。 */
    private static String profileHint(String profile) {
        if (profile == null || profile.length() == 0) return "";
        try {
            JSONObject obj = new JSONObject(profile);
            JSONObject js = obj.optJSONObject("js");
            JSONObject src = js != null ? js : obj;
            StringBuilder hint = new StringBuilder();
            String[] keys = {"status", "blocked", "verified", "auth_access",
                    "expire_billing_date", "tariff_expired_date", "login", "phone"};
            for (String key : keys) {
                if (src.has(key)) {
                    if (hint.length() > 0) hint.append(" ");
                    hint.append(key).append('=').append(src.opt(key));
                }
            }
            return hint.length() > 0 ? "（" + hint + "）" : "";
        } catch (JSONException ignored) {
            return "";
        }
    }

    /** 去掉地址末尾斜杠并保证带 http(s) 协议头。 */
    private static String normalizeBase(String value) {
        String base = value == null ? "" : value.trim();
        if (base.length() == 0) return "";
        if (!base.startsWith("http://") && !base.startsWith("https://"))
            base = "http://" + base;
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return base;
    }

    private static String clean(String value) {
        if (value == null) return "";
        return value.replace("\r", "").replace("\n", "")
                .replace("\"", "").replace(",", " ").trim();
    }

    private static String preview(String text, int max) {
        if (text == null) return "(空)";
        String v = text.substring(0, Math.min(max, text.length()))
                .replace("\r", " ").replace("\n", " ");
        return v;
    }

    private static String shortMsg(String msg) {
        if (msg == null) return "?";
        return msg.length() > 60 ? msg.substring(0, 60) : msg;
    }
}
