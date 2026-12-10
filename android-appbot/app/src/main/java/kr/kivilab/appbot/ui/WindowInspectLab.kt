package kr.kivilab.appbot.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import kr.kivilab.appbot.VisibleWindows
import kr.kivilab.appbot.WindowInspectFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
internal fun WindowInspectLab() {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    var expanded by remember { mutableStateOf(false) }
    var candidates by remember { mutableStateOf(emptyList<JSONObject>()) }
    var picked by remember { mutableStateOf<JSONObject?>(null) }
    var target by remember { mutableStateOf("저장") }
    var byId by remember { mutableStateOf(false) }
    var limit by remember { mutableStateOf("1200") }
    var keep by remember { mutableStateOf("권한 설명") }
    var report by remember { mutableStateOf<WindowInspectFormatter.Report?>(null) }
    var screenshot by remember { mutableStateOf<Bitmap?>(null) }
    var status by remember { mutableStateOf("기본값은 이 앱에 내장된 테스트 예시입니다.") }
    var busy by remember { mutableStateOf(false) }

    fun content(tool: String, key: JSONObject = JSONObject()): JSONObject {
        val call = VisibleWindows.call(ctx, tool, key)
        val first = call.getJSONArray("content").getJSONObject(0)
        if (call.optBoolean("isError")) {
            throw IllegalArgumentException(JSONObject(first.getString("text")).optString("error", "Android가 읽기를 거부했어요."))
        }
        return first
    }
    fun inspect() {
        val selected = picked
        val q = target
        val id = byId
        val budget = limit
        val include = keep
        if (busy) return
        busy = true
        report = null
        screenshot = null
        scope.launch {
            try {
                val (shown, image) = withContext(Dispatchers.IO) {
                    val meta = if (selected == null) WindowInspectFormatter.sample()
                    else JSONObject(content("a11y_window_tree", selected).getString("text"))
                    val result = WindowInspectFormatter.inspect(meta, q, id, budget, include)
                    val screenshot = if (selected == null || !VisibleWindows.captureEnabled(ctx)) null else runCatching {
                        val data = content("a11y_window_screenshot", selected).getString("data")
                        val bytes = Base64.decode(data, Base64.DEFAULT)
                        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                    }.getOrNull()
                    result to screenshot
                }
                status = if (selected == null) "로컬 예시 · 실제 창 아님" else "선택한 실제 창 · 읽기 전용"
                report = shown
                screenshot = image
            } catch (e: Exception) { status = e.message ?: "창을 검사하지 못했어요." }
            finally { busy = false }
        }
    }

    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            TextButton(onClick = {
                expanded = !expanded
                if (!expanded) { report = null; screenshot = null }
            }, enabled = !busy, modifier = Modifier.testTag("window_inspect_lab_open")) {
                Text(if (expanded) "인스펙트 테스트 닫기" else "인스펙트 테스트 열기")
            }
            if (!expanded) return@Column
            Row {
                TextButton(onClick = {
                    picked = null; target = "저장"; byId = false; report = null; screenshot = null
                    status = "로컬 예시 · 실제 창 아님"
                }, enabled = !busy) { Text("예시 창") }
                TextButton(onClick = {
                    if (!busy) {
                        busy = true
                        scope.launch {
                            try {
                                candidates = withContext(Dispatchers.IO) {
                                    val items = JSONObject(content("a11y_windows").getString("text")).getJSONArray("windows")
                                    (0 until minOf(items.length(),12)).map { items.getJSONObject(it) }
                                }
                                status = if (candidates.isEmpty()) "노출된 다른 앱 창이 없어요. 분할 화면에서 다시 확인하세요."
                                    else "검사할 창을 선택하세요."
                            } catch (e: Exception) { status = e.message ?: "창을 불러오지 못했어요." }
                            finally { busy = false }
                        }
                    }
                }, enabled = !busy, modifier = Modifier.testTag("window_inspect_load_windows")) { Text("실제 창 찾기") }
            }
            if (candidates.isNotEmpty()) Column(Modifier.heightIn(max = 140.dp).verticalScroll(rememberScrollState())) {
                candidates.forEach { item ->
                    val pkg = item.optString("packageName")
                    val display = item.optInt("displayId")
                    val window = item.optInt("windowId")
                    TextButton(onClick = {
                        picked = JSONObject().put("packageName",pkg).put("displayId",display).put("windowId",window)
                        target = ""; report = null; screenshot = null; status = "$pkg / 화면 $display / 창 $window"
                    }, enabled = !busy, modifier = Modifier.testTag("window_inspect_window_" + pkg)) { Text("$pkg / $display:$window") }
                }
            }
            OutlinedTextField(target, { target = it.take(240) }, enabled = !busy, singleLine = true, label = { Text("타깃") }, modifier = Modifier.testTag("window_inspect_target"))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("뷰 ID로 찾기 ")
                Switch(byId, { byId = it }, enabled = !busy)
            }
            OutlinedTextField(limit, { limit = it.take(9) }, enabled = !busy, singleLine = true,
                label = { Text("출력 예산 · 바이트") }, modifier = Modifier.testTag("window_inspect_budget"))
            Row {
                TextButton(onClick = { limit = "1200" }, modifier = Modifier.testTag("window_inspect_narrow"), enabled = !busy) { Text("1,200바이트") }
                TextButton(onClick = { limit = "4k" }, modifier = Modifier.testTag("window_inspect_wide"), enabled = !busy) { Text("4,000바이트") }
            }
            OutlinedTextField(keep, { keep = it.take(640) }, enabled = !busy, maxLines = 2, label = { Text("우선 남길 문구") })
            Button(onClick = ::inspect, enabled = !busy, modifier = Modifier.testTag("window_inspect_run")) {
                Text(if (busy) "읽는 중…" else "HTML 만들기")
            }
            Text(status, modifier = Modifier.testTag("window_inspect_source"))
            report?.let { r ->
                Text(r.bytes.toString() + "바이트 · 생략 " + r.omitted + "개", modifier = Modifier.testTag("window_inspect_report"))
                SelectionContainer {
                    Column(Modifier.fillMaxWidth(0.9f).heightIn(max = 180.dp).verticalScroll(rememberScrollState())) {
                        Text(r.html, fontFamily = FontFamily.Monospace, modifier = Modifier.testTag("window_inspect_html").fillMaxWidth())
                    }
                }
            }
            screenshot?.let { Image(it.asImageBitmap(), contentDescription = "선택한 앱의 원본 창", modifier = Modifier.fillMaxWidth()) }
        }
    }
}
