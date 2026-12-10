package kr.kivilab.appbot.kakaofixture

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.Button
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView

/**
 * Stand-in for KakaoTalk screens. `--es screen rooms` shows a chat list (title, last message, time per row),
 * `--es screen chat` shows an open chat (one message per row). Both are long scrolling lists so the tools can scroll.
 */
class FixtureActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.getStringExtra("screen") == "window-proof") {
            if (intent.getBooleanExtra("secure", false))
                window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
            setContentView(Button(this).apply {
                id = android.R.id.button1
                text = "WKAppBot window fixture ready"
                setOnClickListener {
                    text = if (text == "WKAppBot window fixture ready") "WKAppBot window fixture changed"
                           else "WKAppBot window fixture ready"
                }
            })
            return
        }
        val chat = intent.getStringExtra("screen") == "chat"
        val list = ListView(this)
        list.adapter = object : BaseAdapter() {
            override fun getCount() = if (chat) 60 else 40
            override fun getItem(position: Int) = position
            override fun getItemId(position: Int) = position.toLong()
            override fun getView(position: Int, convertView: View?, parent: ViewGroup?): View {
                val n = position + 1
                fun label(text: String) = TextView(this@FixtureActivity).apply { this.text = text; textSize = 16f; setPadding(24, 8, 24, 8) }
                return LinearLayout(this@FixtureActivity).apply {
                    orientation = if (chat) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    gravity = Gravity.START
                    if (chat) addView(label("message $n")) else {
                        addView(label("Fixture room $n"))
                        addView(label("last message $n"))
                        addView(label("12:%02d".format(n % 60)))
                    }
                }
            }
        }
        if (chat) list.isStackFromBottom = true
        setContentView(list)
    }
}
