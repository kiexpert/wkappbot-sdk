package android.database.sqlite
import java.io.Closeable
import java.sql.*
class Cursor(private val p:PreparedStatement,private val r:ResultSet):Closeable {
 fun moveToFirst()=r.next()
 fun moveToNext()=r.next()
 fun getString(i:Int):String=r.getString(i+1)
 fun getLong(i:Int)=r.getLong(i+1)
 fun getInt(i:Int)=r.getInt(i+1)
 fun isNull(i:Int):Boolean {r.getObject(i+1);return r.wasNull()}
 override fun close(){r.close();p.close()}
}
class SQLiteDatabase(private val c:Connection):Closeable {
 private var success=false
 var version:Int
  get()=c.createStatement().use{s->s.executeQuery("PRAGMA user_version").use{it.next();it.getInt(1)}}
  set(v){c.createStatement().use{it.execute("PRAGMA user_version=$v")}}
 fun rawQuery(sql:String,args:Array<String>?):Cursor {
  val p=c.prepareStatement(sql);args?.forEachIndexed{i,a->p.setString(i+1,a)};return Cursor(p,p.executeQuery())
 }
 fun execSQL(sql:String){c.createStatement().use{it.execute(sql)}}
 fun execSQL(sql:String,args:Array<out Any>){c.prepareStatement(sql).use{p->args.forEachIndexed{i,a->p.setObject(i+1,a)};p.execute()}}
 fun beginTransaction(){success=false;c.autoCommit=false}
 fun beginTransactionNonExclusive()=beginTransaction()
 fun setTransactionSuccessful(){success=true}
 fun endTransaction(){if(success)c.commit() else c.rollback();c.autoCommit=true}
 override fun close()=c.close()
 companion object {
 const val OPEN_READONLY=1
 @Suppress("UNUSED_PARAMETER") fun openDatabase(path:String,factory:Any?,flags:Int):SQLiteDatabase {
  Class.forName("org.sqlite.JDBC")
  return SQLiteDatabase(DriverManager.getConnection("jdbc:sqlite:$path"))
 }
 }
}
