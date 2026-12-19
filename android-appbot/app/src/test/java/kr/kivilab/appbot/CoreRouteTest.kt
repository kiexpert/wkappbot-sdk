package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test

class CoreRouteTest {
    private val list = """[{"name":"a11y_tree"},{"name":"a11y_windows"},{"name":"global_action"},{"name":"speak"}]"""

    @Test fun aCoreThatExportsA11yTreeWinsOverTheAppHandler() =
        assertTrue(CoreRoute.routeToCore("a11y_tree", CoreRoute.exportsOf(list)))

    @Test fun aVerbTheCoreDoesNotExportStaysWithTheApp() {
        assertFalse(CoreRoute.routeToCore("a11y_find", CoreRoute.exportsOf(list)))
        assertFalse(CoreRoute.routeToCore("a11y_tree", CoreRoute.exportsOf(null)))
        assertFalse(CoreRoute.routeToCore("a11y_tree", CoreRoute.exportsOf("not json")))
    }

    @Test fun policyBoundAndHostOnlyVerbsNeverMoveEvenIfExported() {
        for (n in listOf("a11y_windows", "a11y_window_tree", "a11y_screenshot", "a11y_type", "speak", "core_status", "apk_update_request", "app_settings_set", "browser_open"))
            assertFalse(n, CoreRoute.routeToCore(n, CoreRoute.exportsOf(list) + n))
    }

    @Test fun globalActionIsRoutedOnceExported() = assertTrue(CoreRoute.routeToCore("global_action", CoreRoute.exportsOf(list)))
}
