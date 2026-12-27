package ir.ajami.ai

import android.app.AlertDialog
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.*
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.lifecycleScope
import com.google.ai.edge.litertlm.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties

private val INK = Color.parseColor("#14162B")
private val SURFACE = Color.parseColor("#232647")
private val SAFFRON = Color.parseColor("#E8A317")
private val PAPER = Color.parseColor("#F2F0FA")
private val MUTED = Color.parseColor("#9A9CC0")
private const val SYSTEM = "تو Ajami AI هستی، دستیاری فارسی‌زبان. به زبان کاربر پاسخ بده. اگر چیزی را نمی‌دانی صادقانه بگو. در برنامه‌نویسی کد کامل و قابل اجرا ارائه کن."

class MainActivity : ComponentActivity() {
    private var engine: Engine? = null
    private var chat: Conversation? = null
    private var busy = false
    private var mode = "auto"
    private val model by lazy { File(filesDir, "model.litertlm") }
    private lateinit var status: TextView
    private lateinit var list: LinearLayout
    private lateinit var scroll: ScrollView
    private lateinit var input: EditText
    private lateinit var send: Button
    private lateinit var fresh: Button
    private lateinit var pick: Button
    private lateinit var modeButton: Button
    private var history = JSONArray()

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) importModel(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        if (model.exists()) loadOfflineEngine()
        else {
            status.text = "مدل آفلاین نصب نیست؛ حالت آنلاین قابل استفاده است"
            pick.visibility = View.VISIBLE
        }
        updateModeLabel()
    }

    private fun loadOfflineEngine() {
        lifecycleScope.launch {
            status.text = "در حال آماده‌سازی موتور آفلاین…"
            try {
                engine = withContext(Dispatchers.IO) { openEngine() }
                newChat()
                status.text = "موتور آفلاین آماده است"
            } catch (e: Exception) {
                status.text = "موتور آفلاین آماده نشد: ${e.message}"
                pick.visibility = View.VISIBLE
            }
            setBusy(false)
        }
    }

    private fun openEngine(): Engine {
        val prefs = getPreferences(MODE_PRIVATE)
        fun start(backend: Backend) = Engine(
            EngineConfig(modelPath = model.path, backend = backend, cacheDir = cacheDir.path)
        ).also { it.initialize() }
        if (!prefs.getBoolean("skipGpu", false)) {
            try {
                return start(Backend.GPU())
            } catch (e: Exception) {
                prefs.edit().putBoolean("skipGpu", true).apply()
                android.util.Log.w("AjamiAI", "GPU failed; falling back to CPU on this and future launches", e)
            }
        }
        return start(Backend.CPU())
    }

    private fun importModel(uri: Uri) {
        lifecycleScope.launch {
            pick.visibility = View.GONE
            status.text = "در حال کپی مدل؛ برنامه را نبندید"
            try {
                withContext(Dispatchers.IO) {
                    val tmp = File(filesDir, "model.tmp")
                    contentResolver.openInputStream(uri)!!.use { src ->
                        tmp.outputStream().use { src.copyTo(it, 1 shl 20) }
                    }
                    java.nio.file.Files.move(tmp.toPath(), model.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                }
                engine?.close()
                engine = null
                loadOfflineEngine()
            } catch (e: Exception) {
                status.text = "کپی نشد: ${e.message}"
                pick.visibility = View.VISIBLE
            }
        }
    }

    private fun newChat() {
        chat?.close()
        chat = engine?.createConversation(ConversationConfig(systemInstruction = Contents.of(SYSTEM)))
        history = JSONArray()
        list.removeAllViews()
        status.text = when (mode) {
            "offline" -> "حالت آفلاین"
            "online" -> "حالت آنلاین"
            else -> "حالت هوشمند ترکیبی"
        }
        setBusy(false)
    }

    private fun ask() {
        val question = input.text.toString().trim()
        if (question.isEmpty() || busy) return
        input.setText("")
        bubble(question, true)
        val answer = bubble("…", false)
        setBusy(true)
        lifecycleScope.launch {
            try {
                val useOnline = when (mode) {
                    "offline" -> false
                    "online" -> true
                    else -> isNetworkAvailable() && hasOnlineConfig()
                }
                if (useOnline) {
                    try {
                        val result = withContext(Dispatchers.IO) { callOnline(question) }
                        answer.text = result
                        history.put(JSONObject().put("role", "user").put("content", question))
                        history.put(JSONObject().put("role", "assistant").put("content", result))
                        status.text = "پاسخ از موتور آنلاین"
                    } catch (onlineError: Exception) {
                        if (mode != "auto" || chat == null) throw onlineError
                        status.text = "اتصال آنلاین ناموفق؛ بازگشت به آفلاین"
                        answer.text = "اتصال آنلاین برقرار نشد؛ در حال استفاده از مدل آفلاین…"
                        val out = StringBuilder()
                        chat!!.sendMessageAsync(question).flowOn(Dispatchers.IO).collect {
                            out.append(it.toString())
                            answer.text = out.toString()
                            scroll.post { scroll.scrollTo(0, list.height) }
                        }
                        history.put(JSONObject().put("role", "user").put("content", question))
                        history.put(JSONObject().put("role", "assistant").put("content", out.toString()))
                    }
                } else {
                    val current = chat
                    if (current == null) {
                        answer.text = if (mode == "online") "تنظیمات آنلاین را کامل کنید." else "برای استفاده آفلاین ابتدا فایل مدل litertlm را انتخاب کنید."
                    } else {
                        val out = StringBuilder()
                        current.sendMessageAsync(question).flowOn(Dispatchers.IO).collect {
                            out.append(it.toString())
                            answer.text = out.toString()
                            scroll.post { scroll.scrollTo(0, list.height) }
                        }
                        status.text = "پاسخ از موتور آفلاین"
                    }
                }
            } catch (e: Exception) {
                answer.text = "خطای اتصال یا سرویس: ${e.message}\nتنظیمات API و اینترنت را بررسی کنید."
                status.text = "خطا در پاسخ‌گویی"
            }
            scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
            setBusy(false)
        }
    }

    private fun isNetworkAvailable(): Boolean {
        val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
        return cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }?.hasCapability(
            android.net.NetworkCapabilities.NET_CAPABILITY_INTERNET
        ) == true
    }

    private fun hasOnlineConfig(): Boolean =
        getPreferences(MODE_PRIVATE).getString("baseUrl", "").orEmpty().isNotBlank() &&
        getPreferences(MODE_PRIVATE).getString("modelName", "").orEmpty().isNotBlank() &&
        readApiKey().isNotBlank()

    private fun callOnline(question: String): String {
        val prefs = getPreferences(MODE_PRIVATE)
        val base = prefs.getString("baseUrl", "https://api.openai.com/v1")!!.trim().trimEnd('/')
        val modelName = prefs.getString("modelName", "gpt-4o-mini")!!.trim()
        val key = readApiKey()
        require(base.startsWith("https://")) { "آدرس سرویس باید با https:// شروع شود." }
        require(key.isNotBlank()) { "کلید API ثبت نشده است." }
        val messages = JSONArray()
        messages.put(JSONObject().put("role", "system").put("content", SYSTEM))
        val recent = (0 until history.length()).toList().takeLast(12)
        for (i in recent) {
            val item = history.getJSONObject(i)
            if (item.optString("role") != "system") messages.put(item)
        }
        messages.put(JSONObject().put("role", "user").put("content", question))
        val body = JSONObject()
            .put("model", modelName)
            .put("messages", messages)
            .put("temperature", 0.7)
            .put("stream", false)
        val conn = (URL("$base/chat/completions").openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 20000
            readTimeout = 90000
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Authorization", "Bearer $key")
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val response = stream.bufferedReader().use { it.readText() }
            if (code !in 200..299) throw IllegalStateException("HTTP $code: ${response.take(700)}")
            val root = JSONObject(response)
            return root.getJSONArray("choices").getJSONObject(0)
                .getJSONObject("message").optString("content", "پاسخ خالی از سرویس دریافت شد.")
        } finally {
            conn.disconnect()
        }
    }

    private fun configureApi() {
        val p = getPreferences(MODE_PRIVATE)
        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(4))
        }
        fun field(hintText: String, value: String, secret: Boolean = false): EditText {
            val e = EditText(this).apply {
                hint = hintText
                setSingleLine(true)
                setText(value)
                setTextColor(PAPER)
                setHintTextColor(MUTED)
                if (secret) inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            layout.addView(e)
            return e
        }
        val urlField = field("Base URL مثل https://api.openai.com/v1", p.getString("baseUrl", "https://api.openai.com/v1") ?: "")
        val modelField = field("نام مدل مثل gpt-4o-mini", p.getString("modelName", "gpt-4o-mini") ?: "")
        val keyField = field("API Key", readApiKey(), true)
        AlertDialog.Builder(this).setTitle("تنظیم موتور آنلاین")
            .setMessage("از APIهای سازگار با قالب OpenAI Chat Completions پشتیبانی می‌شود.")
            .setView(layout)
            .setNegativeButton("انصراف", null)
            .setPositiveButton("ذخیره") { _, _ ->
                p.edit()
                    .putString("baseUrl", urlField.text.toString().trim().trimEnd('/'))
                    .putString("modelName", modelField.text.toString().trim())
                    .apply()
                saveApiKey(keyField.text.toString())
                status.text = if (hasOnlineConfig()) "تنظیمات آنلاین ذخیره شد" else "تنظیمات آنلاین ناقص است"
            }.show()
    }

    private fun updateModeLabel() {
        modeButton.text = when (mode) {
            "offline" -> "موتور: آفلاین"
            "online" -> "موتور: آنلاین"
            else -> "موتور: خودکار"
        }
    }

    private fun chooseMode() {
        val labels = arrayOf("خودکار (آنلاین با اینترنت، در غیر این صورت آفلاین)", "فقط آفلاین", "فقط آنلاین")
        val values = arrayOf("auto", "offline", "online")
        AlertDialog.Builder(this).setTitle("انتخاب موتور")
            .setSingleChoiceItems(labels, values.indexOf(mode)) { dialog, which ->
                mode = values[which]
                updateModeLabel()
                status.text = labels[which]
                dialog.dismiss()
            }.setNegativeButton("بستن", null).show()
    }

    private fun keyStoreKey(): SecretKey {
        val ks = java.security.KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = "ajami_ai_api_key_v1"
        (ks.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    private fun saveApiKey(value: String) {
        if (value.isBlank()) {
            getPreferences(MODE_PRIVATE).edit().remove("apiKeyEnc").apply()
            return
        }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, keyStoreKey())
        val encrypted = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val packed = cipher.iv + encrypted
        getPreferences(MODE_PRIVATE).edit()
            .putString("apiKeyEnc", Base64.getEncoder().encodeToString(packed)).apply()
    }

    private fun readApiKey(): String {
        return try {
            val packed = Base64.getDecoder().decode(getPreferences(MODE_PRIVATE).getString("apiKeyEnc", "") ?: "")
            val iv = packed.copyOfRange(0, 12)
            val encrypted = packed.copyOfRange(12, packed.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, keyStoreKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) { "" }
    }

    private fun setBusy(value: Boolean) {
        busy = value
        send.isEnabled = !value
        send.alpha = if (send.isEnabled) 1f else 0.4f
        fresh.isEnabled = !value
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun round(color: Int) = GradientDrawable().apply { setColor(color); cornerRadius = dp(18).toFloat() }

    private fun button(label: String, onTap: () -> Unit) = Button(this).apply {
        text = label; isAllCaps = false; setTextColor(INK); background = round(SAFFRON)
        setPadding(dp(12), 0, dp(12), 0); setOnClickListener { onTap() }
    }

    private fun bubble(content: String, user: Boolean): TextView {
        val view = TextView(this).apply {
            setTextIsSelectable(true); text = content; textSize = 16f
            textDirection = View.TEXT_DIRECTION_FIRST_STRONG
            setTextColor(if (user) INK else PAPER)
            setLineSpacing(dp(4).toFloat(), 1f); setPadding(dp(14), dp(10), dp(14), dp(10))
            if (user) background = round(SAFFRON)
        }
        list.addView(view, LinearLayout.LayoutParams(if (user) -2 else -1, -2).apply {
            gravity = Gravity.START; topMargin = dp(12)
        })
        return view
    }

    private fun buildUi() {
        val title = TextView(this).apply {
            text = "AJAMI AI PRO MAX"; textSize = 23f
            setTypeface(typeface, Typeface.BOLD); setTextColor(SAFFRON)
        }
        status = TextView(this).apply { textSize = 12f; setTextColor(MUTED) }
        fresh = button("گفتگوی تازه") { newChat() }
        modeButton = button("موتور: خودکار") { chooseMode() }
        val settings = button("API") { configureApi() }
        val names = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; addView(title); addView(status)
        }
        val header = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(names, LinearLayout.LayoutParams(0, -2, 1f))
            addView(modeButton); addView(settings); addView(fresh)
        }
        list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll = ScrollView(this).apply { addView(list) }
        pick = button("انتخاب فایل مدل آفلاین") { picker.launch(arrayOf("*/*")) }
        pick.visibility = View.GONE
        input = EditText(this).apply {
            hint = "پیام بنویسید"; setTextColor(PAPER); setHintTextColor(MUTED)
            background = round(SURFACE); setPadding(dp(16), dp(12), dp(16), dp(12)); maxLines = 5
        }
        send = button("بفرست") { ask() }
        val row = LinearLayout(this).apply {
            gravity = Gravity.BOTTOM
            addView(input, LinearLayout.LayoutParams(0, -2, 1f).apply { marginEnd = dp(8) })
            addView(send)
        }
        val page = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12))
            addView(header); addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(pick); addView(row, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(8) })
        }
        val root = FrameLayout(this).apply {
            setBackgroundColor(INK); layoutDirection = View.LAYOUT_DIRECTION_RTL
            addView(page)
            setOnApplyWindowInsetsListener { v, insets ->
                val b = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                v.setPadding(b.left, b.top, b.right, b.bottom); WindowInsets.CONSUMED
            }
        }
        setContentView(root)
        setBusy(false)
    }

    override fun onDestroy() {
        chat?.close(); engine?.close(); super.onDestroy()
    }
}
