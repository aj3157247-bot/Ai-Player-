package com.clashai.mobile

import android.app.Activity
import android.os.Bundle
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private val prefs by lazy { getSharedPreferences("clashai", MODE_PRIVATE) }
    private lateinit var root: LinearLayout
    private var webView: WebView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = Color.rgb(9, 13, 24)
        window.navigationBarColor = Color.rgb(9, 13, 24)
        val saved = prefs.getString("server", "") ?: ""
        if (saved.isNotBlank()) openDashboard(saved) else showConnectScreen()
    }

    private fun showConnectScreen() {
        webView?.destroy(); webView = null
        root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(28, 32, 28, 32)
            setBackgroundColor(Color.rgb(9, 13, 24))
        }
        val title = TextView(this).apply {
            text = "ClashAI"
            textSize = 34f; setTextColor(Color.WHITE); gravity = Gravity.CENTER
        }
        val subtitle = TextView(this).apply {
            text = "اپلیکیشن اندرویدی رابط ClashAI\nبرای اتصال، نشانی سرور API پروژه را وارد کنید."
            textSize = 16f; setTextColor(Color.LTGRAY); gravity = Gravity.CENTER
            setPadding(0, 18, 0, 24)
        }
        val address = EditText(this).apply {
            hint = "http://192.168.1.10:8000"
            setSingleLine(true); textSize = 16f
            setTextColor(Color.WHITE); setHintTextColor(Color.GRAY)
            setPadding(16, 14, 16, 14)
            setBackgroundColor(Color.rgb(30, 39, 56))
            setText(prefs.getString("server", ""))
        }
        val connect = Button(this).apply {
            text = "اتصال به موتور ClashAI"
            setOnClickListener {
                var url = address.text.toString().trim().trimEnd('/')
                if (url.isBlank()) { address.error = "نشانی سرور را وارد کنید"; return@setOnClickListener }
                if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://$url"
                prefs.edit().putString("server", url).apply()
                openDashboard(url)
            }
        }
        val note = TextView(this).apply {
            text = "توجه: این برنامه رابط اندرویدی است. موتور اصلی Python و وابستگی‌های دسکتاپ در بسته حفظ شده‌اند؛ برای اجرای کامل موتور، فعلاً باید API آن روی رایانه/محیط سازگار اجرا و از طریق شبکه محلی در دسترس گوشی باشد."
            textSize = 13f; setTextColor(Color.rgb(180, 190, 205)); gravity = Gravity.CENTER
            setPadding(0, 24, 0, 0)
        }
        root.addView(title, matchWrap())
        root.addView(subtitle, matchWrap())
        root.addView(address, matchWrap())
        root.addView(connect, matchWrap().apply { topMargin = 16 })
        root.addView(note, matchWrap())
        setContentView(root)
    }

    private fun openDashboard(base: String) {
        val wv = WebView(this)
        webView = wv
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.loadsImagesAutomatically = true
        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun onReceivedError(view: WebView, request: android.webkit.WebResourceRequest, error: android.webkit.WebResourceError) {
                if (request.isForMainFrame) Toast.makeText(this@MainActivity, "اتصال برقرار نشد؛ آدرس سرور و شبکه را بررسی کنید", Toast.LENGTH_LONG).show()
            }
        }
        setContentView(wv)
        wv.loadUrl(base)
    }

    private fun matchWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT)

    override fun onBackPressed() {
        val wv = webView
        if (wv != null && wv.canGoBack()) wv.goBack() else showConnectScreen()
    }
}
