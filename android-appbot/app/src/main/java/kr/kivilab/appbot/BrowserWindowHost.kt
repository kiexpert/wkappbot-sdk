package kr.kivilab.appbot

import android.app.AlertDialog
import android.content.Context
import android.text.TextUtils
import android.view.Gravity
import android.view.View
import android.webkit.WebView
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.TextView

/** Native browser chrome; site content can neither write nor paint over it. */
internal class BrowserWindowHost(context: Context) : LinearLayout(context) {
    private val origin = TextView(context).apply {
        textDirection = View.TEXT_DIRECTION_LTR
        maxLines = 1
        ellipsize = TextUtils.TruncateAt.START
    }
    private val menu = Button(context).apply { isAllCaps = false; visibility = View.GONE }
    private val close = Button(context).apply {
        isAllCaps = false
        text = "연결된 창 닫기"
        visibility = View.GONE
    }
    private val body = FrameLayout(context)
    private var group: BrowserWindowGroup? = null
    private var lastMenu: PopupMenu? = null
    private var addressDialog: AlertDialog? = null

    init {
        orientation = VERTICAL
        addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(origin, LayoutParams(0, LayoutParams.WRAP_CONTENT, 1f))
            addView(menu, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        })
        addView(close, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT).apply { gravity = Gravity.END })
        addView(body, LayoutParams(LayoutParams.MATCH_PARENT, 0, 1f))
        origin.setOnClickListener {
            val address = group?.activeOrigin() ?: return@setOnClickListener
            addressDialog?.dismiss()
            addressDialog = AlertDialog.Builder(context)
                .setTitle("웹 주소")
                .setMessage(address)
                .setPositiveButton(android.R.string.ok, null)
                .show()
        }
        close.setOnClickListener { closeActive() }
        menu.setOnClickListener {
            val owner = group ?: return@setOnClickListener
            val actions = owner.openActions()
            lastMenu?.dismiss()
            lastMenu = PopupMenu(context, menu, Gravity.END).apply {
                owner.windowLabels().forEachIndexed { index, title ->
                    this.menu.add(0, index + 1, index, title).setCheckable(true).isChecked = index == owner.activeIndex()
                }
                setOnMenuItemClickListener {
                    actions.getOrNull(it.itemId - 1)?.invoke()
                    true
                }
                show()
            }
        }
    }

    fun show(page: WebView, onTouch: () -> Unit) {
        val next = BrowserController.windowGroup(page) ?: return
        if (group !== next) detachPage()
        group = next
        next.mount(body, onTouch, ::refresh)
    }

    fun closeActive(): Boolean = group?.closeActive() == true
    fun ownsPage(): Boolean = group?.isMountedBy(body) == true

    fun detachPage() {
        lastMenu?.dismiss()
        lastMenu = null
        addressDialog?.dismiss()
        addressDialog = null
        group?.unmount(body)
        group = null
        refresh()
    }

    private fun refresh() {
        val state = group
        val address = state?.activeOrigin()
        origin.text = if (state == null) "" else address ?: "확인된 웹 주소 없음"
        origin.isEnabled = address != null
        origin.isClickable = address != null
        val count = state?.size ?: 0
        if (count > 0) {
            menu.text = "연결된 창 ${count}개"
            menu.visibility = View.VISIBLE
        } else menu.visibility = View.GONE
        close.visibility = if (state?.closeable == true) View.VISIBLE else View.GONE
    }
}
