package kr.kivilab.appbot.ui
import android.content.Context
import java.io.File
internal object Rank15LocalCandidateBootstrap {
 enum class Outcome { CREATED, EXISTS, REVOKED, UNAVAILABLE }
 enum class Stage { FRESH_PRECHECK,FRESH_DDL,FRESH_VERIFY }
 fun ensure(file:File,allowed:()->Boolean):Outcome=error("bootstrap not tested")
}
internal object Rank15LocalMigrationPolicy {
 fun withPermission(context:Context,allowed:()->Boolean,work:(()->Boolean)->Boolean):Boolean=error("migration not tested")
}
