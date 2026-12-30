package kr.kivilab.appbot.ui
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.LockProbe
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicBoolean
fun waitUntil(check:()->Boolean){val end=System.nanoTime()+3_000_000_000L;while(!check()&&System.nanoTime()<end)Thread.sleep(5);check(check())}
fun main(args:Array<String>){
 val patched=args[0]=="patched"
 val dir=Files.createTempDirectory("wklock").toFile()
 try {
 val app=object:Context(){override val noBackupFilesDir=dir;override val applicationContext:Context get()=this}
 val f=File(dir,Rank15LocalCandidateSchema.DB_NAME)
 SQLiteDatabase.openDatabase(f.path,null,0).use{check(Rank15LocalCandidateSchema.initializeFresh(it){true})}
 val allowed=AtomicBoolean(true)
 val writer=Rank15LocalCandidateWriter(app,{true},{allowed.get()})
 check(writer.beginRoute(1){allowed.get()})
 waitUntil{writer.state()==Rank15LocalCandidateWriter.State.READY}
 val code=intArrayOf((1 shl 12) or (2 shl 9) or (3 shl 6) or (4 shl 3) or 5)
 DriverManager.getConnection("jdbc:sqlite:${f.path}").use{lock->
  lock.createStatement().use{it.execute("BEGIN EXCLUSIVE")}
  check(writer.offer(1,1,code,2880,0.0))
  if(patched) {
   waitUntil{writer.counts().dropped==1L}
   check(writer.state()==Rank15LocalCandidateWriter.State.READY)
   println("PASS exhausted real lock drops one row; writer remains READY")
  } else {
   waitUntil{writer.state()==Rank15LocalCandidateWriter.State.ERROR}
   println("BASELINE reproduced real lock makes entire writer ERROR")
  }
  lock.createStatement().use{it.execute("ROLLBACK")}
 }
 if(patched){
  check(writer.offer(1,2,code,2880,0.0));waitUntil{writer.counts().observed==1L}
  check(writer.offer(1,2,code,2880,0.0));waitUntil{writer.counts().duplicates==1L}
  println("PASS subsequent actual row committed and duplicate key idempotent")
  DriverManager.getConnection("jdbc:sqlite:${f.path}").use{lock->
   lock.createStatement().use{it.execute("BEGIN EXCLUSIVE")}
   val before=LockProbe.locks.get()
   check(writer.offer(1,4,code,2880,0.0))
   waitUntil{LockProbe.locks.get()>before}
   lock.createStatement().use{it.execute("ROLLBACK")}
  }
  waitUntil{writer.counts().observed==2L}
  println("PASS transient real SQLite lock clears and same event commits on retry")
  DriverManager.getConnection("jdbc:sqlite:${f.path}").use{lock->
   lock.createStatement().use{it.execute("BEGIN EXCLUSIVE")}
   check(writer.offer(1,3,code,2880,0.0))
   allowed.set(false);writer.close()
   check(writer.state()==Rank15LocalCandidateWriter.State.CLOSED)
   lock.createStatement().use{it.execute("ROLLBACK")}
  }
  Thread.sleep(300)
  DriverManager.getConnection("jdbc:sqlite:${f.path}").use{c->c.createStatement().use{s->
   check(s.executeQuery("SELECT count(*) FROM local_rank15_observation").use{it.next();it.getInt(1)}==2)
   check(s.executeQuery("PRAGMA integrity_check").use{it.next();it.getString(1)}=="ok")
  }}
  println("PASS revoke/Stop under real lock; only two prior authorized rows persisted, integrity ok")
  // Separate actual writer. SHARED reader permits BEGIN IMMEDIATE+INSERT
  // but blocks native COMMIT. Shim pops logical flag first (AOSP semantics).
  val allowed2=AtomicBoolean(true)
  val next=Rank15LocalCandidateWriter(app,{true},{allowed2.get()})
  check(next.beginRoute(2){allowed2.get()})
  waitUntil{next.state()==Rank15LocalCandidateWriter.State.READY}
  DriverManager.getConnection("jdbc:sqlite:${f.path}").use{reader->
   reader.createStatement().use{s->
    s.execute("BEGIN");s.executeQuery("SELECT count(*) FROM local_rank15_observation").use{it.next()}
    val begins=LockProbe.begins.get();val ends=LockProbe.endLocks.get()
    check(next.offer(2,1,code,2880,0.0))
    waitUntil{next.state()==Rank15LocalCandidateWriter.State.ERROR}
    check(LockProbe.endLocks.get()==ends+1)
    check(LockProbe.begins.get()==begins+1)
    check(!next.offer(2,2,code,2880,0.0))
    s.execute("ROLLBACK")
   }
  }
  next.close();Thread.sleep(300)
  DriverManager.getConnection("jdbc:sqlite:${f.path}").use{c->c.createStatement().use{s->
   check(s.executeQuery("SELECT count(*) FROM local_rank15_observation").use{it.next();it.getInt(1)}==2)
   check(s.executeQuery("PRAGMA integrity_check").use{it.next();it.getString(1)}=="ok")
  }}
  println("PASS actual native COMMIT SQLITE_BUSY, logical flag false: fail closed without another BEGIN or leaked row")

 } else writer.close()
 } finally{dir.deleteRecursively()}
}
