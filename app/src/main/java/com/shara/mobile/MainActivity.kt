package com.shara.mobile

import android.annotation.SuppressLint
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.DownloadManager
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.ComponentActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Calendar
import java.util.concurrent.Executors

class MainActivity : ComponentActivity() {

    private lateinit var webView: WebView
    private lateinit var prefs: SharedPreferences

    private val configUrl =
        "https://cdn.jsdelivr.net/gh/denbox81/sayt-billing-android@main/config.json"

    // ▼ Замените на ваш актуальный адрес панели (или оставьте — тогда возьмётся из config.json)
    private val defaultHomeUrl = "http://132.243.27.195:5000/dealer_login"
    private val defaultHost = "132.243.27.195"

    private var homeUrl: String = defaultHomeUrl
    private var panelHost: String = defaultHost

    private val savedAccounts = mutableListOf<Pair<String, String>>()
    private var autoFillAttempted = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        prefs = getSharedPreferences("oscam_prefs", MODE_PRIVATE)
        homeUrl = prefs.getString("homeUrl", defaultHomeUrl) ?: defaultHomeUrl
        panelHost = prefs.getString("panelHost", defaultHost) ?: defaultHost

        loadSavedAccounts()

        webView = WebView(this)
        setContentView(webView)

        webView.addJavascriptInterface(this, "AndroidBridge")

        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, false)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            textZoom = 100
            builtInZoomControls = true
            displayZoomControls = false
            cacheMode = WebSettings.LOAD_DEFAULT
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        // ▼ DownloadListener — позволяет скачивать APK из WebView
        webView.setDownloadListener { url, userAgent, contentDisposition, mimetype, contentLength ->
            try {
                val request = DownloadManager.Request(Uri.parse(url))
                request.setMimeType(mimetype)
                request.addRequestHeader("User-Agent", userAgent)
                val fileName = URLUtil.guessFileName(url, contentDisposition, mimetype)
                request.setTitle(fileName)
                request.setDescription("Скачивание APK")
                request.allowScanningByMediaScanner()
                request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                request.setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, fileName)
                val dm = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
                dm.enqueue(request)
                Toast.makeText(this, "Скачивание началось...", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "Ошибка скачивания: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                val uri = request.url
                return if (uri.host == panelHost) {
                    false
                } else {
                    try {
                        startActivity(Intent(Intent.ACTION_VIEW, uri))
                    } catch (_: Exception) {
                        Toast.makeText(this@MainActivity, "Не удалось открыть ссылку", Toast.LENGTH_SHORT).show()
                    }
                    true
                }
            }

            // ▼ Внедряем фикс поля даты ДО отрисовки страницы (чтобы не мигал ДД.ММ.ГГГГ)
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                view?.evaluateJavascript(getDateFixJs(), null)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // ▼ Исправлено: теперь срабатывает и на dealer_login
                if (url != null && (url.contains("dealer_login") || url.contains("login"))) {
                    Handler(Looper.getMainLooper()).postDelayed({
                        view?.evaluateJavascript(getLoginHelperJs(), null)
                        view?.evaluateJavascript(getSaveListenerJs(), null)
                        if (!autoFillAttempted && savedAccounts.isNotEmpty()) {
                            autoFillAttempted = true
                            showAccountChooser()
                        }
                    }, 700)
                }
                // ▼ Фикс поля даты (повторно, на случай если DOM ещё не был готов)
                view?.evaluateJavascript(getDateFixJs(), null)
            }
        }

        loadConfigAndStart(savedInstanceState)
    }

    private fun showAccountChooser() {
        val items = savedAccounts.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Выберите сохранённый логин")
            .setItems(items) { _, which ->
                val acc = savedAccounts[which]
                fillLogin(acc.first, acc.second)
            }
            .setNegativeButton("Отмена", null)
            .show()
    }

    private fun fillLogin(login: String, pass: String) {
        val js = """
            (function() {
                var u = document.querySelector('input[name="username"]');
                var p = document.querySelector('input[name="password"]');
                if (u && p) {
                    u.value = '${escapeJs(login)}';
                    p.value = '${escapeJs(pass)}';
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun loadSavedAccounts() {
        savedAccounts.clear()
        val jsonStr = prefs.getString("savedAccounts", "[]") ?: "[]"
        try {
            val arr = JSONArray(jsonStr)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val u = obj.optString("u", "")
                val p = obj.optString("p", "")
                if (u.isNotEmpty() && p.isNotEmpty()) {
                    savedAccounts.add(u to p)
                }
            }
        } catch (_: Exception) {}
    }

    private fun persistAccounts() {
        val arr = JSONArray()
        for ((u, p) in savedAccounts) {
            val obj = JSONObject()
            obj.put("u", u)
            obj.put("p", p)
            arr.put(obj)
        }
        prefs.edit().putString("savedAccounts", arr.toString()).apply()
    }

    private fun getLoginHelperJs(): String {
        val accountsJson = JSONObject().apply {
            val arr = JSONArray()
            for ((u, p) in savedAccounts) {
                val o = JSONObject()
                o.put("u", u)
                o.put("p", p)
                arr.put(o)
            }
            put("accounts", arr)
        }.toString()

        return """
            (function() {
                if (window.__loginHelperAdded) return;
                window.__loginHelperAdded = true;
                var accounts = $accountsJson.accounts;
                var u = document.querySelector('input[name="username"]');
                var p = document.querySelector('input[name="password"]');
                if (!u || !p) return;

                var dropdown = document.createElement('div');
                dropdown.id = 'saved-accounts-dropdown';
                dropdown.style.position = 'absolute';
                dropdown.style.background = '#fff';
                dropdown.style.border = '1px solid #ccc';
                dropdown.style.borderRadius = '4px';
                dropdown.style.boxShadow = '0 2px 8px rgba(0,0,0,0.2)';
                dropdown.style.zIndex = '10000';
                dropdown.style.display = 'none';
                dropdown.style.maxHeight = '200px';
                dropdown.style.overflowY = 'auto';
                document.body.appendChild(dropdown);

                function renderDropdown() {
                    dropdown.innerHTML = '';
                    if (accounts.length === 0) {
                        dropdown.style.display = 'none';
                        return;
                    }
                    accounts.forEach(function(acc) {
                        var item = document.createElement('div');
                        item.textContent = acc.u;
                        item.style.padding = '8px 12px';
                        item.style.cursor = 'pointer';
                        item.style.fontSize = '14px';
                        item.style.borderBottom = '1px solid #eee';
                        item.addEventListener('click', function() {
                            u.value = acc.u;
                            p.value = acc.p;
                            dropdown.style.display = 'none';
                        });
                        dropdown.appendChild(item);
                    });
                }

                function showDropdown() {
                    renderDropdown();
                    var rect = u.getBoundingClientRect();
                    dropdown.style.left = rect.left + 'px';
                    dropdown.style.top = (rect.bottom + window.scrollY + 4) + 'px';
                    dropdown.style.width = rect.width + 'px';
                    dropdown.style.display = 'block';
                }

                u.addEventListener('focus', showDropdown);
                u.addEventListener('click', showDropdown);

                document.addEventListener('click', function(e) {
                    if (e.target !== u && !dropdown.contains(e.target)) {
                        dropdown.style.display = 'none';
                    }
                });
            })();
        """.trimIndent()
    }

    private fun getSaveListenerJs(): String {
        return """
            (function() {
                if (window.__saveListenerAdded) return;
                window.__saveListenerAdded = true;
                var form = document.querySelector('form');
                if (!form) return;

                function saveNow() {
                    var u = document.querySelector('input[name="username"]');
                    var p = document.querySelector('input[name="password"]');
                    if (u && p && u.value && p.value) {
                        AndroidBridge.saveCredentials(u.value, p.value);
                    }
                }

                form.addEventListener('submit', saveNow);
                var btn = document.querySelector('button[type="submit"], input[type="submit"], button');
                if (btn) btn.addEventListener('click', saveNow);
            })();
        """.trimIndent()
    }

    // ▼ Фикс поля даты: делаем поле текстовым (чтобы WebView не рисовал ДД.ММ.ГГГГ),
    //    клик открывает нативный DatePicker. MutationObserver следит за появлением полей.
    private fun getDateFixJs(): String {
        return """
            (function() {
                if (window.__dateFixAdded) return;
                window.__dateFixAdded = true;

                function fixDateInputs() {
                    var dateInputs = document.querySelectorAll('input[type="date"]');
                    dateInputs.forEach(function(inp) {
                        if (inp.dataset.dateFixed) return;
                        inp.dataset.dateFixed = '1';
                        inp.type = 'text';
                        inp.setAttribute('readonly', 'readonly');
                        inp.setAttribute('placeholder', '');
                        inp.style.color = '#000';

                        inp.addEventListener('mousedown', function(e) {
                            e.preventDefault();
                            AndroidBridge.openDatePicker();
                        });
                        inp.addEventListener('touchstart', function(e) {
                            e.preventDefault();
                            AndroidBridge.openDatePicker();
                        }, { passive: false });
                    });
                }

                fixDateInputs();

                var observer = new MutationObserver(function() {
                    fixDateInputs();
                });
                observer.observe(document.documentElement, { childList: true, subtree: true });
            })();
        """.trimIndent()
    }

    // ▼ Нативный DatePickerDialog
    @JavascriptInterface
    fun openDatePicker() {
        runOnUiThread {
            val cal = Calendar.getInstance()

            val dialog = DatePickerDialog(
                this,
                { _, year, month, dayOfMonth ->
                    val isoDate = String.format("%04d-%02d-%02d", year, month + 1, dayOfMonth)
                    val displayDate = String.format("%02d.%02d.%04d", dayOfMonth, month + 1, year)
                    val js = """
                        (function() {
                            var inp = document.querySelector('input[name="expiry_date"]');
                            if (inp) {
                                inp.dataset.isoDate = '$isoDate';

                                // 1. Временно ставим ISO-значение и вызываем change,
                                //    чтобы JS сайта корректно посчитал срок/стоимость
                                inp.value = '$isoDate';
                                inp.dispatchEvent(new Event('change', { bubbles: true }));

                                // 2. Возвращаем отображаемую дату ДД.ММ.ГГГГ
                                inp.value = '$displayDate';

                                // 3. Перед отправкой формы вернём ISO-значение серверу
                                var form = inp.closest('form');
                                if (form && !form.dataset.dateSubmitFixed) {
                                    form.dataset.dateSubmitFixed = '1';
                                    form.addEventListener('submit', function() {
                                        var f = form.querySelector('input[name="expiry_date"]');
                                        if (f && f.dataset.isoDate) {
                                            f.value = f.dataset.isoDate;
                                        }
                                    });
                                }
                            }
                        })();
                    """.trimIndent()
                    webView.evaluateJavascript(js, null)
                },
                cal.get(Calendar.YEAR),
                cal.get(Calendar.MONTH),
                cal.get(Calendar.DAY_OF_MONTH)
            )
            dialog.show()
        }
    }

    private fun escapeJs(s: String): String {
        return s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n")
    }

    @JavascriptInterface
    fun saveCredentials(login: String, pass: String) {
        if (login.isEmpty() || pass.isEmpty()) return
        savedAccounts.removeAll { it.first == login }
        savedAccounts.add(0, login to pass)
        while (savedAccounts.size > 10) {
            savedAccounts.removeAt(savedAccounts.size - 1)
        }
        persistAccounts()
    }

    private fun loadConfigAndStart(savedInstanceState: Bundle?) {
        val executor = Executors.newSingleThreadExecutor()
        val mainHandler = Handler(Looper.getMainLooper())

        executor.execute {
            try {
                val url = URL(configUrl)
                val conn = url.openConnection() as HttpURLConnection
                conn.connectTimeout = 5000
                conn.readTimeout = 5000
                conn.requestMethod = "GET"
                conn.connect()

                if (conn.responseCode in 200..299) {
                    val text = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(text)
                    val newUrl = json.optString("url", "")
                    val newHost = json.optString("host", "")
                    if (newUrl.isNotEmpty() && newHost.isNotEmpty()) {
                        homeUrl = newUrl
                        panelHost = newHost
                        prefs.edit()
                            .putString("homeUrl", homeUrl)
                            .putString("panelHost", panelHost)
                            .apply()
                    }
                }
                conn.disconnect()
            } catch (_: Exception) {}

            mainHandler.post {
                if (savedInstanceState == null) {
                    webView.loadUrl(homeUrl)
                } else {
                    webView.restoreState(savedInstanceState)
                }
            }
        }
    }

    @Deprecated("Deprecated in Android API, retained for compatibility")
    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack()
        else super.onBackPressed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::webView.isInitialized) webView.saveState(outState)
    }

    override fun onDestroy() {
        if (::webView.isInitialized) webView.destroy()
        super.onDestroy()
    }
}
