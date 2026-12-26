package com.aiplayer.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    private var pendingMode = CrRunMode.PLAY

    private val capturePermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            CrBot.enabled = pendingMode == CrRunMode.PLAY
            val service = Intent(this, ScreenCaptureService::class.java).apply {
                putExtra(ScreenCaptureService.EXTRA_MODE, pendingMode.name)
                putExtra(ScreenCaptureService.EXTRA_RESULT, result.resultCode)
                putExtra(ScreenCaptureService.EXTRA_DATA, result.data)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(service) else startService(service)
        } else AdviceLog.error("اجازهٔ نمایش و تحلیل صفحه رد شد")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AiSettings.appContext = applicationContext
        CrLearning.init(applicationContext)
        CrPlayMemory.init(applicationContext)
        // Learning round the clock: switched on once for this version (the user can still turn it off), and the schedules
        // of an already enabled learner are renewed at every start, so the new 15-minute rhythm really applies.
        val boot = getSharedPreferences("cr_boot", MODE_PRIVATE)
        if (!boot.getBoolean("learn24_v1", false)) {
            boot.edit().putBoolean("learn24_v1", true).apply()
            CrKnowledge.setEnabled(applicationContext, true)
            CrNightLearner.setEnabled(applicationContext, true)
        } else {
            if (CrKnowledge.enabled(applicationContext)) CrKnowledge.setEnabled(applicationContext, true)
            if (CrNightLearner.enabled(applicationContext)) CrNightLearner.setEnabled(applicationContext, true)
        }
        setContent {
            AiPlayerHome(
                onEnableAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                onStartCapture = { startMode(CrRunMode.PLAY) },
                onStartLearning = { mode -> startMode(mode) },
                onStopCapture = { stopService(Intent(this, ScreenCaptureService::class.java)) },
                onMatchResult = { won -> CrLearning.finishMatch(won) }
            )
        }
    }

    /** Starts the capture in a mode. The accessibility service is needed for the touch marks and the learning mark. */
    private fun startMode(mode: CrRunMode) {
        if (AutoTouchService.instance == null) {
            AdviceLog.error("ابتدا سرویس Ai-Player را در تنظیمات دسترس‌پذیری فعال کن")
            return
        }
        if (ScreenCaptureService.running) {
            AdviceLog.error("اول «توقف» را بزن، بعد حالت دیگر را شروع کن")
            return
        }
        pendingMode = mode
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        capturePermission.launch(manager.createScreenCaptureIntent())
    }

    override fun onResume() {
        super.onResume()
    }
}

@Composable
private fun AiPlayerHome(onEnableAccessibility: () -> Unit, onStartCapture: () -> Unit, onStartLearning: (CrRunMode) -> Unit, onStopCapture: () -> Unit, onMatchResult: (Boolean) -> Unit) {
    var localEnabled by remember { mutableStateOf(CrBot.enabled) }
    var recordBot by remember { mutableStateOf(CrRecorder.botGames) }
    var recordLite by remember { mutableStateOf(CrRecorder.lite) }
    var recordLiteOwn by remember { mutableStateOf(CrRecorder.liteOwn) }
    var touchReady by remember { mutableStateOf(AutoTouchService.instance != null) }
    var status by remember { mutableStateOf(AdviceLog.lastText) }
    var learningStatus by remember { mutableStateOf(CrLearning.summary()) }
    var learningEnabled by remember { mutableStateOf(CrLearning.isEnabled()) }
    var running by remember { mutableStateOf(ScreenCaptureService.running) }
    var mode by remember { mutableStateOf(CrMode.current) }
    var stats by remember { mutableStateOf(CrPlayMemory.stats()) }
    var useLearned by remember { mutableStateOf(CrPlayMemory.useLearned) }
    var useBrain by remember { mutableStateOf(CrPlayMemory.useBrain) }
    var autoTv by remember { mutableStateOf(CrPlayMemory.autoTv) }
    val appCtx = androidx.compose.ui.platform.LocalContext.current
    var nightOn by remember { mutableStateOf(CrNightLearner.enabled(appCtx)) }
    var nightText by remember { mutableStateOf(CrNightLearner.summary(appCtx)) }
    var lessonText by remember { mutableStateOf(CrMistakes.summary()) }
    var useOpenRouter by remember { mutableStateOf(CrKnowledge.provider(appCtx) == "openrouter") }
    var groqKey by remember { mutableStateOf(CrKnowledge.key(appCtx)) }
    var groqModel by remember { mutableStateOf(CrKnowledge.model(appCtx)) }
    var knowOn by remember { mutableStateOf(CrKnowledge.enabled(appCtx)) }
    var useKnow by remember { mutableStateOf(CrKnowledge.useKnowledge(appCtx)) }
    var sourceText by remember { mutableStateOf("") }
    var knowText by remember { mutableStateOf(CrKnowledge.summary(appCtx)) }
    var showKnow by remember { mutableStateOf(false) }
    var neuralText by remember { mutableStateOf(CrNeural.summary(appCtx)) }
    var neuralOn by remember { mutableStateOf(CrNeural.enabled(appCtx)) }
    var memText by remember { mutableStateOf(CrMemoryNet.summary(appCtx)) }
    var memOn by remember { mutableStateOf(CrMemoryNet.enabled(appCtx)) }
    var flOn by remember { mutableStateOf(FirstLightClient.enabled(appCtx)) }
    var flUrl by remember { mutableStateOf(FirstLightClient.url(appCtx)) }
    val policyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val msg = CrNeural.import(appCtx, uri)
            neuralOn = CrNeural.enabled(appCtx)
            neuralText = msg + "\n" + CrNeural.summary(appCtx)
        }
    }
    val memPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val msg = CrMemoryNet.import(appCtx, uri)
            memOn = CrMemoryNet.enabled(appCtx)
            memText = msg + "\n" + CrMemoryNet.summary(appCtx)
        }
    }
    var counterText by remember { mutableStateOf(CrCounters.summary(appCtx)) }
    val counterPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val msg = CrCounters.import(appCtx, uri)
            counterText = msg + "\n" + CrCounters.summary(appCtx)
        }
    }
    var knowDump by remember { mutableStateOf("") }
    LaunchedEffect(Unit) {
        while (true) {
            running = ScreenCaptureService.running
            mode = CrMode.current
            stats = CrPlayMemory.stats()
            useLearned = CrPlayMemory.useLearned
            useBrain = CrPlayMemory.useBrain
            autoTv = CrPlayMemory.autoTv
            nightText = CrNightLearner.summary(appCtx)
            lessonText = CrMistakes.summary()
            knowText = CrKnowledge.summary(appCtx)
            touchReady = AutoTouchService.instance != null
            status = AdviceLog.lastText
            learningStatus = CrLearning.summary()
            learningEnabled = CrLearning.isEnabled()
            kotlinx.coroutines.delay(700)
        }
    }
    MaterialTheme {
        Surface(Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Ai-Player", style = MaterialTheme.typography.headlineLarge)
                Text("دستیار هوشمند کلش رویال | پردازش محلی روی گوشی")
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("موتور هوش مصنوعی محلی", style = MaterialTheme.typography.titleMedium)
                        Text("مدل‌های ONNX و منطق تصمیم‌گیری روی گوشی اجرا می‌شوند؛ تصویر بازی به سرور ارسال نمی‌شود.")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("فعال‌بودن موتور")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = localEnabled, onCheckedChange = { localEnabled = it; CrBot.enabled = it })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("ضبط بازی خود ربات")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = recordBot, onCheckedChange = { recordBot = it; CrRecorder.botGames = it })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("ضبط بازی ربات: فقط عدد، بدون تصویر")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = recordLite, onCheckedChange = { recordLite = it; CrRecorder.lite = it })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("ضبط بازی خودم: فقط عدد، بدون تصویر")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = recordLiteOwn, onCheckedChange = { recordLiteOwn = it; CrRecorder.liteOwn = it })
                        }
                        Text("فایل ضبط در پوشهٔ Download/AiPlayer ذخیره می‌شود.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("مرحله ۱: اجازه لمس خودکار", style = MaterialTheme.typography.titleMedium)
                        Text(if (touchReady) "سرویس لمس متصل است." else "برای اجرای حرکت‌ها، سرویس دسترس‌پذیری را خودت فعال کن.")
                        Button(onClick = onEnableAccessibility, modifier = Modifier.fillMaxWidth()) {
                            Text(if (touchReady) "بازکردن تنظیمات دسترس‌پذیری" else "فعال‌سازی سرویس لمس")
                        }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("مرحله ۲: اتصال به بازی", style = MaterialTheme.typography.titleMedium)
                        Text("شروع را بزن و اجازهٔ ضبط صفحه را تأیید کن. سپس به Clash Royale برو. پردازش فقط روی دستگاه انجام می‌شود.")
                        Button(onClick = onStartCapture, enabled = touchReady && localEnabled && !running, modifier = Modifier.fillMaxWidth()) {
                            Text("شروع تحلیل و لمس خودکار")
                        }
                        OutlinedButton(onClick = onStopCapture, modifier = Modifier.fillMaxWidth()) { Text("توقف فوری") }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("یادگیری از مشاهده (جدا از لمس خودکار)", style = MaterialTheme.typography.titleMedium)
                        Text("در این حالت ربات هیچ کارتی نمی‌گذارد و فقط می‌بیند. در «یادگیری از ویدئو TV Royale» با روشن بودن گزینهٔ خودکار، فقط دکمهٔ Watch و برگشت را لمس می‌کند و ویدئوها را یکی‌یکی می‌بیند و یاد می‌گیرد؛ فقط کافی است صفحهٔ TV Royale (لیست بازی‌ها) را باز بگذاری. یک علامت قرمز بالای صفحه نشان می‌دهد که در حال یادگیری است. اول سرویس لمس (مرحله ۱) را فعال کن.", style = MaterialTheme.typography.bodySmall)
                        if (running && CrMode.learning) {
                            Text(
                                if (mode == CrRunMode.RECORD) "● در حال ضبط بازی" else if (mode == CrRunMode.LEARN_VIDEO) "● در حال یادگیری از ویدئو TV Royale" else "● در حال یادگیری از بازی خودم",
                                style = MaterialTheme.typography.titleSmall
                            )
                        }
                        Button(onClick = { onStartLearning(CrRunMode.LEARN_SELF) }, enabled = touchReady && !running, modifier = Modifier.fillMaxWidth()) {
                            Text("شروع یادگیری از بازی خودم")
                        }
                        Button(onClick = { onStartLearning(CrRunMode.LEARN_VIDEO) }, enabled = touchReady && !running, modifier = Modifier.fillMaxWidth()) {
                            Text("شروع یادگیری از ویدئو TV Royale")
                        }
                        Button(onClick = { onStartLearning(CrRunMode.RECORD) }, enabled = touchReady && !running, modifier = Modifier.fillMaxWidth()) {
                            Text("ضبط بازی من برای تنظیم شبیه‌ساز")
                        }
                        OutlinedButton(onClick = onStopCapture, enabled = running, modifier = Modifier.fillMaxWidth()) { Text("توقف یادگیری / ضبط") }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("خودکار: تماشای پشت‌سرهم ویدئوهای TV Royale")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = autoTv, onCheckedChange = { autoTv = it; CrPlayMemory.autoTv = it })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("مغز تاکتیکی (شبیه‌ساز ۸ ثانیه‌ای) در لمس خودکار")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = useBrain, onCheckedChange = { useBrain = it; CrPlayMemory.useBrain = it })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("استفاده از یادگرفته‌ها در لمس خودکار")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = useLearned, onCheckedChange = { useLearned = it; CrPlayMemory.useLearned = it })
                        }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("آمار یادگیری", style = MaterialTheme.typography.titleMedium)
                        Text("حرکت‌های یادگرفته‌شده: ${stats.total}  (بازی من: ${stats.self} | ویدئو: ${stats.replayBottom} | حریف ویدئو: ${stats.replayTop})")
                        Text("با محل مشخص: ${stats.located} | کارت‌های متفاوت: ${stats.distinctCards}")
                        Text("جلسه‌های یادگیری: ${stats.sessions} | بازی‌های دیده‌شده: ${stats.battles} | مدت: ${stats.minutes} دقیقه")
                        if (stats.topCards.isNotEmpty()) {
                            Text("کارت‌های پرتکرار: " + stats.topCards.joinToString("، ") { it.first + "×" + it.second })
                        }
                        if (stats.total > 0) {
                            Text("میانگین الکسیر هنگام گذاشتن کارت: ${"%.1f".format(stats.avgElixir)}")
                            Text("خط چپ/راست: ${stats.leftPct}% / ${stats.rightPct}% | دفاعی: ${stats.defensePct}%")
                        }
                        Text(
                            if (stats.total >= CrPlayMemory.MIN_TOTAL) "آماده برای استفاده در لمس خودکار" else "هنوز کم است؛ حداقل ${CrPlayMemory.MIN_TOTAL} حرکت لازم است (الان ${stats.total})",
                            style = MaterialTheme.typography.bodySmall
                        )
                        OutlinedButton(onClick = { CrPlayMemory.clear(); stats = CrPlayMemory.stats() }, modifier = Modifier.fillMaxWidth()) {
                            Text("پاک کردن حافظهٔ یادگیری از مشاهده")
                        }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("معلم هوش مصنوعی (Groq / OpenRouter)", style = MaterialTheme.typography.titleMedium)
                        Text("هوش مصنوعی دربارهٔ هر کارت می‌خواند (ویکی و منابعی که خودت اضافه می‌کنی) و می‌نویسد کجا گذاشته شود، چه چیزی آن را می‌شکند و با چه چیزی خوب است. مغز بات این دانش را بررسی‌شده و با وزن محدود در تصمیمش به کار می‌برد. فقط متن به Groq فرستاده می‌شود، نه عکس بازی. کلید فقط روی همین گوشی می‌ماند.", style = MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("سرویس: " + (if (useOpenRouter) "OpenRouter (مدل‌های قوی‌تر، پولی)" else "Groq (سریع، رایگان)"))
                            Spacer(Modifier.weight(1f))
                            Switch(checked = useOpenRouter, onCheckedChange = {
                                useOpenRouter = it
                                CrKnowledge.setProvider(appCtx, if (it) "openrouter" else "groq")
                                groqKey = CrKnowledge.key(appCtx)
                                groqModel = CrKnowledge.model(appCtx)
                            })
                        }
                        OutlinedTextField(
                            value = groqKey,
                            onValueChange = { groqKey = it; CrKnowledge.setKey(appCtx, it) },
                            label = { Text("کلید API این سرویس") },
                            singleLine = true,
                            visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedTextField(
                            value = groqModel,
                            onValueChange = { groqModel = it; CrKnowledge.setModel(appCtx, it) },
                            label = { Text("نام مدل") },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth()
                        )
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("یادگیری ۲۴ ساعته (هر ۱۵ دقیقه، با اینترنت)")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = knowOn, onCheckedChange = { knowOn = it; CrKnowledge.setEnabled(appCtx, it) })
                        }
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("استفاده از دانش در بازی")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = useKnow, onCheckedChange = { useKnow = it; CrKnowledge.setUseKnowledge(appCtx, it) })
                        }
                        OutlinedTextField(
                            value = sourceText,
                            onValueChange = { sourceText = it },
                            label = { Text("منبع دلخواه: آدرس صفحه یا متن (مثلاً زیرنویس ویدئو)") },
                            modifier = Modifier.fillMaxWidth()
                        )
                        OutlinedButton(onClick = { CrKnowledge.addSource(appCtx, sourceText); sourceText = "" }, modifier = Modifier.fillMaxWidth()) { Text("افزودن منبع به صف") }
                        Button(onClick = { CrKnowledge.runNow(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("یادگیری همین الان (۸ دقیقه)") }
                        OutlinedButton(onClick = { CrKnowledge.clear(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("پاک کردن دانش") }
                        Text(knowText, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { showKnow = !showKnow; if (showKnow) knowDump = CrKnowledge.dump(appCtx) }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (showKnow) "پنهان کردن آموخته‌ها" else "نمایش آنچه هوش مصنوعی آموخته")
                        }
                        if (showKnow) Text(knowDump, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("مدل FirstLight (اجرا در Colab)", style = MaterialTheme.typography.titleMedium)
                        Text("نوت‌بوک firstlight_bridge/FirstLight_Colab.ipynb را در Colab اجرا کن و آدرس https که چاپ می‌کند را اینجا بگذار. اگر سرور در دسترس نباشد، ربات خودکار با مغز فعلی بازی می‌کند.", style = MaterialTheme.typography.bodySmall)
                        OutlinedTextField(value = flUrl, onValueChange = { flUrl = it; FirstLightClient.setUrl(appCtx, it) }, label = { Text("آدرس سرور (https://…)") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Switch(checked = flOn, onCheckedChange = { FirstLightClient.setEnabled(appCtx, it); flOn = it })
                            Text("FirstLight تصمیم بگیرد")
                        }
                        if (FirstLightClient.lastNote.isNotEmpty()) Text("آخرین پیام: " + FirstLightClient.lastNote, style = MaterialTheme.typography.bodySmall)
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("شبکهٔ آموزش‌دیده (آموزش میلیونی در Colab)", style = MaterialTheme.typography.titleMedium)
                        Text("آموزش واقعی روی گوشی ممکن نیست؛ با پوشهٔ trainer در Colab/Kaggle میلیون‌ها بازی شبیه‌سازی می‌شود و فایل policy.json ساخته می‌شود. هشدار: برد بالا در شبیه‌ساز دلیل برد در بازی واقعی نیست؛ شبکه را فقط وقتی روشن کن که در چند بازی واقعی از مغز بهتر بود. به‌طور پیش‌فرض خاموش است.", style = MaterialTheme.typography.bodySmall)
                        Text(neuralText, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { policyPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("وارد کردن policy.json") }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Switch(checked = neuralOn, onCheckedChange = { CrNeural.setEnabled(appCtx, it); neuralOn = it; if (it) { CrMemoryNet.setEnabled(appCtx, false); memOn = false; memText = CrMemoryNet.summary(appCtx) }; neuralText = CrNeural.summary(appCtx) })
                            Text("به‌جای مغز تصمیم بگیرد")
                        }
                        OutlinedButton(onClick = { CrNeural.remove(appCtx); neuralOn = false; neuralText = CrNeural.summary(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("حذف شبکه") }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("شبکهٔ حافظه‌دار جدید (۴۱ ورودی)", style = MaterialTheme.typography.titleMedium)
                        Text("نسخهٔ حافظه‌دار همان شبکهٔ آموزش‌دیده است، با ۸ عدد اضافه دربارهٔ آخرین کارت‌های حریف (هزینه، سمت، سرعت بازی). فایل را با پوشهٔ trainer_v41 در Colab بساز و اینجا وارد کن. فقط یکی از دو شبکه (معمولی یا حافظه‌دار) تصمیم می‌گیرد؛ هر دو به‌طور پیش‌فرض خاموش‌اند.", style = MaterialTheme.typography.bodySmall)
                        Text(memText, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { memPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("وارد کردن policy_memory.json") }
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            Switch(checked = memOn, onCheckedChange = {
                                CrMemoryNet.setEnabled(appCtx, it); memOn = it
                                if (it) { CrNeural.setEnabled(appCtx, false); neuralOn = false; neuralText = CrNeural.summary(appCtx) }
                                memText = CrMemoryNet.summary(appCtx)
                            })
                            Text("فعال‌سازی مدل حافظه‌دار")
                        }
                        OutlinedButton(onClick = { CrMemoryNet.remove(appCtx); memOn = false; memText = CrMemoryNet.summary(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("حذف مدل حافظه‌دار") }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("جدول پاسخ دفاعی", style = MaterialTheme.typography.titleMedium)
                        Text("از ریپلی‌های واقعی: برنده‌ها در برابر هر حمله چه کارتی و کجا گذاشته‌اند. فقط به مغز تاکتیکی هنگام دفاع کمک می‌کند.", style = MaterialTheme.typography.bodySmall)
                        Text(counterText, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { counterPicker.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) { Text("وارد کردن counters.json") }
                        OutlinedButton(onClick = { CrCounters.remove(appCtx); counterText = CrCounters.summary(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("حذف جدول") }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("یادگیری شبانهٔ آفلاین (بازی با خودش)", style = MaterialTheme.typography.titleMedium)
                        Text("وقتی گوشی شارژ می‌شود یا بیکار است (نه وسط یک نبرد)، بدون اینترنت و بدون باز بودن بازی، مغز تاکتیکی در شبیه‌ساز با نسخهٔ کمی تغییرکردهٔ خودش بازی می‌کند و تغییرهای برنده را نگه می‌دارد. این فقط مغز تاکتیکی دک‌های غیر از الکترو جاینت را بهتر می‌کند. شبیه‌ساز ساده‌شده است و نتیجه تضمین بازی بهتر در بازی واقعی نیست.", style = MaterialTheme.typography.bodySmall)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("فعال‌سازی ۲۴ ساعته (شارژ یا گوشی بیکار)")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = nightOn, onCheckedChange = { nightOn = it; CrNightLearner.setEnabled(appCtx, it) })
                        }
                        Button(onClick = { CrNightLearner.runNow(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("اجرای آزمایشی همین الان (۸ دقیقه)") }
                        OutlinedButton(onClick = { CrNightLearner.resetTune(appCtx) }, modifier = Modifier.fillMaxWidth()) { Text("بازگشت به تنظیمات اولیه") }
                        Text(nightText, style = MaterialTheme.typography.bodySmall)
                        Text("درس گرفتن از اشتباه: هر حرکت بعد از ۷٫۵ ثانیه داوری می‌شود؛ حرکتی که جواب نداد در همان وضعیت تکرار نمی‌شود.", style = MaterialTheme.typography.bodySmall)
                        Text(lessonText, style = MaterialTheme.typography.bodySmall)
                        OutlinedButton(onClick = { CrMistakes.clear(); lessonText = CrMistakes.summary() }, modifier = Modifier.fillMaxWidth()) { Text("پاک کردن درس‌های اشتباه") }
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("وضعیت سیستم", style = MaterialTheme.typography.titleMedium)
                        Text(status)
                        Text("قبل از استفاده در مسابقه واقعی، عملکرد را در تمرین آزمایش کن. لمس خودکار فقط پس از تأیید مجوزهای اندروید فعال می‌شود.", style = MaterialTheme.typography.bodySmall)
                    }
                }
                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("مرکز یادگیری ترکیبی", style = MaterialTheme.typography.titleMedium)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("فعال‌سازی ثبت تجربه و یادگیری")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = learningEnabled, onCheckedChange = {
                                learningEnabled = it
                                CrLearning.setEnabled(it)
                                learningStatus = CrLearning.summary()
                            })
                        }
                        Text(learningStatus, style = MaterialTheme.typography.bodySmall)
                        Text("در این نسخه، حرکت‌های تأییدشدهٔ Ai-Player و نتیجهٔ مسابقه در حافظهٔ محلی ثبت می‌شوند و ترجیح کارت‌ها را به‌صورت محدود تنظیم می‌کنند. یادگیری از ویدئوهای TV Royale در بخش «یادگیری از مشاهده» فعال است و حرکت‌های آن هم در انتخاب کارت و جای گذاشتن استفاده می‌شود؛ آموزش مدل عصبی هنوز در مرحلهٔ بعدی است.", style = MaterialTheme.typography.bodySmall)
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { onMatchResult(true); learningStatus = CrLearning.summary() }, modifier = Modifier.weight(1f)) { Text("ثبت برد") }
                            OutlinedButton(onClick = { onMatchResult(false); learningStatus = CrLearning.summary() }, modifier = Modifier.weight(1f)) { Text("ثبت باخت") }
                        }
                    }
                }
            }
        }
    }
}
