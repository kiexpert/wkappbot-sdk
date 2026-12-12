package kr.kivilab.appbot

import android.content.Context
import com.android.billingclient.api.BillingClient
import com.android.billingclient.api.BillingClientStateListener
import com.android.billingclient.api.BillingResult
import com.android.billingclient.api.PendingPurchasesParams
import com.android.billingclient.api.Purchase
import com.android.billingclient.api.QueryPurchasesParams
import org.json.JSONObject

/**
 * The Google Play build's licence: an active Play Billing monthly subscription (product id [PRODUCT_ID]). Compiled only into the `play` build type.
 * status() answers from the last query and starts a refresh, so it never blocks the caller; the owner creates the product in Play Console himself.
 */
object PlayBillingLicense {
    const val PRODUCT_ID = "wkappbot_monthly"
    @Volatile private var last = LicenseStatus("none", reason = "not queried yet")
    @Volatile private var client: BillingClient? = null

    fun status(ctx: Context): JSONObject {
        refresh(ctx.applicationContext)
        return last.json("play-billing")
    }

    private fun refresh(ctx: Context) {
        val c = client ?: BillingClient.newBuilder(ctx).setListener { _, _ -> }
            .enablePendingPurchases(PendingPurchasesParams.newBuilder().enableOneTimeProducts().build()).build().also { client = it }
        if (c.isReady) { query(c); return }
        c.startConnection(object : BillingClientStateListener {
            override fun onBillingSetupFinished(r: BillingResult) { if (r.responseCode == BillingClient.BillingResponseCode.OK) query(c) else last = LicenseStatus("unavailable", reason = "billing " + r.responseCode) }
            override fun onBillingServiceDisconnected() { last = LicenseStatus("unavailable", reason = "billing disconnected") }
        })
    }

    private fun query(c: BillingClient) {
        c.queryPurchasesAsync(QueryPurchasesParams.newBuilder().setProductType(BillingClient.ProductType.SUBS).build()) { r, purchases ->
            last = if (r.responseCode != BillingClient.BillingResponseCode.OK) LicenseStatus("unavailable", reason = "query " + r.responseCode)
            else if (purchases.any { it.purchaseState == Purchase.PurchaseState.PURCHASED && it.products.contains(PRODUCT_ID) }) LicenseStatus("valid")
            else LicenseStatus("none", reason = "no active subscription")
        }
    }
}
