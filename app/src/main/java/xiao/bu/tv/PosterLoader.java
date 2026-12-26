package xiao.bu.tv;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.Response;
import okhttp3.ResponseBody;

/**
 * 点播海报加载：内存 LruCache + 磁盘缓存 + 4 线程下载。
 *
 * <p>海报是网格里最显眼的元素，必须「先返回缓存、再后台补图」，否则焦点一动就闪白。
 * 图片按卡片宽度做 inSampleSize 解码，避免一部剧 20 张 500px 大图把堆撑爆。</p>
 */
final class PosterLoader {

    interface Callback {
        void loaded(Bitmap bitmap);
    }

    private static final int MAX_MEMORY_BYTES = 24 * 1024 * 1024;
    private static final long MAX_DISK_BYTES = 96L * 1024 * 1024;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final OkHttpClient CLIENT = new OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .build();

    private static PosterLoader instance;

    private final LruCache<String, Bitmap> memory =
            new LruCache<String, Bitmap>(MAX_MEMORY_BYTES) {
                @Override
                protected int sizeOf(String key, Bitmap value) {
                    return value.getRowBytes() * value.getHeight();
                }
            };
    private final ThreadPoolExecutor pool;
    private final File diskDir;

    private PosterLoader(Context context) {
        File base = new File(context.getApplicationContext().getCacheDir(), "pyvod-poster");
        if (!base.isDirectory()) base.mkdirs();
        diskDir = base;
        pool = new ThreadPoolExecutor(4, 4, 15L, TimeUnit.SECONDS,
                new LinkedBlockingQueue<Runnable>(), task -> {
                    Thread thread = new Thread(task, "pyvod-poster");
                    thread.setPriority(Thread.NORM_PRIORITY - 1);
                    return thread;
                });
        pool.allowCoreThreadTimeOut(true);
    }

    static synchronized PosterLoader of(Context context) {
        if (instance == null) instance = new PosterLoader(context);
        return instance;
    }

    /** 立刻返回内存里的图，没有就返回 null（网格滚动时先占位，不阻塞）。 */
    static Bitmap peek(String url) {
        PosterLoader loader = instance;
        if (loader == null || url == null || url.length() == 0) return null;
        return loader.memory.get(url);
    }

    /** 异步加载：命中内存立即回调，否则排队下载。targetWidth 只用于降采样。 */
    void load(final String url, final int targetWidth, final Callback callback) {
        if (url == null || url.length() == 0) return;
        Bitmap cached = memory.get(url);
        if (cached != null) {
            callback.loaded(cached);
            return;
        }
        pool.execute(() -> {
            if (Thread.currentThread().isInterrupted()) return;
            Bitmap bitmap = readFromDisk(url, targetWidth);
            if (bitmap == null) bitmap = download(url, targetWidth);
            if (bitmap == null) return;
            memory.put(url, bitmap);
            final Bitmap result = bitmap;
            MAIN.post(() -> callback.loaded(result));
        });
    }

    /** 预取（网格当前行左右各一张），失败静默。 */
    void prefetch(String url, int targetWidth) {
        if (url == null || url.length() == 0 || memory.get(url) != null) return;
        load(url, targetWidth, bitmap -> {
        });
    }

    private Bitmap download(String url, int targetWidth) {
        Response response = null;
        try {
            Request request = new Request.Builder().url(url)
                    .header("User-Agent", "kzb/1.5")
                    .header("Accept", "image/*,*/*")
                    .build();
            response = CLIENT.newCall(request).execute();
            if (!response.isSuccessful()) return null;
            ResponseBody body = response.body();
            if (body == null) return null;
            byte[] data = readAll(body.contentLength() > 0
                    ? (int) Math.min(body.contentLength(), 4 * 1024 * 1024) : 65536,
                    body.byteStream());
            Bitmap bitmap = decode(data, targetWidth);
            if (bitmap != null) writeDisk(url, data);
            return bitmap;
        } catch (Exception ignored) {
            return null;
        } finally {
            if (response != null) response.close();
        }
    }

    private Bitmap readFromDisk(String url, int targetWidth) {
        File file = diskFile(url);
        if (file == null || !file.isFile() || file.length() == 0) return null;
        try {
            byte[] data = readAll((int) file.length(), new java.io.FileInputStream(file));
            return decode(data, targetWidth);
        } catch (Exception ignored) {
            return null;
        }
    }

    private void writeDisk(String url, byte[] data) {
        File file = diskFile(url);
        if (file == null) return;
        FileOutputStream output = null;
        try {
            output = new FileOutputStream(file, false);
            output.write(data);
            output.flush();
        } catch (Exception ignored) {
        } finally {
            if (output != null) try {
                output.close();
            } catch (Exception ignored) {
            }
        }
        trimDisk();
    }

    private void trimDisk() {
        try {
            File[] files = diskDir.listFiles();
            if (files == null) return;
            long total = 0;
            for (File file : files) total += file.length();
            if (total <= MAX_DISK_BYTES) return;
            // 文件系统顺序不可靠，按最后修改时间从旧到新删
            java.util.Arrays.sort(files, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (File file : files) {
                if (total <= MAX_DISK_BYTES) break;
                long length = file.length();
                if (file.delete()) total -= length;
            }
        } catch (Exception ignored) {
        }
    }

    private File diskFile(String url) {
        try {
            MessageDigest md = MessageDigest.getInstance("MD5");
            byte[] digest = md.digest(url.getBytes("UTF-8"));
            StringBuilder name = new StringBuilder();
            for (byte b : digest) name.append(String.format("%02x", b));
            return new File(diskDir, name.toString());
        } catch (Exception error) {
            return null;
        }
    }

    private static Bitmap decode(byte[] data, int targetWidth) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            int width = bounds.outWidth;
            if (width <= 0) return null;
            int sample = 1;
            int limit = Math.max(120, targetWidth);
            while (width / (sample * 2) >= limit) sample *= 2;
            BitmapFactory.Options options = new BitmapFactory.Options();
            options.inSampleSize = sample;
            options.inPreferredConfig = Bitmap.Config.RGB_565;
            return BitmapFactory.decodeByteArray(data, 0, data.length, options);
        } catch (Throwable error) {
            return null;
        }
    }

    private static byte[] readAll(int hint, InputStream input) throws Exception {
        java.io.ByteArrayOutputStream output =
                new java.io.ByteArrayOutputStream(Math.max(8192, Math.min(hint, 4 * 1024 * 1024)));
        try {
            byte[] buffer = new byte[16384];
            int read;
            while ((read = input.read(buffer)) != -1) output.write(buffer, 0, read);
            return output.toByteArray();
        } finally {
            try {
                input.close();
            } catch (Exception ignored) {
            }
        }
    }

    static void trimMemory() {
        PosterLoader loader = instance;
        if (loader == null) return;
        loader.memory.evictAll();
    }
}
