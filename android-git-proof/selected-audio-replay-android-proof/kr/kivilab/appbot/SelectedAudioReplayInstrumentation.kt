package kr.kivilab.appbot

import android.Manifest
import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.app.Activity
import android.app.ActivityManager
import android.app.Instrumentation
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.provider.Settings
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File

/** Named disposable API34 proof. Real Android DocumentsUI and codec; generated
 * local speech only, no user recordings or mic. No test pass on missing model. */
@Suppress("DEPRECATION")
class SelectedAudioReplayInstrumentation : Instrumentation() {
    private val app get()=targetContext
    private val ui get()=uiAutomation
    private val docs=setOf("com.android.documentsui","com.google.android.documentsui")
    private val media=mutableListOf<Uri>()
    private var phase="preflight"
    override fun onCreate(arguments:Bundle?) {super.onCreate(arguments);start()}
    override fun onStart() {
        val result=Bundle()
        try {
            check(app.packageName=="kr.kivilab.appbot.debug" &&
                app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE!=0 &&
                Build.HARDWARE in listOf("ranchu","goldfish") && Build.VERSION.SDK_INT==34)
            assertPrivateState()
            val ime=Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD)
            val info=ui.serviceInfo
            info.flags=info.flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
            ui.serviceInfo=info
            phase="fixture staging"
            stage("wk-replay-qa.wav","audio/wav")
            stage("wk-replay-qa.m4a","audio/mp4")
            phase="URI prechecks"
            policyRejectedUri()
            phase="DocumentsUI and decode"
            runFixture(ime)
            assertPrivateState()
            check(ime==Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD))
            cleanup()
            result.putString("stream","\nPASS: selected local audio DocumentsUI WAV/M4A baseline cancel privacy\n")
            finish(Activity.RESULT_OK,result)
        } catch(t:Throwable) {
            runCatching { cleanup() }
            // Do not output URI, transcript, provider paths or user data.
            result.putString("stream","\nFAIL: selected local audio proof: ${t::class.simpleName} at $phase\n")
            finish(Activity.RESULT_CANCELED,result)
        }
    }
    private fun assertPrivateState() {
        for(p in listOf(Manifest.permission.RECORD_AUDIO,Manifest.permission.READ_MEDIA_AUDIO,
            Manifest.permission.READ_EXTERNAL_STORAGE)) {
            check(app.checkSelfPermission(p)!=PackageManager.PERMISSION_GRANTED) {"Unexpected broad permission"}
        }
        check(app.contentResolver.persistedUriPermissions.isEmpty()) {"Unexpected retained URI grant"}
        val noBackup=app.noBackupFilesDir
        check(noBackup.listFiles()?.none { it.name.startsWith("dictation-transcript-v1.db") }==true) {"Unexpected archive/IME DB"}
        val manager=app.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        check(manager.getRunningServices(100).none {
            it.service.packageName==app.packageName && it.service.className.contains("Dictation",ignoreCase=true)
        }) {"Unexpected dictation service"}
    }
    private fun stage(name:String,mime:String) {
        val fixture=File(app.filesDir,"selected-replay-fixtures/$name")
        check(fixture.isFile && fixture.length() in 1..(128L*1024*1024)) {"Generated fixture missing"}
        val content=ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME,name)
            put(MediaStore.Downloads.MIME_TYPE,mime)
            put(MediaStore.Downloads.RELATIVE_PATH,Environment.DIRECTORY_DOWNLOADS)
            put(MediaStore.Downloads.IS_PENDING,1)
        }
        val uri=app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI,content)
            ?:error("Cannot stage synthetic media")
        media.add(uri)
        val output=app.contentResolver.openOutputStream(uri)?:error("Cannot write synthetic media")
        output.use { fixture.inputStream().use { it.copyTo(output) } }
        check(app.contentResolver.update(uri,ContentValues().apply {put(MediaStore.Downloads.IS_PENDING,0)},null,null)==1)
    }
    private fun cleanup() {
        media.forEach { app.contentResolver.delete(it,null,null) }
        media.clear()
    }
    private fun policyRejectedUri() {
        // Debug helper type is internal; reflect only the pure precheck, no URI is opened.
        val clazz=Class.forName("kr.kivilab.appbot.ui.SelectedAndroidAudio",true,app.classLoader)
        val receiver=clazz.getField("INSTANCE").get(null)
        val method=clazz.getMethod("hasSelectedLocalGrant",Context::class.java,Uri::class.java)
        check(method.invoke(receiver,app,Uri.parse("content://unverified.example/cloud-recording"))==false)
        check(method.invoke(receiver,app,Uri.parse("file:///sdcard/Download/wk-replay-qa.wav"))==false)
        check(method.invoke(receiver,app,Uri.parse("content://com.android.externalstorage.documents/document/primary%3ADownload%2Fnot-authorized.wav"))==false)
    }
    private fun nodes(root:AccessibilityNodeInfo?):Sequence<AccessibilityNodeInfo> = sequence {
        if(root!=null) {
            yield(root)
            for(i in 0 until root.childCount)yieldAll(nodes(root.getChild(i)))
        }
    }
    private fun find(packages:Set<String>, predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? =
        nodes(ui.rootInActiveWindow).firstOrNull {it.isVisibleToUser && it.packageName?.toString() in packages && predicate(it)}
    private fun await(packages:Set<String>,timeout:Long=20_000,
        predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo {
        val end=SystemClock.uptimeMillis()+timeout
        while(SystemClock.uptimeMillis()<end) {
            find(packages,predicate)?.let {return it}
            SystemClock.sleep(100)
        }
        error("Expected UI state not found")
    }
    private fun click(node:AccessibilityNodeInfo) {
        var n:AccessibilityNodeInfo?=node
        while(n!=null) {
            if(n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK))return
            n=n.parent
        }
        error("Expected accessible click unavailable")
    }
    private fun tapApp(text:String) = click(await(setOf(app.packageName)) {it.text?.toString()==text && it.isEnabled})
    private fun awaitApp(prefix:String,timeout:Long=20_000):String =
        checkNotNull(await(setOf(app.packageName),timeout) {it.text?.toString()?.startsWith(prefix)==true}.text).toString()
    private fun openPicker() {
        tapApp("내 기기의 음성 파일 선택")
        await(docs) {true}
    }
    private fun chooseFile(name:String) {
        openPicker()
        // Fresh API34 DocumentsUI may use Recent or restore the previous folder.
        // Select only the exact generated fixture name and official DocumentsUI package.
        var node=find(docs) {it.text?.toString()==name}
        if(node==null) {
            val drawer=await(docs) {
                val d=it.contentDescription?.toString().orEmpty()
                d=="Show roots" || d=="Open navigation drawer"
            }
            click(drawer)
            click(await(docs) {it.text?.toString()=="Downloads"})
            node=await(docs) {it.text?.toString()==name}
        }
        click(node)
    }
    private fun assertAggregate() {
        val text=awaitApp("실험 결과: COMPLETED",180_000)
        val measurements=Regex("처리 구간: (\\d+), 비어 있지 않은 인식 구간: (\\d+)").find(text)
            ?:error("Aggregate absent")
        check(measurements.groupValues[1].toInt()>0 && measurements.groupValues[2].toInt()>0)
        check("정답문장 미확인: 정확도 미측정" in text && "연구 인식기·개인 학습 미연결" in text)
        check("This is a short local test recording" !in text)
        assertPrivateState()
    }
    private fun runFixture(ime:String?) {
        val activity=startActivitySync(Intent().setClassName(app,"kr.kivilab.appbot.ui.SelectedAudioReplayActivity")
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            awaitApp("로컬 파일 실험:")
            // Back out of system picker without choosing: no run.
            openPicker()
            check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            awaitApp("로컬 파일 실험:")
            assertPrivateState()
            chooseFile("wk-replay-qa.wav")
            assertAggregate()
            chooseFile("wk-replay-qa.m4a")
            assertAggregate()
            // A third selection deliberately cancels while model/codec work is in flight.
            chooseFile("wk-replay-qa.m4a")
            awaitApp("기존 로컬 받아쓰기 모델 검사 중")
            tapApp("실험 취소")
            awaitApp("취소됨")
            SystemClock.sleep(2_000)
            awaitApp("취소됨")
            // Backgrounding an active selected-file run must cancel; explicitly
            // reorder the same nonexported activity rather than start MainActivity.
            chooseFile("wk-replay-qa.m4a")
            awaitApp("기존 로컬 받아쓰기 모델 검사 중")
            check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            SystemClock.sleep(1_000)
            app.startActivity(Intent().setClassName(app,"kr.kivilab.appbot.ui.SelectedAudioReplayActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            awaitApp("화면 전환으로 로컬 실험 취소됨")
            SystemClock.sleep(2_000)
            awaitApp("화면 전환으로 로컬 실험 취소됨")
            check(ime==Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD))
            assertPrivateState()
        } finally {runOnMainSync {activity.finish()}}
    }
}
