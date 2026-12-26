package xiao.bu.tv;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.os.Process;
import android.util.Base64;
import android.util.Log;

import java.io.ByteArrayInputStream;
import java.security.MessageDigest;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.concurrent.TimeUnit;

/**
 * App 完整性防护（两个方案收敛在这里）：
 *
 * <p>方案1 「dex 自校验」：启动时校验自身签名证书 SHA-256 是否等于官方值。
 * 重打包/二次签名必然换证书，哈希对不上直接杀进程退出。Java 层用
 * PackageManager 校验，native 层再独立解析 base.apk 的签名块校验一次，
 * 两层都要过，避免只 hook  Java 一处就绕过。</p>
 *
     * <p>方案2 「远程签发」：导入清单时向后端请求带时间戳的 token，
     * native 层用硬编码 RSA 公钥验签（私钥只在后端）。token 格式
     * {@code base64(payload).base64(sig)}，payload =
     * {@code ts|nonce|scope|bodySha256}，签名绑定清单正文哈希，防替换。
     * 验签 + 时间窗 + 正文哈希都通过才允许导入。public key 不进 Java 堆。</p>
 */
public final class AppIntegrity {
    private static final String TAG = "AppIntegrity";

    /** 官方签名证书 SHA-256（小写 hex）。换签名发布时同步改这里 + native 的 kCertSha256。 */
    static final String OFFICIAL_CERT_SHA256 =
            "eae54bc55af282290f849edbb42794b47da59671709190933c22e001019f6ba3";

    /** token 允许的最大年龄；超过拒绝（防重放）。 */
    private static final long MAX_TOKEN_AGE_MS = TimeUnit.DAYS.toMillis(7);
    /** 允许服务端时钟比本机快的量（防本机时间被回拨）。 */
    private static final long CLOCK_SKEW_MS = TimeUnit.HOURS.toMillis(2);

    private static volatile boolean sNativeLoaded;
    private static volatile boolean sSignatureOk;

    private AppIntegrity() {
    }

    private static void loadNative() {
        if (sNativeLoaded) return;
        synchronized (AppIntegrity.class) {
            if (sNativeLoaded) return;
            try {
                System.loadLibrary("ntvsec");
                sNativeLoaded = true;
            } catch (Throwable error) {
                // not fatal here: Java-layer check still applies
                Log.w(TAG, "loadLibrary ntvsec failed", error);
            }
        }
    }

    /**
     * 启动时调用（Application.onCreate 最前面）。校验不过直接杀进程。
     * 返回 true 表示校验通过。
     */
    public static boolean enforceSignature(Context context) {
        boolean javaOk = checkSignatureJava(context);
        loadNative();
        boolean nativeOk = sNativeLoaded && nativeSignatureOk();
        sSignatureOk = javaOk && nativeOk;
        if (!sSignatureOk) {
            Log.e(TAG, "SIGNATURE MISMATCH java=" + javaOk + " native=" + nativeOk
                    + " — killing process");
            Process.killProcess(Process.myPid());
            System.exit(1);
        }
        return true;
    }

    public static boolean signatureOk() {
        return sSignatureOk;
    }

    /** 仅 Java 层校验，返回证书 SHA-256 是否等于官方值。 */
    private static boolean checkSignatureJava(Context context) {
        try {
            PackageManager pm = context.getPackageManager();
            PackageInfo info = pm.getPackageInfo(context.getPackageName(),
                    PackageManager.GET_SIGNING_CERTIFICATES);
            android.content.pm.SigningInfo signing = info.signingInfo;
            Signature[] chain = signing != null && signing.hasMultipleSigners()
                    ? signing.getApkContentsSigners()
                    : (signing != null ? signing.getSigningCertificateHistory()
                                       : info.signatures);
            if (chain == null || chain.length == 0) return false;
            // 任一签名匹配即通过（支持将来密钥轮换时双签过渡）。
            for (Signature sig : chain) {
                String sha = certSha256(sig);
                if (OFFICIAL_CERT_SHA256.equalsIgnoreCase(sha)) return true;
            }
            Log.e(TAG, "cert mismatch, got=" + certSha256(chain[0]));
            return false;
        } catch (Throwable error) {
            Log.e(TAG, "checkSignatureJava failed", error);
            // 拿不到签名信息：fail closed
            return false;
        }
    }

    private static String certSha256(Signature sig) throws Exception {
        byte[] der = sig.toByteArray();
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(der));
        byte[] digest = MessageDigest.getInstance("SHA-256").digest(cert.getEncoded());
        StringBuilder sb = new StringBuilder(64);
        for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
        return sb.toString();
    }

    // ---------------- 方案2：远程签发 token ----------------

    /**
     * 校验后端签发的 token。后台线程调用。
     *
     * @param token 后端返回的 {@code base64(payload).base64(sig)}
     * @param scope 期望的用途（如 "playlist"），必须与 payload 第 3 段一致
     * @return true=签名有效且在时间窗内
     */
    public static boolean verifyIssuedToken(String token, String scope, byte[] body) {
        if (token == null || token.length() == 0) return false;
        loadNative();
        if (!sNativeLoaded) {
            Log.e(TAG, "native verifier unavailable — reject token");
            return false;
        }
        long ts;
        String bodyHash;
        try {
            int dot = token.indexOf('.');
            if (dot <= 0) return false;
            byte[] payload = Base64.decode(token.substring(0, dot), Base64.NO_WRAP);
            String[] parts = new String(payload, "UTF-8").split("\\|", -1);
            if (parts.length < 4) return false;
            ts = Long.parseLong(parts[0]);
            if (!scope.equals(parts[2])) {
                Log.w(TAG, "token scope mismatch: " + parts[2] + " != " + scope);
                return false;
            }
            bodyHash = parts[3];
        } catch (Throwable error) {
            Log.w(TAG, "parse token payload failed", error);
            return false;
        }
        long now = System.currentTimeMillis();
        long tsMs = ts * 1000L;
        if (tsMs > now + CLOCK_SKEW_MS || now - tsMs > MAX_TOKEN_AGE_MS) {
            Log.w(TAG, "token outside time window ts=" + ts + " now=" + (now / 1000L));
            return false;
        }
        if (body != null && bodyHash.length() > 0) {
            try {
                byte[] digest = MessageDigest.getInstance("SHA-256").digest(body);
                StringBuilder sb = new StringBuilder(64);
                for (byte b : digest) sb.append(String.format("%02x", b & 0xff));
                if (!sb.toString().equalsIgnoreCase(bodyHash)) {
                    Log.w(TAG, "token body hash mismatch");
                    return false;
                }
            } catch (Throwable error) {
                Log.w(TAG, "body hash failed", error);
                return false;
            }
        }
        boolean ok = nativeVerifyToken(token);
        if (!ok) Log.w(TAG, "token signature invalid");
        return ok;
    }

    private static native boolean nativeSignatureOk();
    private static native boolean nativeVerifyToken(String token);
}
