package xiao.bu.tv;

import android.content.ContentValues;
import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;

import java.util.ArrayList;
import java.util.List;

/**
 * 点播观看历史，落在本地 SQLite（离线可用，换源/断网也能看到上次看到哪）。
 *
 * <p>以「PY 源 + vod_id」为唯一键：同一部片在同一个源里只保留一条记录，
 * 重复观看会覆盖进度并刷新时间。换源后是另一条记录，因为剧集/线路编号不通用。</p>
 */
final class VodHistoryStore extends SQLiteOpenHelper {

    static final class Entry {
        String sourceKey = "";
        String vodId = "";
        String vodName = "";
        String poster = "";
        String lineName = "";
        String episodeName = "";
        int lineIndex;
        int episodeIndex;
        int episodeCount;
        long positionMs;
        long durationMs;
        long updatedAt;
    }

    private static final String DB_NAME = "vod_history.db";
    private static final int DB_VERSION = 1;
    /** 全库总上限。 */
    private static final int MAX_ENTRIES = 200;
    /** 单个源（PY 线路）的上限：换源互不挤占。 */
    private static final int MAX_PER_SOURCE = 30;

    private static volatile VodHistoryStore instance;

    static VodHistoryStore of(Context context) {
        if (instance == null) {
            synchronized (VodHistoryStore.class) {
                if (instance == null) {
                    instance = new VodHistoryStore(context.getApplicationContext());
                }
            }
        }
        return instance;
    }

    private VodHistoryStore(Context context) {
        super(context, DB_NAME, null, DB_VERSION);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL("CREATE TABLE history ("
                + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
                + "source TEXT NOT NULL DEFAULT '',"
                + "vod_id TEXT NOT NULL DEFAULT '',"
                + "vod_name TEXT NOT NULL DEFAULT '',"
                + "poster TEXT NOT NULL DEFAULT '',"
                + "line_index INTEGER NOT NULL DEFAULT 0,"
                + "line_name TEXT NOT NULL DEFAULT '',"
                + "episode_index INTEGER NOT NULL DEFAULT 0,"
                + "episode_name TEXT NOT NULL DEFAULT '',"
                + "episode_count INTEGER NOT NULL DEFAULT 0,"
                + "position_ms INTEGER NOT NULL DEFAULT 0,"
                + "duration_ms INTEGER NOT NULL DEFAULT 0,"
                + "updated_at INTEGER NOT NULL DEFAULT 0,"
                + "UNIQUE(source, vod_id) ON CONFLICT REPLACE)");
        db.execSQL("CREATE INDEX history_updated ON history(updated_at DESC)");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // 目前只有 v1；以后加列时在这里做迁移，不重建表。
    }

    synchronized void save(Entry entry) {
        if (entry == null || entry.vodId.length() == 0) return;
        ContentValues values = new ContentValues();
        values.put("source", entry.sourceKey);
        values.put("vod_id", entry.vodId);
        values.put("vod_name", entry.vodName);
        values.put("poster", entry.poster);
        values.put("line_index", entry.lineIndex);
        values.put("line_name", entry.lineName);
        values.put("episode_index", entry.episodeIndex);
        values.put("episode_name", entry.episodeName);
        values.put("episode_count", entry.episodeCount);
        values.put("position_ms", Math.max(0L, entry.positionMs));
        values.put("duration_ms", Math.max(0L, entry.durationMs));
        values.put("updated_at", entry.updatedAt > 0 ? entry.updatedAt
                : System.currentTimeMillis());
        try {
            SQLiteDatabase db = getWritableDatabase();
            db.insertWithOnConflict("history", null, values,
                    SQLiteDatabase.CONFLICT_REPLACE);
            trim(db);
            trimSource(db, entry.sourceKey);
        } catch (RuntimeException error) {
            android.util.Log.w("VodHistoryStore", "save failed", error);
        }
    }

    /** 最近观看的记录，按最后观看时间倒序。 */
    synchronized List<Entry> recent(int limit) {
        return recent(null, limit);
    }

    /** 指定源（PY 线路）的最近观看记录；sourceKey 为空时退化为全库查询。 */
    synchronized List<Entry> recent(String sourceKey, int limit) {
        List<Entry> result = new ArrayList<Entry>();
        try {
            SQLiteDatabase db = getReadableDatabase();
            Cursor cursor;
            if (sourceKey == null || sourceKey.length() == 0) {
                cursor = db.query("history", null, null, null, null, null,
                        "updated_at DESC", String.valueOf(Math.max(1, limit)));
            } else {
                cursor = db.query("history", null, "source=?",
                        new String[] { sourceKey }, null, null,
                        "updated_at DESC", String.valueOf(Math.max(1, limit)));
            }
            try {
                while (cursor.moveToNext()) result.add(read(cursor));
            } finally {
                cursor.close();
            }
        } catch (RuntimeException error) {
            android.util.Log.w("VodHistoryStore", "recent failed", error);
        }
        return result;
    }

    synchronized Entry find(String sourceKey, String vodId) {
        if (vodId == null || vodId.length() == 0) return null;
        try {
            SQLiteDatabase db = getReadableDatabase();
            Cursor cursor = db.query("history", null, "source=? AND vod_id=?",
                    new String[] { sourceKey == null ? "" : sourceKey, vodId },
                    null, null, "updated_at DESC", "1");
            try {
                return cursor.moveToNext() ? read(cursor) : null;
            } finally {
                cursor.close();
            }
        } catch (RuntimeException error) {
            android.util.Log.w("VodHistoryStore", "find failed", error);
            return null;
        }
    }

    synchronized void remove(String sourceKey, String vodId) {
        try {
            getWritableDatabase().delete("history", "source=? AND vod_id=?",
                    new String[] { sourceKey == null ? "" : sourceKey,
                            vodId == null ? "" : vodId });
        } catch (RuntimeException error) {
            android.util.Log.w("VodHistoryStore", "remove failed", error);
        }
    }

    synchronized void clear() {
        try {
            getWritableDatabase().delete("history", null, null);
        } catch (RuntimeException error) {
            android.util.Log.w("VodHistoryStore", "clear failed", error);
        }
    }

    /** 清空指定源（PY 线路）的观看历史，其他源不受影响。 */
    synchronized void clearSource(String sourceKey) {
        try {
            getWritableDatabase().delete("history", "source=?",
                    new String[] { sourceKey == null ? "" : sourceKey });
        } catch (RuntimeException error) {
            android.util.Log.w("VodHistoryStore", "clearSource failed", error);
        }
    }

    private static void trim(SQLiteDatabase db) {
        db.execSQL("DELETE FROM history WHERE id NOT IN "
                + "(SELECT id FROM history ORDER BY updated_at DESC LIMIT " + MAX_ENTRIES + ")");
    }

    /** 单源上限：超出按 updated_at 淘汰最旧的，换源之间互不挤占。 */
    private static void trimSource(SQLiteDatabase db, String sourceKey) {
        if (sourceKey == null || sourceKey.length() == 0) return;
        db.execSQL("DELETE FROM history WHERE source=? AND id NOT IN "
                + "(SELECT id FROM history WHERE source=? ORDER BY updated_at DESC LIMIT "
                + MAX_PER_SOURCE + ")", new Object[] { sourceKey, sourceKey });
    }

    private static Entry read(Cursor cursor) {
        Entry entry = new Entry();
        entry.sourceKey = text(cursor, "source");
        entry.vodId = text(cursor, "vod_id");
        entry.vodName = text(cursor, "vod_name");
        entry.poster = text(cursor, "poster");
        entry.lineIndex = cursor.getInt(cursor.getColumnIndexOrThrow("line_index"));
        entry.lineName = text(cursor, "line_name");
        entry.episodeIndex = cursor.getInt(cursor.getColumnIndexOrThrow("episode_index"));
        entry.episodeName = text(cursor, "episode_name");
        entry.episodeCount = cursor.getInt(cursor.getColumnIndexOrThrow("episode_count"));
        entry.positionMs = cursor.getLong(cursor.getColumnIndexOrThrow("position_ms"));
        entry.durationMs = cursor.getLong(cursor.getColumnIndexOrThrow("duration_ms"));
        entry.updatedAt = cursor.getLong(cursor.getColumnIndexOrThrow("updated_at"));
        return entry;
    }

    private static String text(Cursor cursor, String column) {
        int index = cursor.getColumnIndexOrThrow(column);
        String value = cursor.isNull(index) ? "" : cursor.getString(index);
        return value == null ? "" : value;
    }
}
