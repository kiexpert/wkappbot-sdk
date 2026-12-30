package android.database.sqlite
import java.io.Closeable
import java.sql.*
class SQLiteDatabaseLockedException(cause:Throwable): RuntimeException(cause)
object LockProbe { val locks=java.util.concurrent.atomic.AtomicInteger();val begins=java.util.concurrent.atomic.AtomicInteger();val endLocks=java.util.concurrent.atomic.AtomicInteger() }
private fun <T> translate(f:()->T):T=try{f()}catch(e:SQLException){if(e.errorCode in listOf(5,6)){LockProbe.locks.incrementAndGet();throw SQLiteDatabaseLockedException(e)};throw RuntimeException(e)}
class Cursor(private val p:PreparedStatement,private val r:ResultSet):Closeable {
 fun moveToFirst()=translate{r.next()}
 fun moveToNext()=translate{r.next()}
 fun getString(i:Int):String=r.getString(i+1)
 fun getLong(i:Int)=r.getLong(i+1)
 fun getInt(i:Int)=r.getInt(i+1)
 fun getDouble(i:Int)=r.getDouble(i+1)
 fun getBlob(i:Int):ByteArray=r.getBytes(i+1)
 override fun close(){r.close();p.close()}
}
class SQLiteStatement(private val c:Connection,private val p:PreparedStatement):Closeable {
 fun bindBlob(i:Int,v:ByteArray)=p.setBytes(i,v)
 fun bindLong(i:Int,v:Long)=p.setLong(i,v)
 fun bindDouble(i:Int,v:Double)=p.setDouble(i,v)
 fun bindString(i:Int,v:String)=p.setString(i,v)
 fun executeInsert():Long=translate{p.executeUpdate();c.createStatement().use{s->s.executeQuery("SELECT last_insert_rowid()").use{it.next();it.getLong(1)}}}
 override fun close()=p.close()
}
class SQLiteDatabase(private val c:Connection):Closeable {
 private var success=false
 private var tx=false
 var version:Int
  get()=translate{c.createStatement().use{s->s.executeQuery("PRAGMA user_version").use{it.next();it.getInt(1)}}}
  set(v){translate{c.createStatement().use{it.execute("PRAGMA user_version=$v")}}}
 fun rawQuery(sql:String,args:Array<String>?):Cursor=translate{
  val p=c.prepareStatement(sql);args?.forEachIndexed{i,a->p.setString(i+1,a)};Cursor(p,p.executeQuery())
 }
 fun compileStatement(sql:String)=translate{SQLiteStatement(c,c.prepareStatement(sql))}
 fun execSQL(sql:String){translate{c.createStatement().use{it.execute(sql)}}}
 fun execSQL(sql:String,args:Array<out Any>){translate{c.prepareStatement(sql).use{p->args.forEachIndexed{i,a->p.setObject(i+1,a)};p.execute()}}}
 fun beginTransaction(){LockProbe.begins.incrementAndGet();translate{success=false;c.createStatement().use{it.execute("BEGIN IMMEDIATE")};tx=true}}
 fun beginTransactionNonExclusive()=beginTransaction()
 fun inTransaction()=tx
 fun setTransactionSuccessful(){success=true}
 // Mimic AOSP logical stack pop before native transaction end.
 fun endTransaction(){tx=false
  try{translate{c.createStatement().use{it.execute(if(success)"COMMIT" else "ROLLBACK")}}}
  catch(e:SQLiteDatabaseLockedException){LockProbe.endLocks.incrementAndGet();throw e}
 }
 override fun close()=c.close()
 companion object {
 const val OPEN_READWRITE=0;const val NO_LOCALIZED_COLLATORS=16
 @Suppress("UNUSED_PARAMETER") fun openDatabase(path:String,factory:Any?,flags:Int):SQLiteDatabase {
  Class.forName("org.sqlite.JDBC");val c=DriverManager.getConnection("jdbc:sqlite:$path")
  c.createStatement().use{it.execute("PRAGMA busy_timeout=0")}
  return SQLiteDatabase(c)
 }
 }
}
