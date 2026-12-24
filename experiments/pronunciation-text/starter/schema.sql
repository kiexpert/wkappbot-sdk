PRAGMA foreign_keys=ON;
CREATE TABLE syllable(cp INTEGER PRIMARY KEY CHECK(cp BETWEEN 44032 AND 55203), spelling TEXT UNIQUE NOT NULL,
 onset_idx INTEGER NOT NULL CHECK(onset_idx BETWEEN 0 AND 18), vowel_idx INTEGER NOT NULL CHECK(vowel_idx BETWEEN 0 AND 20),
 final_idx INTEGER NOT NULL CHECK(final_idx BETWEEN 0 AND 27), onset TEXT NOT NULL,vowel TEXT NOT NULL,final TEXT,
 UNIQUE(onset_idx,vowel_idx,final_idx), CHECK(cp=44032+(onset_idx*21+vowel_idx)*28+final_idx),
 CHECK((final_idx=0 AND final IS NULL) OR (final_idx>0 AND length(final)=1)));
CREATE TABLE mode(id TEXT PRIMARY KEY,label TEXT UNIQUE NOT NULL) WITHOUT ROWID;
CREATE TABLE slot(cp INTEGER REFERENCES syllable(cp), mode TEXT REFERENCES mode(id), PRIMARY KEY(cp,mode)) WITHOUT ROWID;
CREATE TABLE sample_binding(sample TEXT PRIMARY KEY,session TEXT NOT NULL,transcript_ref TEXT NOT NULL,revision INTEGER CHECK(revision>0),mode TEXT REFERENCES mode(id)) WITHOUT ROWID;
-- Future confirmation must be externally verified. Starter contains zero observations.
CREATE TABLE observation(id TEXT PRIMARY KEY,sample TEXT NOT NULL,session TEXT NOT NULL,transcript_ref TEXT NOT NULL,revision INTEGER NOT NULL CHECK(revision>0),
 mode TEXT NOT NULL,cp INTEGER NOT NULL,alignment TEXT NOT NULL,outcome TEXT NOT NULL CHECK(outcome IN ('MATCH','MISMATCH')),
 provenance TEXT NOT NULL CHECK(provenance IN ('OWNER_CONFIRMED_ALIGNED','INDEPENDENT_VERIFIED_ALIGNMENT')),
 receipt TEXT NOT NULL UNIQUE, FOREIGN KEY(cp,mode) REFERENCES slot(cp,mode), UNIQUE(sample,alignment)) WITHOUT ROWID;
CREATE TRIGGER bind_observation BEFORE INSERT ON observation BEGIN
 INSERT OR IGNORE INTO sample_binding VALUES(NEW.sample,NEW.session,NEW.transcript_ref,NEW.revision,NEW.mode);
 SELECT CASE WHEN NOT EXISTS(SELECT 1 FROM sample_binding WHERE sample=NEW.sample AND session=NEW.session AND transcript_ref=NEW.transcript_ref AND revision=NEW.revision AND mode=NEW.mode)
 THEN RAISE(ABORT,'sample provenance conflict') END;
END;
CREATE INDEX observation_slot ON observation(cp,mode,session,outcome);
CREATE TABLE synthetic_metric(generated_id TEXT,mode TEXT REFERENCES mode(id),ref_units INT CHECK(ref_units>0),edits INT CHECK(edits>=0),
 provenance TEXT CHECK(provenance='SYNTHETIC_ONLY'),PRIMARY KEY(generated_id,mode)) WITHOUT ROWID;
CREATE VIEW coverage AS SELECT x.cp,s.spelling,x.mode,
 COUNT(DISTINCT CASE WHEN o.outcome='MATCH' THEN o.session END) AS match_sessions,
 COUNT(DISTINCT CASE WHEN o.outcome='MISMATCH' THEN o.session END) AS mismatch_sessions,
 CASE WHEN COUNT(o.id)=0 THEN 'UNVERIFIED' ELSE 'OBSERVED_REVIEW_ONLY' END AS status
 FROM slot x JOIN syllable s USING(cp) LEFT JOIN observation o ON x.cp=o.cp AND x.mode=o.mode GROUP BY x.cp,x.mode;
