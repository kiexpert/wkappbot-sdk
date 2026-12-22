package kr.kivilab.appbot.ui;

/** Shared SQL contract; no audio blobs, app-external recipients, or message fields. */
final class DictationArchiveSql {
    static final String CREATE = "CREATE TABLE IF NOT EXISTS transcript_final (session_key TEXT NOT NULL, sentence_seq INTEGER NOT NULL CHECK(sentence_seq>=0), spoken_at INTEGER NOT NULL CHECK(spoken_at>=0), original_text TEXT NOT NULL CHECK(length(original_text) BETWEEN 1 AND 4000), eligible INTEGER NOT NULL CHECK(eligible IN (0,1)), edit_text TEXT CHECK(edit_text IS NULL OR length(edit_text) BETWEEN 1 AND 4000), revision INTEGER NOT NULL DEFAULT 0 CHECK(revision>=0), PRIMARY KEY(session_key,sentence_seq))";
    static final String ORDER_INDEX = "CREATE INDEX IF NOT EXISTS transcript_final_order ON transcript_final(spoken_at DESC,session_key,sentence_seq DESC)";
    static final String IME_INDEX = "CREATE INDEX IF NOT EXISTS transcript_final_ime_order ON transcript_final(spoken_at DESC,session_key,sentence_seq DESC) WHERE eligible=1 OR edit_text IS NOT NULL";
    static final String INSERT = "INSERT INTO transcript_final(session_key,sentence_seq,spoken_at,original_text,eligible) SELECT ?,?,?,?,? WHERE NOT EXISTS (SELECT 1 FROM transcript_final WHERE session_key=? AND sentence_seq=?)";
    static final String SELECT_RECENT = "SELECT session_key,sentence_seq,spoken_at,original_text,eligible,edit_text,revision FROM transcript_final ORDER BY spoken_at DESC,session_key,sentence_seq DESC LIMIT ?";
    // Only bounded aggregates leave the archive status query; no text, IDs, or timestamps.
    static final String STATUS_COUNTS = "SELECT COUNT(*), COALESCE(SUM(pending),0), (SELECT COUNT(*) FROM (SELECT 1 FROM transcript_final WHERE eligible=1 OR edit_text IS NOT NULL ORDER BY spoken_at DESC,session_key,sentence_seq DESC LIMIT 9)) FROM (SELECT CASE WHEN eligible=0 AND edit_text IS NULL THEN 1 ELSE 0 END AS pending FROM transcript_final ORDER BY spoken_at DESC,session_key,sentence_seq DESC LIMIT 9)";
    static final String SELECT_SNAPSHOT = "SELECT session_key,sentence_seq,spoken_at,original_text,eligible,edit_text,revision FROM transcript_final ORDER BY session_key,sentence_seq";
    static final String SELECT_IME = "SELECT session_key,sentence_seq,spoken_at,original_text,eligible,edit_text,revision FROM transcript_final WHERE eligible=1 OR edit_text IS NOT NULL ORDER BY spoken_at DESC,session_key,sentence_seq DESC LIMIT 9";
    static final String APPROVE = "UPDATE transcript_final SET eligible=1,revision=revision+1 WHERE session_key=? AND sentence_seq=? AND revision=? AND eligible=0 AND edit_text IS NULL AND original_text=?";
    static final String EDIT = "UPDATE transcript_final SET edit_text=?,revision=revision+1 WHERE session_key=? AND sentence_seq=? AND revision=? AND coalesce(edit_text,original_text)<>?";
    static final String DELETE_SESSION = "DELETE FROM transcript_final WHERE session_key=?";
    private DictationArchiveSql() {}
}
