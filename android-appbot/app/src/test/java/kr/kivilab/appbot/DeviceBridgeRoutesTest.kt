package kr.kivilab.appbot

import org.junit.Assert.*
import org.junit.Test
import java.io.File

/** The gateway forwards a path only if it lists it, and the phone relays it only if it lists it too. */
class DeviceBridgeRoutesTest {
    private val gateway = File("../cloudflare-gateway/src/gateway-shared.js").readText()
        .substringAfter("BRIDGE_METHODS = new Map([").substringBefore("]);")
        .let { list -> Regex("\\[\"(/[^\"]*)\"").findAll(list).map { it.groupValues[1] }.toSet() }

    @Test fun theConsentPageCanAskForItsStatus() = assertTrue("/authorize/status" in DeviceBridge.routes)

    // /revoke is answered by the gateway itself (relay grants); everything else reaches the phone
    @Test fun thePhoneRelaysEveryPathTheGatewayForwards() = assertEquals(gateway - "/revoke", DeviceBridge.routes)
}
