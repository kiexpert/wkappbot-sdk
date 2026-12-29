package kr.kivilab.appbot.wkweb

import kr.kivilab.appbot.wkweb.WkwebHost.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.UUID

/**
 * `wkweb` Kotlin host (WkwebHost.kt) contract tests — mirrors `experiments/wkweb/test_wkweb.mjs`
 * (PR #1565) for the 2nd stage: a11y-first canonical model, CDP ≡ Android projection (incl. refs),
 * the 5 verbs over the wk_host/1 JSONL envelope, gate pre-judgment (adapter calls 0 on deny),
 * stale refs, dangerous URL schemes, the secret/vault boundary (0 bytes in response/audit/err),
 * focus-theft refusal and forward-compatible unknown fields.
 */
class WkwebHostTest {
    // Runtime-generated secrets: never literals in this file.
    private val secret = "wkweb-pw-" + UUID.randomUUID().toString().replace("-", "")
    private val token = "wkweb-tok-" + UUID.randomUUID().toString().replace("-", "")
    private val inputValue = "sample-input-value"
    private val inputValueUpper = "SAMPLE-INPUT-VALUE"
    private val newValue = "new-input-value"
    private val fillValue = "fill-input-value"

    // ---------------------------------------------------------------------------------------
    // helpers
    // ---------------------------------------------------------------------------------------

    private fun parse(s: String): Json = WkwebHost.parseJson(s) ?: throw AssertionError("bad fixture JSON: $s")
    private fun objOf(s: String): Json.Obj = parse(s) as Json.Obj
    private fun stringify(v: Json): String = WkwebHost.stringify(v)

    private fun frame(id: Int, op: String, args: String = "{}", cap: String = "wkweb"): String =
        """{"v":1,"id":$id,"cap":"$cap","op":"$op","args":$args}"""

    private fun ok(r: Json.Obj): Boolean = (r.fields["ok"] as Json.Bool).value
    private fun errObj(r: Json.Obj): Json.Obj = r.fields["err"] as Json.Obj
    private fun errCode(r: Json.Obj): String? = (errObj(r).fields["code"] as? Json.Str)?.value
    private fun errMessage(r: Json.Obj): String? = (errObj(r).fields["message"] as? Json.Str)?.value
    private fun result(r: Json.Obj): Json.Obj = r.fields["result"] as Json.Obj
    private fun strAt(o: Json.Obj, k: String): String? = (o.fields[k] as? Json.Str)?.value
    private fun longAt(o: Json.Obj, k: String): Long = (o.fields[k] as Json.Num).whole!!
    private fun boolAt(o: Json.Obj, k: String): Boolean = (o.fields[k] as Json.Bool).value
    private fun arrAt(o: Json.Obj, k: String): List<Json> = (o.fields[k] as Json.Arr).items
    private fun objAt(o: Json.Obj, k: String): Json.Obj = o.fields[k] as Json.Obj
    private fun nodesOf(res: Json.Obj): List<Json.Obj> = arrAt(res, "nodes").map { it as Json.Obj }
    private fun refsOf(res: Json.Obj): List<String?> = nodesOf(res).map { strAt(it, "ref") }

    // ---------------------------------------------------------------------------------------
    // Fixtures: one login page expressed twice — raw CDP AX tree and raw Android node tree.
    // ---------------------------------------------------------------------------------------

    private fun cdpLoginNodes(secretValue: String): String = """
        [
          {"nodeId":"1","role":{"value":"RootWebArea"},"name":{"value":"로그인"},"childIds":["2","3","4","5","6","7","8"]},
          {"nodeId":"2","parentId":"1","role":{"value":"StaticText"},"name":{"value":"환영합니다"}},
          {"nodeId":"3","parentId":"1","role":{"value":"textbox"},"name":{"value":"이메일"},"value":{"value":"$inputValue"},"properties":[{"name":"editable","value":{"value":true}}]},
          {"nodeId":"4","parentId":"1","role":{"value":"textbox"},"name":{"value":"비밀번호"},"value":{"value":"$secretValue"},"inputType":"password","properties":[{"name":"editable","value":{"value":true}}]},
          {"nodeId":"5","parentId":"1","role":{"value":"checkbox"},"name":{"value":"기억하기"},"properties":[{"name":"checked","value":{"type":"tristate","value":"false"}}]},
          {"nodeId":"6","parentId":"1","role":{"value":"button"},"name":{"value":"로그인"}},
          {"nodeId":"7","parentId":"1","role":{"value":"link"},"name":{"value":"비밀번호 찾기"}},
          {"nodeId":"8","parentId":"1","role":{"value":"button"},"name":{"value":"비활성 버튼"},"properties":[{"name":"disabled","value":{"value":true}}]}
        ]
    """.trimIndent()

    private fun androidLoginNodes(secretValue: String): String = """
        [{
          "className":"android.webkit.WebView","contentDescription":"로그인","isVisibleToUser":true,
          "children":[
            {"className":"android.widget.TextView","text":"환영합니다","isVisibleToUser":true},
            {"className":"android.widget.EditText","hintText":"이메일","text":"$inputValue","isEditable":true,"isVisibleToUser":true,"isEnabled":true},
            {"className":"android.widget.EditText","hintText":"비밀번호","text":"$secretValue","isPassword":true,"isEditable":true,"isVisibleToUser":true,"isEnabled":true},
            {"className":"android.widget.CheckBox","text":"기억하기","isCheckable":true,"isChecked":false,"isVisibleToUser":true,"isEnabled":true},
            {"className":"android.widget.Button","text":"로그인","isVisibleToUser":true,"isEnabled":true},
            {"className":"android.widget.TextView","text":"비밀번호 찾기","isClickable":true,"isVisibleToUser":true,"isEnabled":true},
            {"className":"android.widget.Button","text":"비활성 버튼","isVisibleToUser":true,"isEnabled":false}
          ]
        }]
    """.trimIndent()

    /** Fake backend adapter with call counters + a configurable gate and audit sink. */
    private inner class Fake(val kind: String = "cdp", secretValue: String = secret) {
        val openCalls = ArrayList<String>()
        val clickCalls = ArrayList<WkwebHost.FlatNode>()
        val fillCalls = ArrayList<Pair<WkwebHost.FlatNode, String>>()
        val gateCalls = ArrayList<Json.Obj>()
        val audit = ArrayList<WkwebHost.AuditEntry>()
        var snapshotCalls = 0
            private set
        var curUrl = "https://example.com/login"
        var curTitle = "로그인"
        var nodes: String = when (kind) {
            "cdp" -> cdpLoginNodes(secretValue)
            "android" -> androidLoginNodes(secretValue)
            else -> """[{"role":"button","name":"수동"}]"""
        }
        var nodesJson: Json = parse(nodes)
        var throwOnFill: Throwable? = null
        var failSnapshot: Boolean = false
        var onFill: ((String) -> Unit)? = null
        var gateEnabled: Boolean = true
        var customGate: ((Json.Obj) -> Json)? = null
        var denyOps: Set<String> = emptySet()
        var gateThrowOp: String? = null

        val totalCalls: Int get() = openCalls.size + snapshotCalls + clickCalls.size + fillCalls.size

        val adapter: WkwebHost.Adapter = WkwebHost.Adapter(
            kind = kind,
            open = { url, _ -> openCalls.add(url); curUrl = url },
            snapshot = { _ ->
                snapshotCalls += 1
                if (failSnapshot) throw IllegalStateException("gone")
                WkwebHost.RawSnapshot(curUrl, curTitle, nodesJson)
            },
            click = { node, _ -> clickCalls.add(node) },
            fill = { node, value, _ ->
                fillCalls.add(node to value)
                onFill?.invoke(value)
                throwOnFill?.let { throw it }
            },
        )

        private val defaultGate: (Json.Obj) -> Json = { payload ->
            gateCalls.add(payload)
            val op = (payload.fields["op"] as? Json.Str)?.value
            if (op != null && op == gateThrowOp) throw IllegalStateException("gate exploded")
            if (op != null && op in denyOps) {
                objOf("""{"allow":false,"code":"ERR_APPROVAL_REQUIRED","message":"user_approval_required"}""")
            } else {
                objOf("""{"allow":true}""")
            }
        }

        fun host(
            vault: WkwebHost.Vault? = null,
            maxNodes: Int = WkwebHost.DEFAULT_MAX_NODES,
            session: String = "test-session",
            noGate: Boolean = false,
        ): WkwebHost.Host {
            val gateFn: ((Json.Obj) -> Json)? = customGate ?: if (!noGate && gateEnabled) defaultGate else null
            return WkwebHost.create(
                WkwebHost.Options(
                    adapter = adapter,
                    gate = gateFn,
                    vault = vault,
                    audit = { audit.add(it) },
                    session = session,
                    maxNodes = maxNodes,
                ),
            )
        }

        fun openedHost(vault: WkwebHost.Vault? = null): WkwebHost.Host {
            val h = host(vault)
            val r = h.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))
            if (!ok(r)) throw AssertionError("open failed: ${stringify(r)}")
            return h
        }
    }

    private fun urlArgs(url: String): String = stringify(Json.Obj(linkedMapOf("url" to Json.Str(url))))

    /** Copy an object with one field replaced (insertion order kept; a new key is appended). */
    private fun withField(o: Json.Obj, key: String, value: Json): Json.Obj {
        val m = LinkedHashMap(o.fields)
        m[key] = value
        return Json.Obj(m)
    }

    // =======================================================================================
    // A. Canonical a11y model + CDP / Android equivalence
    // =======================================================================================

    @Test
    fun a1_canonicalNodeSchemaHasFixedKeyOrderAndStateFields() {
        val node = WkwebHost.normalizeA11yNode(objOf("""{"role":"button","name":"저장","state":{"disabled":false}}"""))
        val json = node.toJson()
        assertEquals(listOf("ref", "role", "name", "state", "actions", "children"), json.fields.keys.toList())
        val stateJson = objAt(json, "state")
        assertEquals(WkwebHost.STATE_FIELDS, stateJson.fields.keys.toList())
        assertNull(node.ref)
        assertEquals("button", node.role)
        assertEquals("저장", node.name)
        assertEquals(listOf("click"), node.actions)
        assertTrue(node.children.isEmpty())
        assertNull(node.state.value)
    }

    @Test
    fun a2_cdpButtonEqualsAndroidButton() {
        val cdp = WkwebHost.projectCdpAxNode(
            objOf("""{"nodeId":"1","role":{"value":"button"},"name":{"value":"저장"},"properties":[{"name":"focusable","value":{"value":true}}]}"""),
            "x1",
        )
        val android = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.Button","text":"저장","isEnabled":true,"isVisibleToUser":true}"""),
            "x1",
        )
        assertEquals(cdp, android)
        assertEquals("x1", cdp!!.ref)
        assertEquals(listOf("click"), cdp.actions)
        assertEquals("button", android!!.role)
    }

    @Test
    fun a3_cdpTextboxEqualsAndroidEditText() {
        val cdp = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"textbox"},"name":{"value":"이메일"},"value":{"value":"$inputValue"},"properties":[{"name":"editable","value":{"value":true}}]}"""),
        )
        val android = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.EditText","hintText":"이메일","text":"$inputValue","isEditable":true,"isEnabled":true,"isVisibleToUser":true}"""),
        )
        assertEquals(cdp, android)
        assertTrue(cdp!!.state.editable)
        assertEquals(inputValue, cdp.state.value)
        assertEquals(listOf("fill"), cdp.actions)
        assertEquals("이메일", android!!.name)
    }

    @Test
    fun a4_cdpPasswordEqualsAndroidIsPasswordWithRedactedValue() {
        val cdp = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"textbox"},"name":{"value":"비밀번호"},"value":{"value":"$secret"},"inputType":"password","properties":[{"name":"editable","value":{"value":true}}]}"""),
        )
        val android = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.EditText","hintText":"비밀번호","text":"$secret","isPassword":true,"isEditable":true,"isEnabled":true,"isVisibleToUser":true}"""),
        )
        assertEquals(cdp, android)
        assertTrue(cdp!!.state.sensitive)
        assertEquals(WkwebHost.REDACTED, cdp.state.value)
        assertFalse(stringify(cdp.toJson()).contains(secret))
        assertEquals(listOf("fill"), cdp.actions)
    }

    @Test
    fun a5_cdpCheckboxEqualsAndroidCheckBoxTriStateParity() {
        val cdpChecked = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"checkbox"},"name":{"value":"기억하기"},"properties":[{"name":"checked","value":{"value":"true"}}]}"""),
        )
        val androidChecked = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.CheckBox","text":"기억하기","isCheckable":true,"isChecked":true,"isVisibleToUser":true,"isEnabled":true}"""),
        )
        assertEquals(cdpChecked, androidChecked)
        assertEquals(Json.Bool(true), cdpChecked!!.state.checked)
        assertEquals(listOf("click"), cdpChecked.actions)

        val cdpUnchecked = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"checkbox"},"name":{"value":"기억하기"},"properties":[{"name":"checked","value":{"value":"false"}}]}"""),
        )
        val androidUnchecked = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.CheckBox","text":"기억하기","isCheckable":true,"isChecked":false,"isVisibleToUser":true,"isEnabled":true}"""),
        )
        assertEquals(cdpUnchecked, androidUnchecked)
        assertEquals(Json.Bool(false), cdpUnchecked!!.state.checked)

        val mixed = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"checkbox"},"name":{"value":"일부"},"properties":[{"name":"checked","value":{"value":"mixed"}}]}"""),
        )
        assertEquals(Json.Str("mixed"), mixed!!.state.checked)
    }

    @Test
    fun a6_cdpDisabledButtonEqualsAndroidDisabledButton() {
        val cdp = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"button"},"name":{"value":"제출"},"properties":[{"name":"disabled","value":{"value":true}}]}"""),
        )
        val android = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.Button","text":"제출","isEnabled":false,"isVisibleToUser":true}"""),
        )
        assertEquals(cdp, android)
        assertTrue(cdp!!.state.disabled)
        assertTrue(cdp.actions.isEmpty())
    }

    @Test
    fun a7_cdpHeadingLinkImgStatictextEqualsAndroidClasses() {
        val headingCdp = WkwebHost.projectCdpAxNode(
            objOf("""{"role":{"value":"heading"},"name":{"value":"환영합니다"},"properties":[{"name":"level","value":{"value":1}}]}"""),
        )
        val headingAndroid = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.TextView","text":"환영합니다","isHeading":true,"isVisibleToUser":true}"""),
        )
        assertEquals(headingCdp, headingAndroid)
        assertEquals("heading", headingCdp!!.role)

        val linkCdp = WkwebHost.projectCdpAxNode(objOf("""{"role":{"value":"link"},"name":{"value":"더 보기"}}"""))
        val linkAndroid = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.TextView","text":"더 보기","isClickable":true,"isVisibleToUser":true}"""),
        )
        assertEquals(linkCdp, linkAndroid)
        assertEquals(listOf("click"), linkCdp!!.actions)

        val imgCdp = WkwebHost.projectCdpAxNode(objOf("""{"role":{"value":"image"},"name":{"value":"로고"}}"""))
        val imgAndroid = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.ImageView","contentDescription":"로고","isVisibleToUser":true}"""),
        )
        assertEquals(imgCdp, imgAndroid)
        assertEquals("img", imgCdp!!.role)

        val textCdp = WkwebHost.projectCdpAxNode(objOf("""{"role":{"value":"StaticText"},"name":{"value":"본문"}}"""))
        val textAndroid = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.TextView","text":"본문","isVisibleToUser":true}"""),
        )
        assertEquals(textCdp, textAndroid)
        assertTrue(textCdp!!.actions.isEmpty())
    }

    @Test
    fun a8_unknownFieldsIgnoredAndUnknownRolesMapToGeneric() {
        val node = WkwebHost.normalizeA11yNode(
            objOf(
                """{"role":"space_widget_9000","name":"위젯","due_date":"tomorrow","state":{"disabled":false,"future_flag":true,"checked":"mixed","expanded":"true"},"custom_payload":{"nested":[1,2,3]},"children":[{"role":"button","name":"자식","unknown_child_field":7}]}""",
            ),
        )
        assertEquals("generic", node.role)
        assertEquals(Json.Str("mixed"), node.state.checked)
        assertEquals(Json.Bool(true), node.state.expanded)
        val json = node.toJson()
        assertFalse(json.fields.containsKey("custom_payload"))
        assertFalse(json.fields.containsKey("due_date"))
        assertFalse(objAt(json, "state").fields.containsKey("future_flag"))
        assertEquals(1, node.children.size)
        assertEquals("자식", node.children[0].name)
    }

    @Test
    fun a9_normalizeIsIdempotentAndProvidedActionsCanOnlyRestrict() {
        val raw = objOf("""{"role":"button","name":"확인","state":{"disabled":false}}""")
        val once = WkwebHost.normalizeA11yNode(raw)
        val twice = WkwebHost.normalizeA11yNode(once.toJson())
        assertEquals(once, twice)
        val restricted = WkwebHost.normalizeA11yNode(objOf("""{"role":"button","name":"확인","actions":["click","invoke"]}"""))
        assertEquals(listOf("click"), restricted.actions)
        val forged = WkwebHost.normalizeA11yNode(objOf("""{"role":"statictext","name":"글","actions":["click"]}"""))
        assertTrue(forged.actions.isEmpty())
    }

    @Test
    fun a10_ignoredCdpIsNullHiddenAndroidKeepsFlagAndNotImportantIsNull() {
        assertNull(WkwebHost.projectCdpAxNode(objOf("""{"nodeId":"9","ignored":true,"role":{"value":"generic"}}""")))
        val hidden = WkwebHost.projectAndroidNode(
            objOf("""{"className":"android.widget.Button","text":"숨김","isVisibleToUser":false,"isEnabled":true}"""),
        )!!
        assertTrue(hidden.state.hidden)
        assertTrue(hidden.actions.isEmpty())
        assertNull(WkwebHost.projectAndroidNode(objOf("""{"className":"android.widget.Button","isImportantForAccessibility":false}""")))
    }

    @Test
    fun a11_wholeTreeCdpEqualsAndroidIncludingRefs() {
        val cdp = WkwebHost.projectCdpAxTree(parse(cdpLoginNodes(secret)), generation = 1)
        val android = WkwebHost.projectAndroidTree(parse(androidLoginNodes(secret)), generation = 1)
        assertEquals(cdp.flat, android.flat)
        assertEquals(cdp.roots, android.roots)
        assertEquals(
            stringify(Json.Arr(cdp.flat.map { it.toSnapshotJson() })),
            stringify(Json.Arr(android.flat.map { it.toSnapshotJson() })),
        )
        assertEquals(
            listOf("e1g1", "e2g1", "e3g1", "e4g1", "e5g1", "e6g1", "e7g1", "e8g1"),
            cdp.flat.map { it.ref },
        )
        assertEquals(listOf(0, 1, 1, 1, 1, 1, 1, 1), cdp.flat.map { it.depth })
        assertEquals("document", cdp.flat[0].role)
        assertEquals("statictext", cdp.flat[1].role)
        assertEquals(WkwebHost.REDACTED, cdp.flat[3].state.value)
        assertFalse(stringify(Json.Arr(cdp.flat.map { it.toSnapshotJson() })).contains(secret))
        assertFalse(cdp.truncated)
        assertEquals(8, cdp.byRef.size)
    }

    @Test
    fun a12_cdpIgnoredWrapperLiftsChildrenAndCyclesStop() {
        val nodes = parse(
            """[
              {"nodeId":"1","role":{"value":"RootWebArea"},"name":{"value":"문서"},"childIds":["2"]},
              {"nodeId":"2","parentId":"1","ignored":true,"childIds":["3"]},
              {"nodeId":"3","parentId":"2","role":{"value":"button"},"name":{"value":"확인"}}
            ]""",
        )
        val r = WkwebHost.projectCdpAxTree(nodes, generation = 2)
        assertEquals(
            listOf(listOf("e1g2", "document", "문서", "0"), listOf("e2g2", "button", "확인", "1")),
            r.flat.map { listOf(it.ref, it.role, it.name, it.depth.toString()) },
        )
        val cyclic = parse(
            """[
              {"nodeId":"1","role":{"value":"button"},"name":{"value":"A"},"childIds":["2"]},
              {"nodeId":"2","parentId":"1","role":{"value":"button"},"name":{"value":"B"},"childIds":["1"]}
            ]""",
        )
        val rc = WkwebHost.projectCdpAxTree(cyclic, generation = 1)
        assertEquals(2, rc.flat.size)
    }

    @Test
    fun a13_treeTruncationAtMaxNodesKeepsContiguousRefsAndFlagsTruncated() {
        val nodes = parse(
            """[
              {"nodeId":"1","role":{"value":"RootWebArea"},"name":{"value":"목록"},"childIds":["2","3","4","5"]},
              {"nodeId":"2","parentId":"1","role":{"value":"button"},"name":{"value":"항목 2"}},
              {"nodeId":"3","parentId":"1","role":{"value":"button"},"name":{"value":"항목 3"}},
              {"nodeId":"4","parentId":"1","role":{"value":"button"},"name":{"value":"항목 4"}},
              {"nodeId":"5","parentId":"1","role":{"value":"button"},"name":{"value":"항목 5"}}
            ]""",
        )
        val r = WkwebHost.projectCdpAxTree(nodes, generation = 3, maxNodes = 3)
        assertEquals(3, r.flat.size)
        assertEquals(listOf("e1g3", "e2g3", "e3g3"), r.flat.map { it.ref })
        assertTrue(r.truncated)
    }

    @Test
    fun a14_cdpTreeWithoutParentIdYieldsOneRootDrivenByChildIds() {
        val nodes = parse(
            """[
              {"nodeId":"1","role":{"value":"RootWebArea"},"name":{"value":"문서"},"childIds":["2","3"]},
              {"nodeId":"2","role":{"value":"button"},"name":{"value":"확인"}},
              {"nodeId":"3","role":{"value":"link"},"name":{"value":"도움말"}}
            ]""",
        )
        val r = WkwebHost.projectCdpAxTree(nodes, generation = 1)
        assertEquals(
            listOf(listOf("e1g1", "document", "0"), listOf("e2g1", "button", "1"), listOf("e3g1", "link", "1")),
            r.flat.map { listOf(it.ref, it.role, it.depth.toString()) },
        )
        assertEquals(1, r.roots.size)
        assertEquals(2, r.roots[0].children.size)
    }

    // =======================================================================================
    // B. Host 5 verbs over JSONL
    // =======================================================================================

    @Test
    fun b1_openRoutesThroughGateAndAdapterToSnapshot() {
        val fake = Fake("cdp")
        val host = fake.host()
        val r = host.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))
        assertTrue(stringify(r), ok(r))
        assertEquals(WkwebHost.RESPONSE_FIELDS, r.fields.keys.toList())
        val res = result(r)
        assertEquals(1L, longAt(res, "generation"))
        assertEquals("https://example.com/login", strAt(res, "url"))
        assertEquals("로그인", strAt(res, "title"))
        assertEquals(8L, longAt(res, "count"))
        assertFalse(boolAt(res, "truncated"))
        assertEquals(listOf("e1g1", "e2g1", "e3g1", "e4g1", "e5g1", "e6g1", "e7g1", "e8g1"), refsOf(res))
        assertEquals(listOf("https://example.com/login"), fake.openCalls)
        assertEquals(1, fake.snapshotCalls)
        assertEquals(1, fake.gateCalls.size)
        assertEquals("open", strAt(fake.gateCalls[0], "op"))
        assertEquals("https://example.com", strAt(fake.gateCalls[0], "target"))
        assertEquals(1, fake.audit.size)
        assertEquals("allow", fake.audit[0].decision)
        assertEquals("https://example.com", fake.audit[0].target)
        assertEquals("open", fake.audit[0].op)
        assertFalse(stringify(fake.audit[0].toJson()).contains(inputValue))
    }

    @Test
    fun b2_stateRefreshesSnapshotFromAdapterAndBumpsGeneration() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        val r2 = host.dispatch(frame(2, "state", "{}"))
        assertTrue(ok(r2))
        val res = result(r2)
        assertEquals(2L, longAt(res, "generation"))
        assertEquals("e1g2", refsOf(res)[0])
        assertEquals(2, fake.snapshotCalls)
        assertEquals(2, host.generation)
    }

    @Test
    fun b3_findMatchesTextNameRoleRegexAndHidesSensitiveValues() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        fun find(args: String): Json.Obj = host.dispatch(frame(9, "find", args))

        val byText = find("""{"text":"로그인"}""")
        assertTrue(ok(byText))
        assertEquals(2L, longAt(result(byText), "total"))
        assertEquals(
            listOf("button", "document"),
            arrAt(result(byText), "matches").map { strAt(it as Json.Obj, "role")!! }.sorted(),
        )

        val byRole = find("""{"role":"textbox"}""")
        assertEquals(2L, longAt(result(byRole), "total"))
        val roleMatches = arrAt(result(byRole), "matches").map { it as Json.Obj }
        assertEquals(listOf("비밀번호", "이메일"), roleMatches.map { strAt(it, "name")!! }.sorted())
        assertTrue(roleMatches.all { (it.fields["actions"] as Json.Arr).items.map { a -> (a as Json.Str).value }.contains("fill") })

        val byName = find("""{"role":"button","name":"로그인"}""")
        assertEquals(1L, longAt(result(byName), "count"))
        assertEquals("e6g1", strAt(arrAt(result(byName), "matches")[0] as Json.Obj, "ref"))

        val byValue = find("""{"text":"$inputValueUpper","caseSensitive":false}""")
        assertEquals(1L, longAt(result(byValue), "count"))
        assertEquals("이메일", strAt(arrAt(result(byValue), "matches")[0] as Json.Obj, "name"))

        val sensitiveValue = find(stringify(Json.Obj(linkedMapOf("text" to Json.Str(secret)))))
        assertEquals(0L, longAt(result(sensitiveValue), "count"))
        assertFalse(stringify(sensitiveValue).contains(secret))

        val byRegex = find("""{"regex":"^비밀번호"}""")
        assertEquals(2L, longAt(result(byRegex), "total"))

        val badRegex = find("""{"regex":"("}""")
        assertFalse(ok(badRegex))
        assertEquals(WkwebHost.ERR_ARGS, errCode(badRegex))

        val badLimit = find("""{"limit":0}""")
        assertEquals(WkwebHost.ERR_ARGS, errCode(badLimit))

        val limited = find("""{"role":"button","limit":1}""")
        assertEquals(2L, longAt(result(limited), "total"))
        assertEquals(1L, longAt(result(limited), "count"))

        val visibleOnly = find("""{"role":"statictext"}""")
        assertEquals(1L, longAt(result(visibleOnly), "count"))
    }

    @Test
    fun b4_findBeforeSnapshotFailsWithNoSnapshotAndZeroAdapterCalls() {
        val fake = Fake("cdp")
        val host = fake.host()
        val r = host.dispatch(frame(3, "find", """{"text":"x"}"""))
        assertFalse(ok(r))
        assertEquals(WkwebHost.ERR_NO_SNAPSHOT, errCode(r))
        assertEquals(0, fake.totalCalls)
        assertEquals(0, host.generation)
    }

    @Test
    fun b5_clickGatesCallsAdapterAndRotatesRefs() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        val found = host.dispatch(frame(2, "find", """{"role":"button","name":"로그인"}"""))
        val ref = strAt(arrAt(result(found), "matches")[0] as Json.Obj, "ref")!!
        val r = host.dispatch(frame(3, "click", stringify(Json.Obj(linkedMapOf("ref" to Json.Str(ref))))))
        assertTrue(stringify(r), ok(r))
        assertEquals(WkwebHost.RESPONSE_FIELDS, r.fields.keys.toList())
        val res = result(r)
        assertTrue(boolAt(res, "clicked"))
        assertEquals(ref, strAt(res, "ref"))
        assertEquals(2L, longAt(res, "generation"))
        assertEquals("e1g2", refsOf(res)[0])
        assertEquals(1, fake.clickCalls.size)
        assertEquals(ref, fake.clickCalls[0].ref)
        assertEquals("button", fake.clickCalls[0].role)
        assertEquals("로그인", fake.clickCalls[0].name)
        assertEquals(2, fake.snapshotCalls)
        val lastGate = fake.gateCalls.last()
        assertEquals("click", strAt(lastGate, "op"))
        assertEquals(ref, strAt(objAt(lastGate, "node"), "ref"))
    }

    @Test
    fun b6_fillNonSensitivePassesValueWithoutEchoOrAudit() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        val found = host.dispatch(frame(2, "find", """{"role":"textbox","name":"이메일"}"""))
        val ref = strAt(arrAt(result(found), "matches")[0] as Json.Obj, "ref")!!
        val args = stringify(Json.Obj(linkedMapOf("ref" to Json.Str(ref), "value" to Json.Str(newValue))))
        val r = host.dispatch(frame(3, "fill", args))
        assertTrue(stringify(r), ok(r))
        val res = result(r)
        assertTrue(boolAt(res, "filled"))
        assertEquals("value", strAt(res, "via"))
        assertEquals(2L, longAt(res, "generation"))
        assertEquals(1, fake.fillCalls.size)
        assertEquals(newValue, fake.fillCalls[0].second)
        assertEquals("textbox", fake.fillCalls[0].first.role)
        val g = fake.gateCalls.last()
        assertEquals("fill", strAt(g, "op"))
        assertFalse(objAt(g, "args").fields.containsKey("value"))
        assertEquals(newValue.toByteArray(Charsets.UTF_8).size.toLong(), longAt(g, "value_bytes"))
        assertFalse(stringify(r).contains(newValue))
        assertFalse(stringify(Json.Arr(fake.audit.map { it.toJson() })).contains(newValue))
        assertEquals(newValue.toByteArray(Charsets.UTF_8).size, fake.audit.last().valueBytes)
    }

    @Test
    fun b7_androidAdapterThroughSameHostEqualsCdpHostResult() {
        val cdp = Fake("cdp")
        val cdpHost = cdp.host()
        val cdpRes = cdpHost.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))

        val android = Fake("android")
        val androidHost = android.host()
        val androidRes = androidHost.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))

        assertTrue(ok(cdpRes))
        assertTrue(ok(androidRes))
        assertEquals(stringify(result(cdpRes)), stringify(result(androidRes)))

        val f1 = cdpHost.dispatch(frame(2, "find", """{"role":"checkbox"}"""))
        val f2 = androidHost.dispatch(frame(2, "find", """{"role":"checkbox"}"""))
        assertEquals(stringify(result(f1)), stringify(result(f2)))

        val c1 = cdpHost.dispatch(frame(3, "click", """{"ref":"e6g1"}"""))
        val c2 = androidHost.dispatch(frame(3, "click", """{"ref":"e6g1"}"""))
        assertTrue(ok(c1))
        assertTrue(ok(c2))
        assertEquals(stringify(result(c1)), stringify(result(c2)))
        assertEquals(cdp.clickCalls[0], android.clickCalls[0])
    }

    @Test
    fun b8_unknownFieldsInEnvelopeAndArgsAreIgnored() {
        val fake = Fake("cdp")
        val host = fake.host()
        val r = host.dispatch(
            """{"v":1,"id":"req-77","cap":"wkweb","op":"open","args":{"url":"https://example.com/login","future_option":{"deep":[1,2]}},"trace_id":"abc","client":{"name":"future-agent"}}""",
        )
        assertTrue(stringify(r), ok(r))
        assertEquals("req-77", strAt(r, "id"))
        assertEquals(1, fake.openCalls.size)
        val s = host.dispatch("""{"v":1,"id":78,"cap":"wkweb","op":"state","args":{},"future":true}""")
        assertTrue(ok(s))
    }

    @Test
    fun b9_capAliasAcceptedUnknownCapAndOpRefused() {
        val fake = Fake("cdp")
        val host = fake.host()
        val viaAlias = host.dispatch(frame(1, "open", """{"url":"https://example.com/login"}""", cap = "web"))
        assertTrue(ok(viaAlias))
        val viaCanon = host.dispatch(frame(2, "state", "{}"))
        assertTrue(ok(viaCanon))

        val wrongCap = host.dispatch(frame(3, "state", "{}", cap = "browser"))
        assertFalse(ok(wrongCap))
        assertEquals(WkwebHost.ERR_UNSUPPORTED_CAP, errCode(wrongCap))
        assertEquals("cap", strAt(errObj(wrongCap), "scope"))

        val before = fake.totalCalls
        val wrongOp = host.dispatch(frame(4, "tap", "{}"))
        assertEquals(WkwebHost.ERR_UNSUPPORTED_CAP, errCode(wrongOp))
        assertEquals("op", strAt(errObj(wrongOp), "scope"))
        assertEquals(before, fake.totalCalls)
    }

    @Test
    fun b10_canonicalAdapterProjectsCanonicalNodes() {
        val fake = Fake("canonical")
        val host = fake.openedHost()
        val snap = host.snapshot
        assertEquals(1L, longAt(snap, "generation"))
        assertEquals(1L, longAt(snap, "count"))
        val node = nodesOf(snap)[0]
        assertEquals("e1g1", strAt(node, "ref"))
        assertEquals("button", strAt(node, "role"))
        assertEquals("수동", strAt(node, "name"))
        assertEquals(1, (node.fields["actions"] as Json.Arr).items.size)
    }

    // =======================================================================================
    // C. JSONL envelope (wk_host/1 rules)
    // =======================================================================================

    @Test
    fun c1_handleLineRoundTripFixedKeyOrderOneLine() {
        val fake = Fake("cdp")
        val host = fake.host()
        val line = host.handleLine("""{"v":1,"id":10,"cap":"wkweb","op":"open","args":{"url":"https://example.com/login"}}""")
        assertFalse(line.contains("\n"))
        assertTrue(line.startsWith("{\"v\":1,\"id\":10,\"ok\":true,\"result\":"))
        val parsed = parse(line) as Json.Obj
        assertEquals(WkwebHost.RESPONSE_FIELDS, parsed.fields.keys.toList())
        assertTrue(ok(parsed))
    }

    @Test
    fun c2_malformedFrameErrors() {
        val fake = Fake("cdp")
        val host = fake.host()

        val parseErr = host.dispatch("{broken")
        assertFalse(ok(parseErr))
        assertEquals(WkwebHost.ERR_PARSE, errCode(parseErr))
        assertEquals(Json.Null, parseErr.fields["id"])
        assertEquals(WkwebHost.RESPONSE_FIELDS, parseErr.fields.keys.toList())

        val arrFrame = host.dispatch("[1,2,3]")
        assertEquals(WkwebHost.ERR_FRAME, errCode(arrFrame))

        val badId = host.dispatch(objOf("""{"v":1,"id":{},"cap":"wkweb","op":"state"}"""))
        assertEquals(WkwebHost.ERR_FRAME, errCode(badId))
        assertEquals(Json.Null, badId.fields["id"])

        val noVersion = host.dispatch(objOf("""{"id":1,"cap":"wkweb","op":"state","args":{}}"""))
        assertEquals(WkwebHost.ERR_FRAME, errCode(noVersion))

        val v2 = host.dispatch(objOf("""{"v":2,"id":2,"cap":"wkweb","op":"state","args":{}}"""))
        assertEquals(WkwebHost.ERR_VERSION, errCode(v2))
        assertEquals("[1]", stringify(errObj(v2).fields["supported_versions"]!!))
        assertEquals(1L, longAt(v2, "v"))

        val badArgs = host.dispatch(objOf("""{"v":1,"id":3,"cap":"wkweb","op":"state","args":[]}"""))
        assertEquals(WkwebHost.ERR_FRAME, errCode(badArgs))

        val badOpType = host.dispatch(objOf("""{"v":1,"id":4,"cap":"wkweb","op":5,"args":{}}"""))
        assertEquals(WkwebHost.ERR_FRAME, errCode(badOpType))

        assertEquals(0, fake.totalCalls)
    }

    // =======================================================================================
    // D. Harness gate (pre-judgment; adapter calls 0 on deny)
    // =======================================================================================

    @Test
    fun d1_gateDenyLeavesAdapterCallsZeroAndPropagatesGateCode() {
        // open deny
        val openFake = Fake("cdp").apply { denyOps = setOf("open") }
        val openHost = openFake.host()
        val r = openHost.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))
        assertFalse(ok(r))
        assertEquals("ERR_APPROVAL_REQUIRED", errCode(r))
        assertEquals("user_approval_required", errMessage(r))
        assertEquals(0, openFake.totalCalls)
        assertEquals(1, openFake.gateCalls.size)
        assertEquals("deny", openFake.audit[0].decision)
        assertEquals("ERR_APPROVAL_REQUIRED", openFake.audit[0].err)
        assertEquals(0, openHost.generation)

        // click deny
        val clickFake = Fake("cdp").apply { denyOps = setOf("click") }
        val clickHost = clickFake.openedHost()
        val before = clickFake.totalCalls
        val c = clickHost.dispatch(frame(2, "click", """{"ref":"e6g1"}"""))
        assertFalse(ok(c))
        assertEquals("ERR_APPROVAL_REQUIRED", errCode(c))
        assertEquals(0, clickFake.clickCalls.size)
        assertEquals(1, clickFake.snapshotCalls)
        assertEquals(before, clickFake.totalCalls)
        assertEquals(1, clickHost.generation)
        assertEquals("deny", clickFake.audit.last().decision)
        assertEquals("e6g1", clickFake.audit.last().ref)
        assertEquals("click", strAt(clickFake.gateCalls.last(), "op"))

        // fill deny
        val fillFake = Fake("cdp").apply { denyOps = setOf("fill") }
        val fillHost = fillFake.openedHost()
        val beforeFill = fillFake.totalCalls
        val f = fillHost.dispatch(frame(3, "fill", """{"ref":"e3g1","value":"$fillValue"}"""))
        assertFalse(ok(f))
        assertEquals("ERR_APPROVAL_REQUIRED", errCode(f))
        assertEquals(0, fillFake.fillCalls.size)
        assertEquals(beforeFill, fillFake.totalCalls)
        assertEquals(1, fillHost.generation)

        // state deny
        val stateFake = Fake("cdp").apply { denyOps = setOf("state") }
        val stateHost = stateFake.openedHost()
        val s = stateHost.dispatch(frame(4, "state", "{}"))
        assertFalse(ok(s))
        assertEquals(1, stateFake.snapshotCalls)
        assertEquals(2, stateFake.totalCalls)
        assertEquals(1, stateHost.generation)
    }

    @Test
    fun d2_throwingGateFailsClosedAndMissingGateDefaultsToDeny() {
        val fake = Fake("cdp").apply { gateThrowOp = "click" }
        val host = fake.openedHost()
        val before = fake.totalCalls
        val r = host.dispatch(frame(5, "click", """{"ref":"e6g1"}"""))
        assertFalse(ok(r))
        assertEquals(WkwebHost.ERR_GATE_DENIED, errCode(r))
        assertEquals(before, fake.totalCalls)

        val missing = Fake("cdp").apply { gateEnabled = false }
        val missingHost = missing.host()
        val m = missingHost.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))
        assertFalse(ok(m))
        assertEquals(WkwebHost.ERR_GATE_DENIED, errCode(m))
        assertEquals(0, missing.totalCalls)

        // A gate that returns literal `true` also allows.
        val boolGate = Fake("cdp").apply { customGate = { Json.Bool(true) } }
        val okHost = boolGate.host()
        assertTrue(ok(okHost.dispatch(frame(1, "open", """{"url":"https://example.com/login"}"""))))
    }

    // =======================================================================================
    // E. Stale refs, action rules, ref validation
    // =======================================================================================

    @Test
    fun e1_staleRefAfterRefreshAndAfterClickIsRefusedWithZeroAdapterCalls() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        val stateRes = host.dispatch(frame(2, "state", "{}"))
        assertEquals(2L, longAt(result(stateRes), "generation"))
        val before = fake.totalCalls
        val r = host.dispatch(frame(3, "click", """{"ref":"e6g1"}"""))
        assertFalse(ok(r))
        assertEquals(WkwebHost.ERR_STALE_REF, errCode(r))
        assertEquals(0, fake.clickCalls.size)
        assertEquals(before, fake.totalCalls)
        assertEquals(2, host.generation)

        val fresh = Fake("cdp")
        val freshHost = fresh.openedHost()
        val first = freshHost.dispatch(frame(2, "click", """{"ref":"e6g1"}"""))
        assertTrue(ok(first))
        assertEquals(2L, longAt(result(first), "generation"))
        val again = freshHost.dispatch(frame(3, "click", """{"ref":"e6g1"}"""))
        assertFalse(ok(again))
        assertEquals(WkwebHost.ERR_STALE_REF, errCode(again))
        assertEquals(1, fresh.clickCalls.size)
        val newRef = freshHost.dispatch(frame(4, "click", """{"ref":"e6g2"}"""))
        assertTrue(ok(newRef))
    }

    @Test
    fun e2_unknownRefsActionRulesAndNoSnapshotAreRefusedBeforeAdapter() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        val before = fake.totalCalls
        for (ref in listOf("e999g1", "not-a-ref", "e0g1", "e6g0", "e6g999")) {
            val r = host.dispatch(frame(7, "click", stringify(Json.Obj(linkedMapOf("ref" to Json.Str(ref))))))
            assertFalse("ref $ref must be refused", ok(r))
            assertTrue(
                "ref $ref code ${errCode(r)}",
                errCode(r) == WkwebHost.ERR_UNKNOWN_REF || errCode(r) == WkwebHost.ERR_STALE_REF,
            )
        }
        val missing = host.dispatch(frame(8, "click", "{}"))
        assertEquals(WkwebHost.ERR_ARGS, errCode(missing))
        assertEquals(before, fake.totalCalls)

        // action rules: click on statictext / disabled button; fill on button
        val clickStatic = host.dispatch(frame(2, "click", """{"ref":"e2g1"}"""))
        assertEquals(WkwebHost.ERR_ACTION_NOT_ALLOWED, errCode(clickStatic))
        val clickDisabled = host.dispatch(frame(3, "click", """{"ref":"e8g1"}"""))
        assertEquals(WkwebHost.ERR_ACTION_NOT_ALLOWED, errCode(clickDisabled))
        val fillButton = host.dispatch(frame(4, "fill", """{"ref":"e6g1","value":"x"}"""))
        assertEquals(WkwebHost.ERR_ACTION_NOT_ALLOWED, errCode(fillButton))
        assertEquals(before, fake.totalCalls)
        assertEquals(0, fake.clickCalls.size)
        assertEquals(0, fake.fillCalls.size)

        // no snapshot
        val empty = Fake("cdp")
        val emptyHost = empty.host()
        val c = emptyHost.dispatch(frame(1, "click", """{"ref":"e1g1"}"""))
        assertEquals(WkwebHost.ERR_NO_SNAPSHOT, errCode(c))
        val f = emptyHost.dispatch(frame(2, "fill", """{"ref":"e1g1","value":"x"}"""))
        assertEquals(WkwebHost.ERR_NO_SNAPSHOT, errCode(f))
        assertEquals(0, empty.totalCalls)
    }

    // =======================================================================================
    // F. Secret boundary (vault only, 0 bytes in audit / response / errors)
    // =======================================================================================

    @Test
    fun f1_sensitiveFieldWithPlaintextValueIsRefused() {
        val fake = Fake("cdp")
        val host = fake.openedHost()
        val before = fake.totalCalls
        val args = stringify(Json.Obj(linkedMapOf("ref" to Json.Str("e4g1"), "value" to Json.Str(secret))))
        val r = host.dispatch(frame(2, "fill", args))
        assertFalse(ok(r))
        assertEquals(WkwebHost.ERR_SECRET_FORBIDDEN, errCode(r))
        assertEquals(0, fake.fillCalls.size)
        assertEquals(before, fake.totalCalls)
        assertFalse(stringify(r).contains(secret))
        assertFalse(stringify(Json.Arr(fake.audit.map { it.toJson() })).contains(secret))
        assertFalse(fake.audit.last().secret)
    }

    @Test
    fun f2_vaultSecretReachesAdapterOnlyAndNeverLeaks() {
        val vaultCalls = ArrayList<String>()
        val vault = WkwebHost.Vault { handle ->
            vaultCalls.add(handle)
            if (handle == "login_password") secret else null
        }
        val fake = Fake("cdp")
        val host = fake.openedHost(vault)
        val r = host.dispatch(frame(2, "fill", """{"ref":"e4g1","vault":"login_password"}"""))
        assertTrue(stringify(r), ok(r))
        val res = result(r)
        assertTrue(boolAt(res, "filled"))
        assertEquals("vault", strAt(res, "via"))
        assertEquals(2L, longAt(res, "generation"))
        assertEquals(1, fake.fillCalls.size)
        assertEquals(secret, fake.fillCalls[0].second)
        assertEquals("textbox", fake.fillCalls[0].first.role)
        assertEquals(listOf("login_password"), vaultCalls)

        val gatePayload = fake.gateCalls.last()
        assertEquals("login_password", strAt(gatePayload, "vault"))
        assertFalse(objAt(gatePayload, "args").fields.containsKey("value"))
        assertEquals(Json.Null, gatePayload.fields["value_bytes"])
        assertFalse(stringify(gatePayload).contains(secret))
        assertFalse(stringify(r).contains(secret))

        val auditJson = stringify(Json.Arr(fake.audit.map { it.toJson() }))
        assertFalse(auditJson.contains(secret))
        val entry = fake.audit.last()
        assertTrue(entry.secret)
        assertEquals(secret.toByteArray(Charsets.UTF_8).size, entry.valueBytes)
        assertEquals("e4g1", entry.ref)
        assertEquals("allow", entry.decision)
        assertFalse(auditJson.contains("login_password"))
    }

    @Test
    fun f3_vaultUnavailableAndAdapterErrorNeverLeak() {
        val missingFake = Fake("cdp")
        val missingHost = missingFake.openedHost(WkwebHost.Vault { null })
        val before = missingFake.totalCalls
        val missing = missingHost.dispatch(frame(2, "fill", """{"ref":"e4g1","vault":"nope"}"""))
        assertFalse(ok(missing))
        assertEquals(WkwebHost.ERR_VAULT_UNAVAILABLE, errCode(missing))
        assertEquals(before, missingFake.totalCalls)

        val throwingFake = Fake("cdp")
        val throwingHost = throwingFake.openedHost(WkwebHost.Vault { throw IllegalStateException("vault boom $secret") })
        val r2 = throwingHost.dispatch(frame(3, "fill", """{"ref":"e4g1","vault":"login_password"}"""))
        assertEquals(WkwebHost.ERR_VAULT_UNAVAILABLE, errCode(r2))
        assertEquals(0, throwingFake.fillCalls.size)
        assertFalse(stringify(r2).contains(secret))
        assertFalse(stringify(Json.Arr(throwingFake.audit.map { it.toJson() })).contains(secret))

        val noVaultFake = Fake("cdp")
        val noVaultHost = noVaultFake.openedHost()
        val r3 = noVaultHost.dispatch(frame(4, "fill", """{"ref":"e4g1","vault":"login_password"}"""))
        assertEquals(WkwebHost.ERR_VAULT_UNAVAILABLE, errCode(r3))
        assertEquals(0, noVaultFake.fillCalls.size)

        // Adapter error: its message (which could contain a secret) is never forwarded.
        val errFake = Fake("cdp")
        val errHost = errFake.openedHost(WkwebHost.Vault { if (it == "login_password") secret else null })
        errFake.throwOnFill = IllegalStateException("backend failed for token $secret")
        val r4 = errHost.dispatch(frame(2, "fill", """{"ref":"e4g1","vault":"login_password"}"""))
        assertFalse(ok(r4))
        assertEquals(WkwebHost.ERR_ADAPTER, errCode(r4))
        assertEquals("adapter_error", errMessage(r4))
        assertFalse(stringify(r4).contains(secret))
        assertFalse(stringify(r4).contains("backend failed"))
        assertFalse(stringify(Json.Arr(errFake.audit.map { it.toJson() })).contains(secret))
        assertEquals(1, errHost.generation)
    }

    @Test
    fun f4_fillArgValidationVaultInjectionAndValueLimit() {
        val fake = Fake("cdp")
        val host = fake.openedHost(WkwebHost.Vault { if (it == "tok") token else null })
        val before = fake.totalCalls

        val both = host.dispatch(frame(2, "fill", """{"ref":"e4g1","value":"x","vault":"login_password"}"""))
        assertEquals(WkwebHost.ERR_ARGS, errCode(both))
        val neither = host.dispatch(frame(3, "fill", """{"ref":"e4g1"}"""))
        assertEquals(WkwebHost.ERR_ARGS, errCode(neither))
        val badHandle = host.dispatch(frame(4, "fill", """{"ref":"e4g1","vault":"../etc/passwd"}"""))
        assertEquals(WkwebHost.ERR_ARGS, errCode(badHandle))
        assertEquals(before, fake.totalCalls)

        // A vault handle works on a non-sensitive field too; the token never echoes.
        val okFill = host.dispatch(frame(5, "fill", """{"ref":"e3g1","vault":"tok"}"""))
        assertTrue(stringify(okFill), ok(okFill))
        assertEquals(token, fake.fillCalls[0].second)
        assertFalse(stringify(Json.Arr(fake.audit.map { it.toJson() })).contains(token))

        val tooLong = host.dispatch(frame(6, "fill", stringify(Json.Obj(linkedMapOf("ref" to Json.Str("e3g2"), "value" to Json.Str("x".repeat(8193)))))))
        assertEquals(WkwebHost.ERR_LIMIT, errCode(tooLong))
    }

    // =======================================================================================
    // G. open URL scheme guard
    // =======================================================================================

    @Test
    fun g1_dangerousSchemesRefusedBeforeGateAndAdapter() {
        val fake = Fake("cdp")
        val host = fake.host()
        val bad = listOf(
            "javascript:alert(1)", "JAVASCRIPT:alert(1)", "file:///etc/passwd", "data:text/html,<h1>x</h1>",
            "vbscript:msgbox(1)", "about:blank", "blob:https://example.com/1", "chrome://settings",
            "ftp://example.com/a", "//example.com/x", "example.com", "mailto:someone",
        )
        for (url in bad) {
            val r = host.dispatch(frame(2, "open", urlArgs(url)))
            assertFalse("$url must be refused", ok(r))
            assertEquals("$url code", WkwebHost.ERR_URL_SCHEME, errCode(r))
        }
        assertEquals(0, fake.totalCalls)
        assertEquals(0, fake.gateCalls.size)
        assertEquals(0, host.generation)
    }

    @Test
    fun g2_urlCredentialsAndMalformedUrlsRefused() {
        val fake = Fake("cdp")
        val host = fake.host()
        val credUrl = "https://" + "user" + ":" + "pass" + "@" + "example.com" + "/"
        val cred = host.dispatch(frame(2, "open", urlArgs(credUrl)))
        assertEquals(WkwebHost.ERR_URL_CREDENTIALS, errCode(cred))

        val empty = host.dispatch(frame(3, "open", urlArgs("   ")))
        assertEquals(WkwebHost.ERR_ARGS, errCode(empty))

        val nonStr = host.dispatch(frame(4, "open", """{"url":123}"""))
        assertEquals(WkwebHost.ERR_ARGS, errCode(nonStr))

        val ctrl = host.dispatch(frame(5, "open", urlArgs("https://example.com/\u0000")))
        assertEquals(WkwebHost.ERR_ARGS, errCode(ctrl))

        val long = host.dispatch(frame(6, "open", urlArgs("https://example.com/" + "a".repeat(4200))))
        assertEquals(WkwebHost.ERR_LIMIT, errCode(long))

        assertEquals(0, fake.totalCalls)
        assertEquals(0, fake.gateCalls.size)
    }

    @Test
    fun g3_httpUrlIsAllowedAlongsideHttps() {
        val fake = Fake("cdp")
        val host = fake.host()
        val r = host.dispatch(frame(2, "open", urlArgs("http://localhost:8080/app")))
        assertTrue(stringify(r), ok(r))
        assertEquals(listOf("http://localhost:8080/app"), fake.openCalls)
        assertEquals("http://localhost:8080/app", strAt(result(r), "url"))
        assertEquals("http://localhost:8080", fake.audit[0].target)
        assertEquals("http://localhost:8080", strAt(fake.gateCalls[0], "target"))
    }

    // =======================================================================================
    // H. Audit log (one line per frame, structural metadata only)
    // =======================================================================================

    @Test
    fun h1_oneAuditLinePerFrameSeqMonotonicFixedFieldOrder() {
        val fake = Fake("cdp")
        val host = fake.host()
        host.handleLine("""{"v":1,"id":1,"cap":"wkweb","op":"open","args":{"url":"https://example.com/login"}}""")
        host.dispatch(frame(2, "find", """{"text":"로그인"}"""))
        host.dispatch(frame(3, "state", "{}"))
        host.dispatch(frame(4, "click", """{"ref":"e6g2"}"""))
        host.dispatch(frame(5, "find", "{}"))
        host.handleLine("not json")
        host.dispatch(frame(6, "zoom", "{}"))

        assertEquals(7, fake.audit.size)
        assertEquals(listOf(1, 2, 3, 4, 5, 6, 7), fake.audit.map { it.seq })
        for (entry in fake.audit) {
            assertEquals(WkwebHost.AUDIT_FIELDS, entry.toJson().fields.keys.toList())
            assertEquals("test-session", entry.session)
            assertTrue(entry.ms >= 0.0)
            assertTrue(entry.ts.isNotEmpty())
        }
        assertEquals("allow", fake.audit[0].decision)
        assertEquals(listOf("url"), fake.audit[0].argKeys)
        assertEquals("allow", fake.audit[1].decision)
        assertEquals("allow", fake.audit[2].decision)
        assertEquals("allow", fake.audit[3].decision)
        assertEquals("e6g2", fake.audit[3].ref)
        assertEquals("allow", fake.audit[4].decision)
        assertEquals("deny", fake.audit[5].decision)
        assertEquals(WkwebHost.ERR_PARSE, fake.audit[5].err)
        assertNull(fake.audit[5].op)
        assertEquals(Json.Null, fake.audit[5].id)
        assertEquals("deny", fake.audit[6].decision)
        assertEquals(WkwebHost.ERR_UNSUPPORTED_CAP, fake.audit[6].err)
    }

    @Test
    fun h2_auditNeverStoresArgValuesUrlQueriesSecretsOrHandles() {
        val fake = Fake("cdp")
        val host = fake.openedHost(WkwebHost.Vault { if (it == "login_password") secret else null })
        host.dispatch(frame(2, "open", """{"url":"https://example.com/login?token=SUPERSECRETQUERY"}"""))
        host.dispatch(frame(3, "find", """{"text":"이메일"}"""))
        host.dispatch(frame(4, "fill", """{"ref":"e3g2","value":"plain-value-never-audited"}"""))
        host.dispatch(frame(5, "fill", """{"ref":"e4g3","vault":"login_password"}"""))

        val json = stringify(Json.Arr(fake.audit.map { it.toJson() }))
        assertFalse(json.contains(secret))
        assertFalse(json.contains("plain-value-never-audited"))
        assertFalse(json.contains("SUPERSECRETQUERY"))
        assertFalse(json.contains("이메일"))
        assertFalse(json.contains("login_password"))
        assertEquals("https://example.com", fake.audit[1].target)
        assertEquals("https://example.com", fake.audit[0].target)
    }

    // =======================================================================================
    // I. Adapter contract (focus theft 0, human-tab isolation)
    // =======================================================================================

    @Test
    fun i1_adapterContractAndFocusTheftRejectedAtCreation() {
        val good = WkwebHost.Adapter(
            kind = "cdp",
            open = { _, _ -> },
            snapshot = { _ -> WkwebHost.RawSnapshot() },
            click = { _, _ -> },
            fill = { _, _, _ -> },
        )
        assertTrue(WkwebHost.validateAdapterContract(good).isEmpty())
        assertEquals(
            listOf("snapshot_missing"),
            WkwebHost.validateAdapterContract(WkwebHost.Adapter(kind = "cdp", open = { _, _ -> })),
        )
        assertEquals(
            listOf("kind_invalid"),
            WkwebHost.validateAdapterContract(
                WkwebHost.Adapter(kind = "magic", open = { _, _ -> }, snapshot = { _ -> WkwebHost.RawSnapshot() }),
            ),
        )
        assertEquals(
            listOf("focus_steal_declared"),
            WkwebHost.validateAdapterContract(
                WkwebHost.Adapter(
                    kind = "cdp", open = { _, _ -> }, snapshot = { _ -> WkwebHost.RawSnapshot() }, stealsFocus = true,
                ),
            ),
        )
        assertEquals(
            listOf("human_tab_shared"),
            WkwebHost.validateAdapterContract(
                WkwebHost.Adapter(
                    kind = "cdp", open = { _, _ -> }, snapshot = { _ -> WkwebHost.RawSnapshot() }, tabIsolation = "shared",
                ),
            ),
        )
        assertEquals(listOf("adapter_not_object"), WkwebHost.validateAdapterContract(null))

        val gate: (Json.Obj) -> Json = { Json.Bool(true) }
        try {
            WkwebHost.create(
                WkwebHost.Options(
                    adapter = WkwebHost.Adapter(
                        kind = "cdp", open = { _, _ -> }, snapshot = { _ -> WkwebHost.RawSnapshot() }, stealsFocus = true,
                    ),
                    gate = gate,
                ),
            )
            fail("create must refuse a focus-stealing adapter")
        } catch (e: WkwebHost.WkwebException) {
            assertEquals(WkwebHost.ERR_ADAPTER, e.code)
            assertTrue(e.message.contains("adapter_contract:focus_steal_declared"))
        }
        try {
            WkwebHost.create(
                WkwebHost.Options(
                    adapter = WkwebHost.Adapter(
                        kind = "cdp", open = { _, _ -> }, snapshot = { _ -> WkwebHost.RawSnapshot() }, tabIsolation = "shared",
                    ),
                    gate = gate,
                ),
            )
            fail("create must refuse an adapter that shares the human tab")
        } catch (e: WkwebHost.WkwebException) {
            assertEquals(WkwebHost.ERR_ADAPTER, e.code)
            assertTrue(e.message.contains("adapter_contract:human_tab_shared"))
        }
        try {
            WkwebHost.create(WkwebHost.Options(adapter = WkwebHost.Adapter(kind = "cdp"), gate = gate))
            fail("create must refuse an adapter with a missing snapshot")
        } catch (e: WkwebHost.WkwebException) {
            assertEquals(WkwebHost.ERR_ADAPTER, e.code)
            assertTrue(e.message.contains("adapter_contract:snapshot_missing"))
        }
    }

    // =======================================================================================
    // K. Post-merge hardenings from experiments/wkweb (main #1566): K1–K3
    // =======================================================================================

    @Test
    fun k1_failedResnapshotLeavesNoSnapshotSoOldRefsCannotActTwice() {
        val cases = listOf(
            "click" to """{"ref":"e6g1"}""",
            "fill" to """{"ref":"e3g1","value":"$fillValue"}""",
            "open" to """{"url":"https://example.com/next"}""",
        )
        for ((op, args) in cases) {
            val fake = Fake("cdp")
            val host = fake.openedHost()
            fake.failSnapshot = true
            val first = host.dispatch(frame(2, op, args))
            assertFalse(op, ok(first))
            assertEquals(op, WkwebHost.ERR_ADAPTER, errCode(first))
            val before = fake.clickCalls.size + fake.fillCalls.size
            val retry = host.dispatch(frame(3, "click", """{"ref":"e6g1"}"""))
            assertEquals(op, WkwebHost.ERR_NO_SNAPSHOT, errCode(retry))
            assertEquals(op, before, fake.clickCalls.size + fake.fillCalls.size)
            // the retry is refused before the gate: only the open and the first op were gated
            assertEquals(op, 2, fake.gateCalls.size)
            fake.failSnapshot = false
            val again = host.dispatch(frame(4, "state", "{}"))
            assertTrue(op, ok(again))
            assertEquals(op, 2L, longAt(result(again), "generation"))
        }
    }

    @Test
    fun k2_snapshotUrlCarriesNoQueryOrFragment() {
        val fake = Fake("cdp")
        val host = fake.host()
        val url = "https://example.com/login?token=$token#frag"
        val r = host.dispatch(frame(2, "open", urlArgs(url)))
        assertTrue(stringify(r), ok(r))
        assertEquals("https://example.com/login", strAt(result(r), "url"))
        assertFalse(stringify(r).contains(token))
        // the gate still judges the full URL; the audit keeps only the origin
        assertEquals(url, strAt(fake.gateCalls[0], "url"))
        assertEquals("https://example.com", fake.audit[0].target)
    }

    @Test
    fun k3_vaultSecretFilledIntoPlainFieldNeverComesBack() {
        val fake = Fake("cdp")
        val host = fake.openedHost(WkwebHost.Vault { if (it == "tok") secret else null })
        fake.onFill = { value ->
            // the page really stores the value in the email textbox (node 3) and shows it in a label (node 2) + title
            val list = (fake.nodesJson as Json.Arr).items.toMutableList()
            list[2] = withField(list[2] as Json.Obj, "value", Json.Obj(linkedMapOf("value" to Json.Str(value))))
            list[1] = withField(list[1] as Json.Obj, "name", Json.Obj(linkedMapOf("value" to Json.Str("welcome $value"))))
            fake.nodesJson = Json.Arr(list)
            fake.curTitle = "title $value"
        }
        val filled = host.dispatch(frame(2, "fill", """{"ref":"e3g1","vault":"tok"}"""))
        assertTrue(stringify(filled), ok(filled))
        assertFalse(stringify(filled).contains(secret))

        val later = host.dispatch(frame(3, "state", "{}"))
        assertTrue(ok(later))
        assertFalse(stringify(later).contains(secret))

        val piece = secret.substring(8, 20)
        val found = host.dispatch(frame(4, "find", stringify(Json.Obj(linkedMapOf("text" to Json.Str(piece))))))
        assertEquals(0L, longAt(result(found), "total"))

        // a field that cuts what it is given leaves only the start of the secret
        val cut = secret.substring(0, 10)
        val list = (fake.nodesJson as Json.Arr).items.toMutableList()
        list[2] = withField(list[2] as Json.Obj, "value", Json.Obj(linkedMapOf("value" to Json.Str(cut))))
        fake.nodesJson = Json.Arr(list)
        val cutRes = host.dispatch(frame(5, "state", "{}"))
        assertTrue(ok(cutRes))
        assertFalse(stringify(cutRes).contains(cut))
        assertFalse(stringify(Json.Arr(fake.audit.map { it.toJson() })).contains(secret))
    }

    // =======================================================================================
    // J. Constants surface
    // =======================================================================================

    @Test
    fun j1_exportedConstantsMatchTheNodeReference() {
        assertEquals(1, WkwebHost.PROTOCOL_VERSION)
        assertEquals("wkweb", WkwebHost.CAP)
        assertEquals("web", WkwebHost.CAP_ALIAS)
        assertEquals(listOf("open", "find", "click", "fill", "state"), WkwebHost.VERBS)
        assertEquals(listOf("v", "id", "cap", "op", "args"), WkwebHost.REQUEST_FIELDS)
        assertEquals(listOf("v", "id", "ok", "result", "err"), WkwebHost.RESPONSE_FIELDS)
        assertEquals("seq", WkwebHost.AUDIT_FIELDS[0])
        assertEquals(15, WkwebHost.AUDIT_FIELDS.size)
        assertEquals(40, WkwebHost.CANONICAL_ROLES.size)
        assertTrue(WkwebHost.CANONICAL_ROLES.containsAll(listOf("textbox", "button", "document")))
        assertEquals(listOf("click", "fill"), WkwebHost.ACTION_VOCAB)
        assertEquals(
            listOf("disabled", "hidden", "focused", "editable", "readonly", "required", "checked", "selected", "expanded", "sensitive", "value"),
            WkwebHost.STATE_FIELDS,
        )
        for (code in listOf(
            "ERR_PARSE", "ERR_FRAME", "ERR_VERSION", "ERR_UNSUPPORTED_CAP", "ERR_STALE_REF",
            "ERR_SECRET_FORBIDDEN", "ERR_GATE_DENIED", "ERR_URL_SCHEME",
        )) {
            assertTrue(WkwebHost.ERROR_CODES.contains(code))
        }
        val canonical = WkwebHost.projectCanonicalTree(
            parse("""[{"role":"button","name":"수동","state":{}}]"""),
            generation = 4,
        )
        assertEquals(listOf("e1g4"), canonical.flat.map { it.ref })
    }

    @Test(timeout = 20_000)
    fun k4_aFindRegexThatCouldRunForeverIsRefused() {
        val fake = Fake("canonical")
        fake.nodesJson = parse("""[{"role":"button","name":"${"a".repeat(500)}!"}]""")
        val host = fake.openedHost()
        fun find(regex: String) = host.dispatch(frame(2, "find", """{"regex":${stringify(Json.Str(regex))}}"""))
        for (bad in listOf("(.*a){20}$", "(a+)+$", "(a|aa)*b", "a*a*a*b", "a?a?a?a?aaaa", "(a)\\1+", "(a|a)".repeat(9) + "b",
            "(?x)(.*a) {12}$", "(?ix)(a+) +$", "(?s).*", "(?<n>a)", "(?<=a)b")) {
            val r = find(bad)
            assertFalse(bad, ok(r))
            assertEquals(bad, WkwebHost.ERR_LIMIT, errCode(r))
        }
        for (fine in listOf("^a+!$", "(?:로그인|확인)", "a{2,5}!", "[*+?|)(]+x?", "(?i)A+", "(?i:a)+b".replace("+b", "b"), "(?=a)a", "(?!b)a")) assertTrue(fine, ok(find(fine)))
        assertEquals(1L, longAt(result(find("^a+")), "total"))
    }
}
