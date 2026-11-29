package com.aiplayer.companion

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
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
    private val capturePermission = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        if (result.resultCode == Activity.RESULT_OK && result.data != null) {
            CrBot.enabled = true
            val service = Intent(this, ScreenCaptureService::class.java).apply {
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
        setContent {
            AiPlayerHome(
                onEnableAccessibility = { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) },
                onStartCapture = {
                    if (AutoTouchService.instance == null) AdviceLog.error("ابتدا سرویس لمس Ai-Player را در تنظیمات دسترس‌پذیری فعال کن")
                    else {
                        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
                        capturePermission.launch(manager.createScreenCaptureIntent())
                    }
                },
                onStopCapture = { stopService(Intent(this, ScreenCaptureService::class.java)) },
                onMatchResult = { won -> CrLearning.finishMatch(won) }
            )
        }
    }
}

@Composable
private fun AiPlayerHome(onEnableAccessibility: () -> Unit, onStartCapture: () -> Unit, onStopCapture: () -> Unit, onMatchResult: (Boolean) -> Unit) {
    var localEnabled by remember { mutableStateOf(CrBot.enabled) }
    var touchReady by remember { mutableStateOf(AutoTouchService.instance != null) }
    var status by remember { mutableStateOf(AdviceLog.lastText) }
    var learningStatus by remember { mutableStateOf(CrLearning.summary()) }
    var learningEnabled by remember { mutableStateOf(CrLearning.isEnabled()) }
    LaunchedEffect(Unit) {
        while (true) {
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
                        Button(onClick = onStartCapture, enabled = touchReady && localEnabled, modifier = Modifier.fillMaxWidth()) {
                            Text("شروع تحلیل و لمس خودکار")
                        }
                        OutlinedButton(onClick = onStopCapture, modifier = Modifier.fillMaxWidth()) { Text("توقف فوری") }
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
                        Text("در این نسخه، حرکت‌های تأییدشدهٔ Ai-Player و نتیجهٔ مسابقه در حافظهٔ محلی ثبت می‌شوند و ترجیح کارت‌ها را به‌صورت محدود تنظیم می‌کنند. تحلیل مستقیم Replayهای TV Royale و آموزش مدل عصبی هنوز در مرحلهٔ بعدی است.", style = MaterialTheme.typography.bodySmall)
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
