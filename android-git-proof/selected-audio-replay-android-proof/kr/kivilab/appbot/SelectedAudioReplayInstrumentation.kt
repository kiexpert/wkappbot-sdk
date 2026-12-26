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
import android.graphics.Rect
import android.view.MotionEvent
import android.view.InputDevice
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
    /** Fixed test-stage identifiers only: never URI, transcript, node text or screenshot. */
    private fun stageName(name:String) {
        phase=name
        sendStatus(0,Bundle().apply { putString("stream","\nSTAGE selected-local-audio: $name\n") })
    }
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
                AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS or
                AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
            ui.serviceInfo=info
            stageName("fixture staging")
            stage("wk-replay-qa.wav","audio/wav")
            stage("wk-replay-qa.m4a","audio/mp4")
            stageName("URI prechecks")
            policyRejectedUri()
            stageName("launch")
            runFixture(ime)
            assertPrivateState()
            check(ime==Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD))
            cleanup()
            result.putString("stream","\nPASS: selected local audio DocumentsUI WAV/M4A baseline cancel privacy\n")
            finish(Activity.RESULT_OK,result)
        } catch(t:Throwable) {
            runCatching { cleanup() }
            // Do not output URI, transcript, provider paths or user data.
            val own=t.stackTrace.firstOrNull {it.className.startsWith(SelectedAudioReplayInstrumentation::class.java.name)}
            val site=own?.let {"${it.methodName}:${it.lineNumber}"}?:"unknown"
            val state=runCatching { fixedState() }.getOrDefault("unavailable")
            result.putString("stream","\nFAIL: selected local audio proof: ${t::class.simpleName} at $phase ($site; $state)\n")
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
    // Stock DocumentsUI can transfer focus between active and focused windows;
    // never search background windows and never click a different package.
    private fun foregroundRoots():List<AccessibilityNodeInfo> {
        val roots=mutableListOf<AccessibilityNodeInfo>()
        ui.rootInActiveWindow?.let(roots::add)
        ui.windows.filter {it.isActive || it.isFocused}.mapNotNullTo(roots) {it.root}
        return roots.distinctBy {it.windowId}
    }
    private fun find(packages:Set<String>, predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? =
        foregroundRoots().asSequence().filter {it.packageName?.toString() in packages}
            .flatMap(::nodes).firstOrNull {it.isVisibleToUser && it.packageName?.toString() in packages && predicate(it)}
    private fun awaitOrNull(packages:Set<String>,timeout:Long,
        predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo? {
        val end=SystemClock.uptimeMillis()+timeout
        while(SystemClock.uptimeMillis()<end) {
            find(packages,predicate)?.let {return it}
            SystemClock.sleep(100)
        }
        return null
    }
    private fun await(packages:Set<String>,timeout:Long=20_000,
        predicate:(AccessibilityNodeInfo)->Boolean):AccessibilityNodeInfo =
        awaitOrNull(packages,timeout,predicate)?:error("Expected UI state not found")
    private fun click(node:AccessibilityNodeInfo) {
        val pkg=node.packageName?.toString()
        check(pkg==app.packageName || pkg in docs)
        var n:AccessibilityNodeInfo?=node
        // Only the exact matched node or a clickable ancestor in its window.
        while(n!=null && n.packageName?.toString()==pkg && n.windowId==node.windowId) {
            if(n.isVisibleToUser && n.isEnabled && n.isClickable &&
                n.performAction(AccessibilityNodeInfo.ACTION_CLICK))return
            n=n.parent
        }
        // Some DocumentsUI list rows expose text but no accessible click action.
        // Only a still-visible exact matched stock picker node can use its actual
        // bounds for a physical tap; no guessed coordinates or background app.
        if(pkg in docs && node.refresh() && node.isVisibleToUser && node.isEnabled &&
            foregroundRoots().any {it.packageName?.toString()==pkg && it.windowId==node.windowId}) {
            val rect=Rect();node.getBoundsInScreen(rect)
            val display=app.resources.displayMetrics
            if(!rect.isEmpty && rect.centerX() in 0 until display.widthPixels &&
                rect.centerY() in 0 until display.heightPixels) {
                val now=SystemClock.uptimeMillis()
                val down=MotionEvent.obtain(now,now,MotionEvent.ACTION_DOWN,rect.exactCenterX(),rect.exactCenterY(),0)
                val up=MotionEvent.obtain(now,now+30,MotionEvent.ACTION_UP,rect.exactCenterX(),rect.exactCenterY(),0)
                down.source=InputDevice.SOURCE_TOUCHSCREEN
                up.source=InputDevice.SOURCE_TOUCHSCREEN
                try {
                    check(ui.injectInputEvent(down,true))
                    check(ui.injectInputEvent(up,true));return
                } finally {down.recycle();up.recycle()}
            }
        }
        error("Expected accessible click unavailable")
    }
    private fun tapApp(text:String) = click(await(setOf(app.packageName)) {it.text?.toString()==text && it.isEnabled})
    private fun awaitApp(prefix:String,timeout:Long=20_000):String =
        checkNotNull(await(setOf(app.packageName),timeout) {it.text?.toString()?.startsWith(prefix)==true}.text).toString()

    private fun drawerButton(node:AccessibilityNodeInfo):Boolean =
        node.contentDescription?.toString() in setOf("Show roots","Open navigation drawer")
    private fun rootList(node:AccessibilityNodeInfo):Boolean =
        node.viewIdResourceName?.endsWith(":id/roots_list")==true
    private fun downloadsRoot(node:AccessibilityNodeInfo):Boolean {
        if(node.text?.toString()!="Downloads")return false
        // Do not confuse the Downloads toolbar title with the actual root item.
        var n:AccessibilityNodeInfo?=node
        while(n!=null && n.packageName?.toString() in docs && n.windowId==node.windowId) {
            if(rootList(n))return true
            n=n.parent
        }
        return false
    }
    private fun fileNode(node:AccessibilityNodeInfo,name:String):Boolean =
        node.text?.toString()==name || node.contentDescription?.toString()==name

    private fun fixedState():String {
        val roots=foregroundRoots()
        val appVisible=roots.any {it.packageName?.toString()==app.packageName}
        val docsVisible=roots.any {it.packageName?.toString() in docs}
        return "app=$appVisible,docs=$docsVisible,roots=${find(docs,::downloadsRoot)!=null}," +
            "drawer=${find(docs,::drawerButton)!=null},wav=${find(docs) {fileNode(it,"wk-replay-qa.wav")}!=null}," +
            "m4a=${find(docs) {fileNode(it,"wk-replay-qa.m4a")}!=null}"
    }
    private fun openPicker(case:String) {
        stageName("$case open button")
        tapApp("내 기기의 음성 파일 선택")
        stageName("$case picker foreground")
        await(docs) {true}
    }
    private fun cancelPicker() {
        openPicker("cancel picker")
        // For nonvisual first use, the system may open its roots drawer.
        // One BACK can close only that drawer; never send BACK outside DocumentsUI.
        repeat(4) {attempt ->
            stageName("cancel picker back ${attempt+1}")
            if(find(docs) {true}==null &&
                find(setOf(app.packageName)) {it.text?.toString()?.startsWith("로컬 파일 실험:")==true}!=null)return
            check(find(docs) {true}!=null)
            check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_BACK))
            if(awaitOrNull(setOf(app.packageName),2500) {
                    it.text?.toString()?.startsWith("로컬 파일 실험:")==true && find(docs) {true}==null
                }!=null)return
        }
        error("Picker did not return to original app")
    }
    private fun chooseFile(case:String,name:String) {
        openPicker(case)
        stageName("$case fixture or navigation")
        // Wait for actual UI: Recent may contain file, or drawer may already be
        // open on first ACTION_OPEN_DOCUMENT for audio. Prefer visible root.
        val item=await(docs) {fileNode(it,name) || downloadsRoot(it) || rootList(it) || drawerButton(it)}
        if(fileNode(item,name) && find(docs,::rootList)==null) {
            stageName("$case direct fixture click")
            click(item);return
        }
        if(drawerButton(item)) {
            stageName("$case show roots")
            // The drawer can populate during the preceding await; recheck before opening.
            if(find(docs,::downloadsRoot)==null && find(docs,::rootList)==null)click(item)
        }
        stageName("$case Downloads root")
        click(await(docs,15_000,::downloadsRoot))
        stageName("$case exact fixture")
        click(await(docs,20_000) {fileNode(it,name)})
    }
    private fun assertAggregate(case:String) {
        stageName("$case wait actual decode")
        val terminal=await(setOf(app.packageName),180_000) {
            val value=it.text?.toString().orEmpty()
            value.startsWith("실험 결과:") || value.startsWith("로컬 파일 권한 미확인") ||
                value.startsWith("설치된 오프라인 모델이 없거나") || value.startsWith("로컬 실험 실패")
        }
        val text=terminal.text?.toString().orEmpty()
        // Fixed reason/category only, never copy the full status or any text to logs.
        val reason=Regex("로컬 처리 분류: ([A-Z_]{1,24})/([A-Z_]{1,12})").find(text)
        val reasonCodes=setOf("COMPLETE","LIMIT","CANCEL","GRANT","EXTRACTOR_INIT","DESCRIPTOR","SIZE","TRACK",
            "MIME","DATA_SOURCE","CODEC_CREATE","CODEC_CONFIG","CODEC_START","INPUT_WAIT","INPUT_BUFFER",
            "SAMPLE_READ","SAMPLE_TRACK","SAMPLE_SIZE","SAMPLE_TIMESTAMP","INPUT_QUEUE","OUTPUT_WAIT",
            "OUTPUT_FORMAT","OUTPUT_BUFFER","OUTPUT_SIZE","PCM_CONSUME","OUTPUT_RELEASE","NO_PROGRESS",
            "NO_PCM","CORE_FINISH","ACTIVITY")
        val failureCodes=setOf("NONE","CODEC","SECURITY","IO","ARGUMENT","STATE","OTHER")
        val verifiedReason=reason?.takeIf {it.groupValues[1] in reasonCodes && it.groupValues[2] in failureCodes}
            ?.let {"${it.groupValues[1]}/${it.groupValues[2]}"}?:"UNSPECIFIED"
        stageName(when {
            text.startsWith("실험 결과: COMPLETED")->"$case validate aggregate"
            text.startsWith("로컬 파일 권한 미확인")->"$case local grant rejected"
            text.startsWith("설치된 오프라인 모델이 없거나")->"$case model unavailable"
            else->"$case decode unavailable $verifiedReason"
        })
        check(text.startsWith("실험 결과: COMPLETED") && verifiedReason=="COMPLETE/NONE")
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
            stageName("launch original app")
            awaitApp("로컬 파일 실험:")
            // Back out of actual system picker without selecting a file.
            cancelPicker()
            stageName("cancel picker same app")
            awaitApp("로컬 파일 실험:")
            assertPrivateState()
            chooseFile("wav","wk-replay-qa.wav")
            assertAggregate("wav")
            chooseFile("m4a","wk-replay-qa.m4a")
            assertAggregate("m4a")
            // A third selection deliberately cancels while model/codec work is in flight.
            chooseFile("cancel running","wk-replay-qa.m4a")
            stageName("cancel running expected model check")
            awaitApp("기존 로컬 받아쓰기 모델 검사 중")
            stageName("cancel running click")
            tapApp("실험 취소")
            awaitApp("취소됨")
            SystemClock.sleep(2_000)
            awaitApp("취소됨")
            // Backgrounding an active selected-file run must cancel; explicitly
            // reorder the same nonexported activity rather than start MainActivity.
            chooseFile("background running","wk-replay-qa.m4a")
            stageName("background running expected model check")
            awaitApp("기존 로컬 받아쓰기 모델 검사 중")
            stageName("background running home")
            check(ui.performGlobalAction(AccessibilityService.GLOBAL_ACTION_HOME))
            SystemClock.sleep(1_000)
            app.startActivity(Intent().setClassName(app,"kr.kivilab.appbot.ui.SelectedAudioReplayActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
            stageName("background running verify canceled")
            awaitApp("화면 전환으로 로컬 실험 취소됨")
            SystemClock.sleep(2_000)
            awaitApp("화면 전환으로 로컬 실험 취소됨")
            check(ime==Settings.Secure.getString(app.contentResolver,Settings.Secure.DEFAULT_INPUT_METHOD))
            assertPrivateState()
        } finally {runOnMainSync {activity.finish()}}
    }
}
