package kr.kivilab.appbot.ui;

import android.content.Context;
import android.database.Cursor;
import android.os.CancellationSignal;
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
        var db = SQLiteDatabase.openDatabase(file(context).getAbsolutePath(), null,
            flags | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING);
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

    /** Point-in-time private disk snapshot. WAL must be active; do not take a long
     * IMMEDIATE writer lock while the speech worker is appending. Unsupported
     * SQLite/VACUUM INTO or disk errors are reported, not retried under a writer lock. */
    public enum SnapshotResult { COPIED, UNSUPPORTED, UNAVAILABLE }
    public static SnapshotResult copyForLocalGit(Context context, File destination) {
        try {
            File source = file(context);
            if (!Files.isRegularFile(source.toPath(), LinkOption.NOFOLLOW_LINKS) ||
                !Files.notExists(destination.toPath(), LinkOption.NOFOLLOW_LINKS)) return SnapshotResult.UNAVAILABLE;
            File privateRoot = context.getApplicationContext().getNoBackupFilesDir().getCanonicalFile();
            File stage = destination.getCanonicalFile().getParentFile();
            if (!destination.getCanonicalFile().equals(destination.getAbsoluteFile()) ||
                !stage.getParentFile().equals(privateRoot) || !stage.getName().startsWith(".dictation-stage-")) return SnapshotResult.UNAVAILABLE;
            try (SQLiteDatabase reader = SQLiteDatabase.openDatabase(source.getAbsolutePath(), null,
                    SQLiteDatabase.OPEN_READWRITE | SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING)) {
                try (Cursor version = reader.rawQuery("SELECT sqlite_version()", null)) {
                    if (!version.moveToFirst()) return SnapshotResult.UNAVAILABLE;
                    String[] parts = version.getString(0).split("\\.");
                    if (parts.length < 2) return SnapshotResult.UNAVAILABLE;
                    int major = Integer.parseInt(parts[0]), minor = Integer.parseInt(parts[1]);
                    if (major < 3 || (major == 3 && minor < 27)) return SnapshotResult.UNSUPPORTED;
                }
                try (Cursor mode = reader.rawQuery("PRAGMA journal_mode", null)) {
                    if (!mode.moveToFirst() || !"wal".equalsIgnoreCase(mode.getString(0))) return SnapshotResult.UNAVAILABLE;
                }
                reader.execSQL("VACUUM INTO ?", new Object[]{destination.getAbsolutePath()});
            }
            return Files.isRegularFile(destination.toPath(), LinkOption.NOFOLLOW_LINKS) ? SnapshotResult.COPIED : SnapshotResult.UNAVAILABLE;
        } catch (RuntimeException | java.io.IOException e) { return SnapshotResult.UNAVAILABLE; }
    }

    /** The staging snapshot is immutable and is removed by the explicit save action. */
    public static PrivateDictationArchive openLocalGitSnapshot(File snapshot) {
        if (!Files.isRegularFile(snapshot.toPath(), LinkOption.NOFOLLOW_LINKS)) return null;
        return new PrivateDictationArchive(SQLiteDatabase.openDatabase(snapshot.getAbsolutePath(), null,
            SQLiteDatabase.OPEN_READONLY));
    }

    /** Owner-opened review only: bounded alternatives from the existing archive, never acoustic evidence.
     * A missing/stale selection or cancelled query returns no candidates. No writable DB handle. */
    public record ReviewAlternative(String text, long supportSessions) {}
    public record ReviewAlternatives(long totalSessions, long conflictingSessions, List<ReviewAlternative> alternatives) {}
    public static ReviewAlternatives readReviewAlternatives(Context context, Entry selected, CancellationSignal signal) {
        if (selected == null || signal == null || !validKey(selected.session(), selected.sequence()) ||
            selected.spokenAt() < 0 || selected.revision() < 0 || !validText(selected.original())) return null;
        try {
            var f = file(context).toPath();
            if (signal.isCanceled() || !Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS)) return null;
            var args = new String[]{ selected.session(), Long.toString(selected.sequence()),
                Long.toString(selected.spokenAt()), Long.toString(selected.revision()), selected.original() };
            try (SQLiteDatabase reader = SQLiteDatabase.openDatabase(f.toString(), null, SQLiteDatabase.OPEN_READONLY);
                 Cursor c = reader.rawQuery(DictationArchiveSql.REVIEW_ALTERNATIVES, args, signal)) {
                if (!c.moveToFirst() || signal.isCanceled()) return null;
                long total = c.getLong(0), conflicts = c.getLong(1), supportSum = 0;
                if (total < 0 || conflicts < 0 || conflicts > total) return null;
                var alternatives = new ArrayList<ReviewAlternative>(3);
                do {
                    if (signal.isCanceled() || c.getLong(0) != total || c.getLong(1) != conflicts) return null;
                    if (c.isNull(2)) {
                        if (!alternatives.isEmpty()) return null;
                        continue;
                    }
                    String text = c.getString(2);
                    long support = c.getLong(3);
                    if (alternatives.size() >= 3 || !validText(text) || support <= 0 ||
                        support > total - conflicts - supportSum) return null;
                    supportSum += support;
                    alternatives.add(new ReviewAlternative(text, support));
                } while (c.moveToNext());
                return signal.isCanceled() ? null : new ReviewAlternatives(total, conflicts, Collections.unmodifiableList(alternatives));
            }
        } catch (RuntimeException e) { return null; }
    }

    public record ReviewCandidate(String original, String corrected, long distinctSessions) {}
    public void forEachReviewCandidate(CancellationSignal signal, java.util.function.Consumer<ReviewCandidate> consumer) {
        try (Cursor c = db.rawQuery(DictationArchiveSql.REVIEW_AGGREGATE, null, signal)) {
            while (c.moveToNext()) consumer.accept(new ReviewCandidate(c.getString(0), c.getString(1), c.getLong(2)));
        }
    }
    /** Compatibility only for an explicit local save on pre-VACUUM-INTO SQLite,
     * when capture is idle; caller must abort promptly if capture starts. */
    public void withLegacySnapshot(Runnable reader) {
        db.beginTransactionNonExclusive();
        try { reader.run(); db.setTransactionSuccessful(); }
        finally { db.endTransaction(); }
    }

    public void forEachImmutableSnapshotEntry(CancellationSignal signal, java.util.function.Consumer<Entry> consumer) {
        try (Cursor c = db.rawQuery(DictationArchiveSql.SELECT_SNAPSHOT, null, signal)) {
            while (c.moveToNext()) consumer.accept(new Entry(c.getString(0),c.getLong(1),c.getLong(2),
                c.getString(3),c.getInt(4)!=0,c.isNull(5)?null:c.getString(5),c.getLong(6)));
        }
    }

    public void forEachImmutableSnapshotEntry(java.util.function.Consumer<Entry> consumer) {
        forEachImmutableSnapshotEntry(null, consumer);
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

    /** Joins a filler-only word to the previous filler line's text. Only the exact unedited original changes; revision stays. */
    public boolean rewriteOriginal(String session, long sequence, String original, String replacement) {
        if (!validKey(session, sequence) || !validText(original) || !validText(replacement)) return false;
        try (SQLiteStatement s = db.compileStatement(DictationArchiveSql.APPEND_ORIGINAL)) {
            s.bindString(1, replacement);
            s.bindString(2, session);
            s.bindLong(3, sequence);
            s.bindString(4, original);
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
    /** A bounded page, not a history cap. The timestamp+session+sequence key
     * supports stable paging even while later utterances are appended. */
    public record HistoryCursor(long spokenAt, String session, long sequence) {
        public static HistoryCursor from(Entry e) { return new HistoryCursor(e.spokenAt(), e.session(), e.sequence()); }
    }
    public record HistoryPage(List<Entry> entries, boolean hasOlder, boolean hasNewer) {}
    private static final int HISTORY_PAGE_SIZE = 100;
    private static String[] cursorArgs(HistoryCursor cursor) {
        String time = Long.toString(cursor.spokenAt());
        return new String[]{time,time,time,cursor.session(),cursor.session(),Long.toString(cursor.sequence())};
    }
    private boolean existsBeforeOrAfter(String query, HistoryCursor cursor) {
        try (Cursor c = db.rawQuery(query, cursorArgs(cursor))) { return c.moveToFirst(); }
    }
    public HistoryPage historyPage(HistoryCursor anchor, boolean older) {
        List<Entry> fetched;
        if (anchor == null) {
            fetched = recent(HISTORY_PAGE_SIZE + 1);
        } else {
            if (!validKey(anchor.session(),anchor.sequence()) || anchor.spokenAt() < 0)
                throw new IllegalArgumentException("invalid local history cursor");
            String[] args = java.util.Arrays.copyOf(cursorArgs(anchor),7);
            args[6] = Integer.toString(HISTORY_PAGE_SIZE + 1);
            fetched = read(older ? DictationArchiveSql.SELECT_OLDER : DictationArchiveSql.SELECT_NEWER,args);
        }
        var entries = new ArrayList<>(fetched.subList(0,Math.min(HISTORY_PAGE_SIZE,fetched.size())));
        if (anchor != null && !older) Collections.reverse(entries);
        if (entries.isEmpty()) return new HistoryPage(Collections.emptyList(),false,false);
        boolean hasOlder = existsBeforeOrAfter(DictationArchiveSql.HAS_OLDER,HistoryCursor.from(entries.get(entries.size()-1)));
        boolean hasNewer = existsBeforeOrAfter(DictationArchiveSql.HAS_NEWER,HistoryCursor.from(entries.get(0)));
        return new HistoryPage(Collections.unmodifiableList(entries),hasOlder,hasNewer);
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
