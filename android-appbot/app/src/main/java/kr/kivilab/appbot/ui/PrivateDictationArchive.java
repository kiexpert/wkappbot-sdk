package kr.kivilab.appbot.ui;

import android.content.Context;
import android.database.Cursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteStatement;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** On-device storage for finalized text only. Call from an I/O worker, never from capture or UI callbacks. */
public final class PrivateDictationArchive implements AutoCloseable {
    public record Entry(String session, long sequence, long spokenAt, String original,
                        boolean eligible, String correction, long revision) {
        public String displayedText() { return correction == null ? original : correction; }
    }
    private static final String DB_NAME = "dictation-transcript-v1.db";
    private final SQLiteDatabase db;

    public static PrivateDictationArchive open(Context context) {
        return open(context, SQLiteDatabase.CREATE_IF_NECESSARY, true);
    }

    public static PrivateDictationArchive openExisting(Context context) {
        return file(context).isFile() ? open(context, SQLiteDatabase.OPEN_READWRITE, false) : null;
    }

    private static File file(Context context) {
        return new File(context.getApplicationContext().getNoBackupFilesDir(), DB_NAME);
    }

    private static PrivateDictationArchive open(Context context, int flags, boolean initialize) {
        var db = SQLiteDatabase.openDatabase(file(context).getAbsolutePath(), null, flags);
        try {
            if (initialize) {
                db.execSQL(DictationArchiveSql.CREATE);
                db.execSQL(DictationArchiveSql.ORDER_INDEX);
                db.execSQL(DictationArchiveSql.IME_INDEX);
            }
            return new PrivateDictationArchive(db);
        } catch (RuntimeException e) {
            db.close();
            throw e;
        }
    }

    private PrivateDictationArchive(SQLiteDatabase db) { this.db = db; }

    /** Read only bounded aggregate counts from the existing private archive. No database creation,
     * no text retrieval and no mutable archive handle escapes to the caller. */
    public record StatusCounts(int latest, int review, int ime, boolean created) {}
    public static StatusCounts statusCounts(Context context) {
        try {
            var f = file(context).toPath();
            if (Files.notExists(f, LinkOption.NOFOLLOW_LINKS)) return new StatusCounts(0,0,0,false);
            if (!Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
            try (SQLiteDatabase existing = SQLiteDatabase.openDatabase(f.toString(), null, SQLiteDatabase.OPEN_READONLY);
                 Cursor c = existing.rawQuery(DictationArchiveSql.STATUS_COUNTS, null)) {
                if (!c.moveToFirst()) return null;
                int latest = c.getInt(0), review = c.getInt(1), ime = c.getInt(2);
                if (latest < 0 || latest > 9 || review < 0 || review > latest || ime < 0 || ime > 9) return null;
                return new StatusCounts(latest,review,ime,true);
            }
        } catch (RuntimeException e) { return null; }
    }

    public boolean appendFinal(String session, long sequence, long time, String original, boolean eligible) {
        if (!validKey(session, sequence) || time < 0 || !validText(original)) return false;
        try (SQLiteStatement s = db.compileStatement(DictationArchiveSql.INSERT)) {
            s.bindString(1, session);
            s.bindLong(2, sequence);
            s.bindLong(3, time);
            s.bindString(4, original);
            s.bindLong(5, eligible ? 1 : 0);
            s.bindString(6, session);
            s.bindLong(7, sequence);
            return s.executeUpdateDelete() == 1;
        }
    }

    public boolean saveEdit(String session, long sequence, long revision, String replacement) {
        if (!validKey(session, sequence) || revision < 0 || !validText(replacement)) return false;
        try (SQLiteStatement s = db.compileStatement(DictationArchiveSql.EDIT)) {
            s.bindString(1, replacement);
            s.bindString(2, session);
            s.bindLong(3, sequence);
            s.bindLong(4, revision);
            s.bindString(5, replacement);
            return s.executeUpdateDelete() == 1;
        }
    }

    /** Owner explicitly confirmed the exact original visible in the local review dialog. */
    public boolean approveReviewed(String session, long sequence, long revision, String original) {
        if (!validKey(session, sequence) || revision < 0 || !validText(original)) return false;
        try (SQLiteStatement s = db.compileStatement(DictationArchiveSql.APPROVE)) {
            s.bindString(1, session);
            s.bindLong(2, sequence);
            s.bindLong(3, revision);
            s.bindString(4, original);
            return s.executeUpdateDelete() == 1;
        }
    }

    public List<Entry> recent(int limit) {
        return read(DictationArchiveSql.SELECT_RECENT, new String[]{String.valueOf(Math.max(1, Math.min(limit, 500)))});
    }
    public List<Entry> imeNine() { return read(DictationArchiveSql.SELECT_IME, null); }

    private List<Entry> read(String query, String[] args) {
        var result = new ArrayList<Entry>();
        try (Cursor c = db.rawQuery(query, args)) {
            while (c.moveToNext()) result.add(new Entry(c.getString(0),c.getLong(1),c.getLong(2),
                c.getString(3),c.getInt(4)!=0,c.isNull(5)?null:c.getString(5),c.getLong(6)));
        }
        return Collections.unmodifiableList(result);
    }

    /** Explicit local snapshot uses one transaction across every CursorWindow refill.
     * Never used by capture or CLI; the bounded consumer must not perform Git I/O. */
    public void forEachSnapshotEntry(java.util.function.Consumer<Entry> consumer) {
        db.beginTransactionNonExclusive();
        try {
            try (Cursor c = db.rawQuery(DictationArchiveSql.SELECT_SNAPSHOT, null)) {
                while (c.moveToNext()) consumer.accept(new Entry(c.getString(0),c.getLong(1),c.getLong(2),
                    c.getString(3),c.getInt(4)!=0,c.isNull(5)?null:c.getString(5),c.getLong(6)));
            }
            db.setTransactionSuccessful();
        } finally {
            db.endTransaction();
        }
    }

    public int deleteSession(String session) {
        if (!validKey(session, 0)) return 0;
        try (SQLiteStatement s = db.compileStatement(DictationArchiveSql.DELETE_SESSION)) {
            s.bindString(1, session);
            return s.executeUpdateDelete();
        }
    }

    private static boolean validKey(String session, long sequence) {
        return session != null && session.length() <= 160 && !session.trim().isEmpty() && sequence >= 0;
    }
    private static boolean validText(String text) {
        return text != null && text.length() <= 4000 && text.indexOf(0) < 0 &&
            text.codePoints().anyMatch(c -> !Character.isWhitespace(c) && !Character.isSpaceChar(c));
    }
    @Override public void close() { db.close(); }
}
