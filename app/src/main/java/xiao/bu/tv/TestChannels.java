package xiao.bu.tv;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/**
 * 测试频道：输入 4 位数字密码 → 向 ntv_playlist.php 换取该密码对应的 txt 源。
 *
 * <p>服务端校验链：token（登录态）+ did（设备指纹）→ 密码 → playlists/test/&lt;密码&gt;.txt。
 * 拿到的频道只放进 {@link ChannelCatalog#setTransientGroups} 的内存层：
 * 不写 playlist_sources、不写频道缓存文件，所以软件一关就消失——
 * 这正是“密码换测试源”的意义，避免测试内容被离线存下来继续用。</p>
 *
 * <p>密码本身写进 SharedPreferences（management/test_channel_code），
 * 只用于下次打开对话框时回显与快速重试，不会自动拉取。</p>
 */
final class TestChannels {

    private static final String PREFS = "management";
    private static final String KEY_CODE = "test_channel_code";
    private static final String USER_AGENT = "kzb/1.5";
    private static final int CONNECT_TIMEOUT_MS = 10000;
    private static final int READ_TIMEOUT_MS = 20000;

    private TestChannels() {
    }

    static String code(Context context) {
        if (context == null) return "";
        return prefs(context).getString(KEY_CODE, "");
    }

    static boolean hasCode(Context context) {
        return code(context).length() == 4;
    }

    static void saveCode(Context context, String code) {
        if (context == null) return;
        prefs(context).edit().putString(KEY_CODE, code == null ? "" : code).apply();
    }

    static void clearCode(Context context) {
        if (context == null) return;
        prefs(context).edit().remove(KEY_CODE).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** 拉取结果：解析好的分组 + 给用户看的一句话。 */
    static final class Result {
        final ChannelCatalog.Group[] groups;
        final String message;

        Result(ChannelCatalog.Group[] groups, String message) {
            this.groups = groups;
            this.message = message;
        }

        int channelCount() {
            int count = 0;
            for (ChannelCatalog.Group group : groups) count += group.channels.length;
            return count;
        }
    }

    /**
     * 同步请求：必须在后台线程调用。
     *
     * @throws IOException 网络失败或服务端拒答，message 可直接展示给用户
     */
    static Result fetch(Context context, String code) throws IOException {
        String value = code == null ? "" : code.trim();
        if (!value.matches("\\d{4}")) throw new IOException("请输入 4 位数字密码");
        String token = ForumAuthManager.token(context);
        if (token.length() == 0) throw new IOException("请先登录后再使用测试频道");

        StringBuilder url = new StringBuilder(PlaylistManager.onlineSourceUrl());
        url.append("?code=").append(value);
        url.append("&token=").append(Uri.encode(token));
        String deviceId = DeviceIdentity.id(context);
        if (deviceId.length() > 0) url.append("&did=").append(Uri.encode(deviceId));
        String deviceInfo = DeviceIdentity.info(context);
        if (deviceInfo.length() > 0) url.append("&dinfo=").append(Uri.encode(deviceInfo));

        byte[] bytes = read(url.toString());
        String text = new String(bytes, StandardCharsets.UTF_8).trim();
        if (text.startsWith("{")) {
            // 服务端个别情况下会返回 JSON（例如 info=1 或错误包装），兼容一下
            try {
                JSONObject json = new JSONObject(text);
                if (json.has("ok") && !json.optBoolean("ok", false)) {
                    throw new IOException(json.optString("message", "测试密码验证失败"));
                }
                String url2 = json.optString("url", json.optString("playlist", ""));
                if (url2.length() > 0) {
                    bytes = read(url2);
                    text = new String(bytes, StandardCharsets.UTF_8).trim();
                }
            } catch (org.json.JSONException ignored) {
                // 不是合法 JSON：当作源正文继续走解析
            }
        }
        if (text.length() == 0) throw new IOException("测试源为空");

        ChannelCatalog.Group[] groups;
        try {
            groups = PlaylistManager.parseTransient(bytes);
        } catch (IOException error) {
            throw new IOException("测试源解析失败：" + error.getMessage());
        }
        int count = 0;
        for (ChannelCatalog.Group group : groups) count += group.channels.length;
        if (count == 0) throw new IOException("该测试密码没有可用频道");
        return new Result(groups, "已加载 " + count + " 个测试频道");
    }

    private static byte[] read(String address) throws IOException {
        HttpURLConnection connection = null;
        try {
            connection = NetworkClient.open(new URL(address));
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", USER_AGENT);
            connection.setRequestProperty("Accept", "text/plain,application/json,*/*");
            connection.setRequestProperty("Cache-Control", "no-cache");
            int status = connection.getResponseCode();
            InputStream input = status >= 400 ? connection.getErrorStream()
                    : connection.getInputStream();
            byte[] body = readAll(input);
            if (status >= 400) {
                String message = new String(body, StandardCharsets.UTF_8).trim();
                if (message.length() == 0) message = "HTTP " + status;
                // 服务端错误正文是中文说明，可直接展示
                throw new IOException(message);
            }
            return body;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    private static byte[] readAll(InputStream input) throws IOException {
        if (input == null) return new byte[0];
        try {
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toByteArray();
        } finally {
            try {
                input.close();
            } catch (IOException ignored) {
            }
        }
    }
}
