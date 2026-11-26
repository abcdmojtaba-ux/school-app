package com.mojtaba.madrese

import android.Manifest
import android.annotation.SuppressLint
import android.app.AlertDialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.Toast
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executor

/**
 * سامانه نیکان — WebView
 * لود از سرور زنده + fallback به asset
 * ذخیره پشتیبان: NikanAndroid.saveFile → Downloads
 * ورود بیومتریک (مثل موبایل‌بانک): NikanAndroid.hasBiometricLogin / saveLogin / requestBiometricLogin
 *
 * سازگاری: اپ قدیمی بدون این متدها همچنان فقط با منطق وب سرور کار می‌کند.
 * applicationId و امضای انتشار تغییر نمی‌کند.
 */
class MainActivity : FragmentActivity() {

    private lateinit var webView: WebView
    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private val FILE_REQ = 1001
    private val PERM_REQ = 1002

    private val isMotherApp: Boolean
        get() = packageName.contains("mother")

    private val SERVER_URL: String
        get() = if (isMotherApp)
            "https://panel.nikan-school.top/mother"
        else
            "https://panel.nikan-school.top/"

    private val ASSET_URL: String
        get() = if (isMotherApp)
            "file:///android_asset/mother-2.html"
        else
            "file:///android_asset/school-app-33.html"

    private val bioPrefs by lazy {
        getSharedPreferences("nikan_bio_vault_v1", Context.MODE_PRIVATE)
    }

    private val bioExecutor: Executor by lazy {
        ContextCompat.getMainExecutor(this)
    }

    inner class NikanBridge {
        @JavascriptInterface
        fun saveFile(dataUrlOrText: String?, fileName: String?, mime: String?): Boolean {
            if (dataUrlOrText.isNullOrEmpty()) return false
            val name = if (fileName.isNullOrBlank()) {
                "nikan-" + System.currentTimeMillis() + ".json"
            } else {
                fileName
            }
            return try {
                val bytes: ByteArray
                val pureMime: String
                if (dataUrlOrText.startsWith("data:")) {
                    val comma = dataUrlOrText.indexOf(',')
                    if (comma < 0) return false
                    val meta = dataUrlOrText.substring(5, comma)
                    pureMime = meta.substringBefore(';').ifBlank { "application/octet-stream" }
                    bytes = Base64.decode(dataUrlOrText.substring(comma + 1), Base64.DEFAULT)
                } else {
                    pureMime = (mime?.substringBefore(';')) ?: "application/json"
                    bytes = dataUrlOrText.toByteArray(Charsets.UTF_8)
                }
                writeToDownloads(name, pureMime, bytes)
            } catch (e: Exception) {
                e.printStackTrace()
                runOnUiThread {
                    Toast.makeText(this@MainActivity, "خطا در ذخیره فایل", Toast.LENGTH_SHORT).show()
                }
                false
            }
        }

        /**
         * آیا دستگاه اثرانگشت/قفل صفحه دارد و اطلاعات ورود ذخیره شده؟
         * سرور فقط اگر این true باشد requestBiometricLogin را صدا می‌زند.
         * اپ قدیمی این متد را ندارد → سرور به مسیر وب می‌رود.
         */
        @JavascriptInterface
        fun hasBiometricLogin(): Boolean {
            return try {
                canUseDeviceUnlock() && hasSavedLogin()
            } catch (e: Exception) {
                false
            }
        }

        /** فقط سخت‌افزار/قفل صفحه (بدون نیاز به ذخیره قبلی) */
        @JavascriptInterface
        fun canUseBiometric(): Boolean {
            return try {
                canUseDeviceUnlock()
            } catch (e: Exception) {
                false
            }
        }

        /** همیشه true — برای تشخیص قطعی اپ بومی از سمت وب */
        @JavascriptInterface
        fun isNativeApp(): Boolean = true

        /** نسخه پل بومی — برای سازگاری بعدی */
        @JavascriptInterface
        fun bridgeVersion(): Int = 2

        /**
         * بعد از ورود موفق با رمز سامانه — ذخیره برای ورود بعدی با اثرانگشت
         */
        @JavascriptInterface
        fun saveLogin(code: String?, user: String?, pass: String?, role: String?): Boolean {
            if (user.isNullOrBlank() || pass.isNullOrBlank()) return false
            return try {
                bioPrefs.edit()
                    .putString("code", code ?: "")
                    .putString("user", user)
                    .putString("pass", pass)
                    .putString("role", role ?: "")
                    .putLong("at", System.currentTimeMillis())
                    .apply()
                true
            } catch (e: Exception) {
                false
            }
        }

        @JavascriptInterface
        fun clearLogin(): Boolean {
            return try {
                bioPrefs.edit().clear().apply()
                true
            } catch (e: Exception) {
                false
            }
        }

        /**
         * نمایش دیالوگ اثرانگشت / رمز یا الگوی قفل گوشی (مثل موبایل‌بانک)
         * در صورت موفقیت window.__bioLogin({code,user,pass,role}) صدا زده می‌شود.
         */
        @JavascriptInterface
        fun requestBiometricLogin() {
            runOnUiThread {
                try {
                    if (!hasSavedLogin()) {
                        Toast.makeText(
                            this@MainActivity,
                            "یک‌بار با رمز سامانه وارد شوید",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@runOnUiThread
                    }
                    if (!canUseDeviceUnlock()) {
                        Toast.makeText(
                            this@MainActivity,
                            "اثرانگشت یا قفل صفحه روی این دستگاه فعال نیست",
                            Toast.LENGTH_SHORT
                        ).show()
                        return@runOnUiThread
                    }
                    showBiometricPrompt()
                } catch (e: Exception) {
                    e.printStackTrace()
                    Toast.makeText(
                        this@MainActivity,
                        "خطا در اثرانگشت",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }

        private fun writeToDownloads(name: String, mime: String, bytes: ByteArray): Boolean {
            return try {
                if (Build.VERSION.SDK_INT >= 29) {
                    val values = ContentValues().apply {
                        put(MediaStore.Downloads.DISPLAY_NAME, name)
                        put(MediaStore.Downloads.MIME_TYPE, mime)
                        put(MediaStore.Downloads.IS_PENDING, 1)
                    }
                    val resolver = contentResolver
                    val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                        ?: return false
                    resolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return false
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "ذخیره شد در Downloads: $name",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    true
                } else {
                    @Suppress("DEPRECATION")
                    val dir = android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS
                    )
                    if (!dir.exists()) dir.mkdirs()
                    val file = File(dir, name)
                    FileOutputStream(file).use { it.write(bytes) }
                    runOnUiThread {
                        Toast.makeText(
                            this@MainActivity,
                            "ذخیره شد: ${file.absolutePath}",
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    true
                }
            } catch (e: Exception) {
                e.printStackTrace()
                false
            }
        }
    }

    private fun hasSavedLogin(): Boolean {
        val u = bioPrefs.getString("user", null)
        val p = bioPrefs.getString("pass", null)
        return !u.isNullOrBlank() && !p.isNullOrBlank()
    }

    private fun canUseDeviceUnlock(): Boolean {
        val bm = BiometricManager.from(this)
        val authenticators =
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        return when (bm.canAuthenticate(authenticators)) {
            BiometricManager.BIOMETRIC_SUCCESS -> true
            else -> false
        }
    }

    private fun showBiometricPrompt() {
        val authenticators =
            BiometricManager.Authenticators.BIOMETRIC_WEAK or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL

        val promptInfo = BiometricPrompt.PromptInfo.Builder()
            .setTitle("ورود به سامانه نیکان")
            .setSubtitle("اثر انگشت یا رمز / الگوی قفل گوشی")
            .setAllowedAuthenticators(authenticators)
            .build()

        val prompt = BiometricPrompt(
            this,
            bioExecutor,
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    super.onAuthenticationSucceeded(result)
                    deliverBioLoginToWeb()
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    super.onAuthenticationError(errorCode, errString)
                    if (errorCode == BiometricPrompt.ERROR_USER_CANCELED ||
                        errorCode == BiometricPrompt.ERROR_NEGATIVE_BUTTON ||
                        errorCode == BiometricPrompt.ERROR_CANCELED
                    ) {
                        return
                    }
                    Toast.makeText(
                        this@MainActivity,
                        errString.toString().ifBlank { "تأیید انجام نشد" },
                        Toast.LENGTH_SHORT
                    ).show()
                }

                override fun onAuthenticationFailed() {
                    super.onAuthenticationFailed()
                    // انگشت اشتباه — سیستم خودش چندباره تلاش می‌گیرد؛ پیام اضافه لازم نیست
                }
            }
        )
        prompt.authenticate(promptInfo)
    }

    private fun deliverBioLoginToWeb() {
        try {
            val payload = JSONObject()
            payload.put("code", bioPrefs.getString("code", "") ?: "")
            payload.put("user", bioPrefs.getString("user", "") ?: "")
            payload.put("pass", bioPrefs.getString("pass", "") ?: "")
            payload.put("role", bioPrefs.getString("role", "") ?: "")
            payload.put("ok", true)
            // JSON امن برای تزریق در JS
            val json = JSONObject.quote(payload.toString())
            val script =
                "(function(){try{var p=JSON.parse($json);if(typeof window.__bioLogin==='function'){window.__bioLogin(p);}else if(typeof applyBioPayloadAndLogin==='function'){applyBioPayloadAndLogin(p);}}catch(e){console&&console.warn&&console.warn('bioLogin',e);}})();"
            if (this::webView.isInitialized) {
                webView.evaluateJavascript(script, null)
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Toast.makeText(this, "خطا در تکمیل ورود", Toast.LENGTH_SHORT).show()
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        webView = WebView(this)
        setContentView(webView)

        val st = webView.settings
        st.javaScriptEnabled = true
        st.domStorageEnabled = true
        st.databaseEnabled = true
        st.allowFileAccess = true
        st.allowContentAccess = true
        st.javaScriptCanOpenWindowsAutomatically = true
        st.setSupportMultipleWindows(false)
        st.builtInZoomControls = false
        st.displayZoomControls = false
        st.useWideViewPort = true
        st.loadWithOverviewMode = true
        st.cacheMode = WebSettings.LOAD_DEFAULT
        st.mediaPlaybackRequiresUserGesture = true
        try {
            st.loadsImagesAutomatically = true
        } catch (_: Exception) {
        }
        if (Build.VERSION.SDK_INT >= 16) {
            @Suppress("DEPRECATION")
            st.allowFileAccessFromFileURLs = true
            @Suppress("DEPRECATION")
            st.allowUniversalAccessFromFileURLs = true
        }
        if (Build.VERSION.SDK_INT >= 21) {
            st.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }

        webView.addJavascriptInterface(NikanBridge(), "NikanAndroid")

        webView.webViewClient = object : WebViewClient() {
            private var fellBack = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                // اعلام آماده‌بودن پل بومی به صفحه وب (بعد از لود کامل)
                try {
                    val script = """
                        (function(){
                          try{
                            window.__NIKAN_NATIVE_READY = true;
                            if(typeof refreshBiometricLoginButton === 'function'){
                              refreshBiometricLoginButton();
                            }
                          }catch(e){}
                        })();
                    """.trimIndent()
                    view?.evaluateJavascript(script, null)
                } catch (_: Exception) {
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val url = request?.url?.toString() ?: return false
                if (url.startsWith("http") || url.startsWith("https") ||
                    url.startsWith("file") || url.startsWith("data:")
                ) {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    true
                } catch (e: Exception) {
                    true
                }
            }

            @Suppress("DEPRECATION")
            override fun onReceivedError(
                view: WebView?,
                errorCode: Int,
                description: String?,
                failingUrl: String?
            ) {
                if (!fellBack && failingUrl != null && failingUrl.startsWith("http")) {
                    fellBack = true
                    view?.loadUrl(ASSET_URL)
                }
            }

            override fun onReceivedError(
                view: WebView,
                request: WebResourceRequest,
                error: WebResourceError
            ) {
                if (Build.VERSION.SDK_INT >= 23) {
                    if (request.isForMainFrame && !fellBack) {
                        fellBack = true
                        view.loadUrl(ASSET_URL)
                    }
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                wv: WebView?,
                cb: ValueCallback<Array<Uri>>?,
                params: FileChooserParams?
            ): Boolean {
                try {
                    fileCallback?.onReceiveValue(null)
                } catch (_: Exception) {
                }
                fileCallback = cb

                val accepts = params?.acceptTypes
                    ?.map { it.trim().lowercase() }
                    ?.filter { it.isNotEmpty() }
                    ?: emptyList()
                val wantsCamera = params?.isCaptureEnabled == true
                val imageOnly = accepts.isNotEmpty() &&
                    accepts.all { it.startsWith("image/") || it == "image" }
                val multiple = params?.mode == FileChooserParams.MODE_OPEN_MULTIPLE

                val intent: Intent = when {
                    wantsCamera || imageOnly -> {
                        val gallery = Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "image/*"
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                        }
                        val camera = Intent(MediaStore.ACTION_IMAGE_CAPTURE)
                        Intent.createChooser(gallery, "انتخاب عکس").apply {
                            putExtra(Intent.EXTRA_INITIAL_INTENTS, arrayOf(camera))
                        }
                    }
                    else -> {
                        Intent(Intent.ACTION_GET_CONTENT).apply {
                            addCategory(Intent.CATEGORY_OPENABLE)
                            type = "*/*"
                            putExtra(Intent.EXTRA_ALLOW_MULTIPLE, multiple)
                        }
                    }
                }
                return try {
                    startActivityForResult(intent, FILE_REQ)
                    true
                } catch (e: Exception) {
                    fileCallback = null
                    false
                }
            }

            override fun onJsAlert(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message ?: "")
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsConfirm(
                view: WebView?,
                url: String?,
                message: String?,
                result: JsResult?
            ): Boolean {
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message ?: "")
                    .setPositiveButton(android.R.string.ok) { _, _ -> result?.confirm() }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }

            override fun onJsPrompt(
                view: WebView?,
                url: String?,
                message: String?,
                defaultValue: String?,
                result: JsPromptResult?
            ): Boolean {
                val input = EditText(this@MainActivity).apply {
                    setText(defaultValue ?: "")
                }
                AlertDialog.Builder(this@MainActivity)
                    .setMessage(message ?: "")
                    .setView(input)
                    .setPositiveButton(android.R.string.ok) { _, _ ->
                        result?.confirm(input.text?.toString() ?: "")
                    }
                    .setNegativeButton(android.R.string.cancel) { _, _ -> result?.cancel() }
                    .setOnCancelListener { result?.cancel() }
                    .show()
                return true
            }
        }

        askRuntimePermissions()
        webView.loadUrl(SERVER_URL)
    }

    private fun askRuntimePermissions() {
        if (Build.VERSION.SDK_INT < 23) return
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need.add(Manifest.permission.CAMERA)
        }
        if (Build.VERSION.SDK_INT >= 33) {
            if (checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.READ_MEDIA_IMAGES)
            }
        } else if (Build.VERSION.SDK_INT <= 32) {
            if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED) {
                need.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }
        if (need.isNotEmpty()) {
            requestPermissions(need.toTypedArray(), PERM_REQ)
        }
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != FILE_REQ) return
        val cb = fileCallback
        fileCallback = null
        if (cb == null) return
        if (resultCode != RESULT_OK) {
            cb.onReceiveValue(null)
            return
        }
        try {
            val clip = data?.clipData
            if (clip != null && clip.itemCount > 0) {
                cb.onReceiveValue(Array(clip.itemCount) { i -> clip.getItemAt(i).uri })
                return
            }
            val single = data?.data
            if (single != null) {
                try {
                    if (Build.VERSION.SDK_INT >= 19) {
                        contentResolver.takePersistableUriPermission(
                            single, Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                } catch (_: Exception) {
                }
                cb.onReceiveValue(arrayOf(single))
                return
            }
            @Suppress("DEPRECATION")
            val bmp = data?.extras?.get("data") as? Bitmap
            if (bmp != null) {
                val file = File(cacheDir, "cam_" + System.currentTimeMillis() + ".jpg")
                FileOutputStream(file).use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                }
                cb.onReceiveValue(arrayOf(Uri.fromFile(file)))
                return
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
        cb.onReceiveValue(null)
    }

    override fun onPause() {
        try {
            if (this::webView.isInitialized) {
                webView.onPause()
                webView.pauseTimers()
            }
        } catch (_: Exception) {
        }
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        try {
            if (this::webView.isInitialized) {
                webView.onResume()
                webView.resumeTimers()
            }
        } catch (_: Exception) {
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }
}
