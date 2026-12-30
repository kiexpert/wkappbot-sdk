package kr.kivilab.appbot.ui
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import java.nio.file.Files
import java.io.File
import java.security.MessageDigest
import java.sql.DriverManager
fun main(){
 val dir=Files.createTempDirectory("rank15rec-host").toFile()
 try {
 val ctx=object:Context(){override val noBackupFilesDir=dir}
 val f=File(dir,Rank15LocalCandidateSchema.DB_NAME)
 SQLiteDatabase.openDatabase(f.path,null,0).use{ check(Rank15LocalCandidateSchema.initializeFresh(it){true}) }
 val x=(1 shl 12) or (2 shl 9) or (3 shl 6) or (4 shl 3) or 5
 val bytes=byteArrayOf(x.toByte(),(x shr 8).toByte())
 val h=MessageDigest.getInstance("SHA-256").digest(bytes)
 DriverManager.getConnection("jdbc:sqlite:${f.path}").use{c->
  fun unknown(kind:String,key:Int){
    c.prepareStatement("INSERT INTO local_rank15_observation(codes_hash,codes,source,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition,evidence_key,span_samples,correct_hit_count,gain_db) VALUES(?,?,'local',1,0,1,1,?,'UNKNOWN',?,2880,0,?)").use{p->p.setBytes(1,h);p.setBytes(2,bytes);p.setString(3,kind);p.setBytes(4,ByteArray(32){key.toByte()});p.setInt(5,if(kind=="GAIN_RECOVERED_CAPTURE")24 else 0);p.executeUpdate()}
  }
  unknown("UNCLASSIFIED_CAPTURE",1);unknown("WEAK_VAD_CAPTURE",2);unknown("GAIN_RECOVERED_CAPTURE",3)
  c.prepareStatement("INSERT INTO local_rank15_observation(label_cp,mode,rate_bucket,codes_hash,codes,source,confidence,obs_count,confirmed,created_at,updated_at,evidence_kind,noise_condition) VALUES(44032,0,'1',?,?,'local',1,1,1,1,1,'LEGACY_LABELED','UNMEASURED')").use{p->p.setBytes(1,h);p.setBytes(2,bytes);p.executeUpdate()}
 }
 Rank15LocalRecurrence.open(ctx){true}!!.use{r->
  val a=r.exact(intArrayOf(x),null,null){true}!!
  check(a.unclassified==1 && a.weakVad==1 && a.gainRecovered==1 && a.confirmedExactCandidates.isEmpty())
  val b=r.exact(intArrayOf(x),0,"1"){true}!!
  check(b.confirmedExactCandidates==listOf(44032))
  check(r.exact(intArrayOf(x),1,"1"){true}!!.confirmedExactCandidates.isEmpty())
  check(r.exact(intArrayOf(x),0,null){true}==null)
  check(r.exact(intArrayOf(0),null,null){true}==null)
  check(r.exact(intArrayOf(x),0,"1"){false}==null)
  println("PASS actual Kotlin recurrence API: exact occurrence tags, mode/rate-qualified confirmed label only, invalid code/mode/revocation refused")
 }
 DriverManager.getConnection("jdbc:sqlite:${f.path}").use{c->c.createStatement().use{s->
  check(s.executeQuery("SELECT count(*) FROM local_rank15_observation").use{it.next();it.getInt(1)}==4)
  check(s.executeQuery("PRAGMA integrity_check").use{it.next();it.getString(1)}=="ok")
 }}
 println("PASS real disk fixture unchanged and integrity ok; no production caller or export")
 } finally {dir.deleteRecursively()}
}
