package com.storyloom.studio

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val ObsidianBg = Color(0xFF110D1E)
private val CardBg = Color(0xFF1D152E)
private val GoldAccent = Color(0xFFEECE78)
private val CyanGlow = Color(0xFF76E0F0)
private val CreamText = Color(0xFFF6EDDA)
private val MutedText = Color(0xFFB3A9C4)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            StoryLoomApp()
        }
    }
}

@Composable
fun StoryLoomApp() {
    val context = LocalContext.current
    val styles = remember { ManifestLoader.load(context) }
    var selected by remember { mutableStateOf<StylePack?>(null) }

    Surface(modifier = Modifier.fillMaxSize(), color = ObsidianBg) {
        if (selected == null) {
            GalleryScreen(styles = styles, onSelect = { selected = it })
        } else {
            StyleDetailScreen(style = selected!!, onBack = { selected = null })
        }
    }
}

@Composable
fun GalleryScreen(styles: List<StylePack>, onSelect: (StylePack) -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .padding(20.dp)
    ) {
        Text(
            text = "StoryLoom",
            color = GoldAccent,
            fontSize = 30.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "اختر أسلوب التحريك للبدء (يعمل بدون إنترنت)",
            color = MutedText,
            fontSize = 14.sp,
            modifier = Modifier.padding(top = 4.dp, bottom = 20.dp)
        )

        if (styles.isEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = CardBg),
                border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.4f))
            ) {
                Text(
                    text = "لم يتم العثور على حزم أساليب مدمجة. تأكد من تشغيل خط البناء unpack_styles.py.",
                    color = CreamText,
                    modifier = Modifier.padding(16.dp)
                )
            }
        } else {
            LazyColumn(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(styles) { style ->
                    StyleCard(style = style, onClick = { onSelect(style) })
                }
            }
        }
    }
}

@Composable
fun StyleCard(style: StylePack, onClick: () -> Unit) {
    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        shape = RoundedCornerShape(16.dp),
        colors = CardDefaults.cardColors(containerColor = CardBg),
        border = BorderStroke(1.dp, GoldAccent.copy(alpha = 0.6f))
    ) {
        Column(modifier = Modifier.padding(18.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = style.name,
                    color = GoldAccent,
                    fontSize = 19.sp,
                    fontWeight = FontWeight.Bold
                )
                Surface(
                    color = CyanGlow.copy(alpha = 0.16f),
                    shape = RoundedCornerShape(20.dp)
                ) {
                    Text(
                        text = "v${style.version}",
                        color = CyanGlow,
                        fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                    )
                }
            }
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = style.description,
                color = CreamText,
                fontSize = 14.sp,
                lineHeight = 21.sp
            )
            Spacer(modifier = Modifier.height(10.dp))
            Text(
                text = "فيديو المعاينة (30 ثانية): ${style.previewVideo}",
                color = MutedText,
                fontSize = 12.sp
            )
        }
    }
}

@Composable
fun StyleDetailScreen(style: StylePack, onBack: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        TextButton(onClick = onBack) {
            Text(text = "← العودة إلى الأساليب", color = CyanGlow)
        }
        Text(
            text = style.name,
            color = GoldAccent,
            fontSize = 24.sp,
            fontWeight = FontWeight.Bold
        )
        Text(
            text = "الإصدار v${style.version} — ${style.description}",
            color = CreamText,
            fontSize = 14.sp
        )
        Spacer(modifier = Modifier.height(8.dp))
        Button(
            onClick = { /* Connect user BYOK API flow */ },
            modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = GoldAccent, contentColor = ObsidianBg)
        ) {
            Text("تشغيل عبر مفتاح API الخاص بي (BYOK)", fontWeight = FontWeight.Bold)
        }
        OutlinedButton(
            onClick = { /* Export SKILL.md & import resulting JSON */ },
            modifier = Modifier.fillMaxWidth(),
            border = BorderStroke(1.dp, CyanGlow)
        ) {
            Text("تصدير ملف المهارة / استيراد JSON", color = CyanGlow)
        }
    }
}
