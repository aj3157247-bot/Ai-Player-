package com.aiplayer.companion

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        AiSettings.appContext = applicationContext
        setContent { AiPlayerHome() }
    }
}

@Composable
private fun AiPlayerHome() {
    var localEnabled by remember { mutableStateOf(CrBot.enabled) }
    MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
            Column(
                modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Text("Ai-Player", style = MaterialTheme.typography.headlineLarge)
                Text("دستیار هوشمند بازی | نسخه آزمایشی اندروید")

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("موتور تحلیل محلی", style = MaterialTheme.typography.titleMedium)
                        Text("مدل‌های ONNX، اطلاعات کارت‌ها و منطق تصمیم‌گیری کلش رویال در بسته برنامه نگهداری می‌شوند.")
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("فعال‌بودن موتور")
                            Spacer(Modifier.weight(1f))
                            Switch(checked = localEnabled, onCheckedChange = {
                                localEnabled = it
                                CrBot.enabled = it
                            })
                        }
                    }
                }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("اتصال به بازی", style = MaterialTheme.typography.titleMedium)
                        Text("گرفتن تصویر زنده از بازی و اجرای لمس خودکار هنوز به سرویس MediaProjection و سرویس دسترس‌پذیری نیاز دارد؛ این دو بخش در این نسخه فعال نیستند.")
                    }
                }

                Card(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("وضعیت", style = MaterialTheme.typography.titleMedium)
                        Text(AdviceLog.lastText)
                        Text("این برنامه در وضعیت فعلی به‌تنهایی بازی را کنترل نمی‌کند و هیچ تصویری از صفحه گوشی ضبط یا ارسال نمی‌کند.", style = MaterialTheme.typography.bodySmall)
                    }
                }

                Button(
                    onClick = { CrBot.enabled = true; localEnabled = true },
                    modifier = Modifier.fillMaxWidth()
                ) { Text("فعال‌کردن موتور محلی") }
            }
        }
    }
}
