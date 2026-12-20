package kr.kivilab.appbot

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class CoreRouteTest {
    private val list = """[{"name":"a11y_tree"},{"name":"a11y_click"},{"name":"a11y_windows"},{"name":"a11y_future"},{"name":"global_action"},{"name":"speak"}]"""

    @Test fun aCoreThatExportsAPlainVerbWinsOverTheAppHandler() =
        assertTrue(CoreRoute.routeToCore("a11y_future", CoreRoute.exportsOf(list)))

    @Test fun verbsWithTheAppRefContractStayEvenWhenTheCoreExportsThem() {
        for (n in listOf("a11y_tree", "a11y_click", "a11y_find", "a11y_type", "a11y_scroll"))
            assertFalse(n, CoreRoute.routeToCore(n, CoreRoute.exportsOf(list) + n))
    }

    @Test fun aVerbTheCoreDoesNotExportStaysWithTheApp() {
        assertFalse(CoreRoute.routeToCore("a11y_other", CoreRoute.exportsOf(list)))
        assertFalse(CoreRoute.routeToCore("a11y_future", CoreRoute.exportsOf(null)))
        assertFalse(CoreRoute.routeToCore("a11y_future", CoreRoute.exportsOf("not json")))
    }

    @Test fun policyBoundAndHostOnlyVerbsNeverMoveEvenIfExported() {
        for (n in listOf("a11y_windows", "a11y_window_tree", "a11y_screenshot", "a11y_type", "speak", "core_status", "apk_update_request", "app_settings_set", "browser_open"))
            assertFalse(n, CoreRoute.routeToCore(n, CoreRoute.exportsOf(list) + n))
    }

    @Test fun globalActionIsRoutedOnceExported() = assertTrue(CoreRoute.routeToCore("global_action", CoreRoute.exportsOf(list)))
    @Test fun plainCoreSchemasAndHostReferenceVariantsStaySeparate() {
        val names = setOf("a11y_click", "a11y_find", "a11y_tree", "a11y_type", "a11y_scroll")
        val query = JSONObject().put("query", "OK")
        assertTrue(CoreRoute.permitsCoreDispatch("a11y_tree", JSONObject(), names))
        for (verb in listOf("a11y_find", "a11y_click")) {
            assertTrue(CoreRoute.permitsCoreDispatch(verb, query, names))
            for (key in listOf("ref", "nth", "exact", "package", "windowId", "displayId", "compact"))
                assertFalse(CoreRoute.permitsCoreDispatch(verb, JSONObject(query.toString()).put(key, "0.99.99"), names))
        }
        assertFalse(CoreRoute.permitsCoreDispatch("a11y_tree", JSONObject().put("compact", false), names))
        assertFalse(CoreRoute.permitsCoreDispatch("a11y_type", query, names))
        assertFalse(CoreRoute.permitsCoreDispatch("a11y_scroll", query, names))
        assertTrue(CoreRoute.permitsCoreDispatch("wkappbot_cli", JSONObject(), emptySet()))
    }

    @Test fun attemptedActionWithMissingReplyCannotFallBack() {
        for (name in listOf("global_action", "open_portal", "a11y_click")) {
            val args = JSONObject().put("query", "OK")
            var calls = 0
            var fallbacks = 0
            fun run(exports: Set<String>) = CoreRoute.dispatch(name, args, exports,
                invoke = { calls++; null }, ambiguous = { "unknown" })
                ?: "host".also { fallbacks++ }
            assertEquals("unknown", run(setOf(name)))
            assertEquals(1, calls)
            assertEquals(0, fallbacks)
            assertEquals("host", run(emptySet()))
            assertEquals(1, calls)
            assertEquals(1, fallbacks)
        }
    }
}
