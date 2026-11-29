package com.openmausbot.companion.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.openmausbot.companion.core.RelayReview

/** Standalone consent component for the new Techochef client.
 * Only displays the public server identity; does not initiate or claim a connection.
 * The caller must enforce a fresh explicit approval at the transport boundary.
 */
@Composable
fun TechochefRelayReview(
    review: RelayReview,
    busy: Boolean,
    onConfirm: () -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier=modifier,shape=MaterialTheme.shapes.large,tonalElevation=2.dp) {
        Column(Modifier.padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text("اتصال امن تکوشف",style=MaterialTheme.typography.titleLarge)
            when (review) {
                is RelayReview.Confirm -> {
                    Text("هویت سرور را با صفحه جفت‌سازی رایانه مقایسه کن.")
                    Text("اثر انگشت کلید سرور",style=MaterialTheme.typography.labelLarge)
                    Text(review.identity.fingerprint,fontFamily=FontFamily.Monospace,
                        style=MaterialTheme.typography.bodySmall)
                    Text("مسیر ارتباط: Relay با رمزنگاری سرتاسری",style=MaterialTheme.typography.bodyMedium)
                    review.identity.relayNodes.forEach { Text(it,style=MaterialTheme.typography.bodySmall) }
                    Text("تأیید هویت به معنای برقراری اتصال نیست. برنامه باید پاسخ رمزنگاری‌شده سرور را بررسی کند.",
                        style=MaterialTheme.typography.bodySmall,color=MaterialTheme.colorScheme.onSurfaceVariant)
                    Button(onClick=onConfirm, enabled=!busy,modifier=Modifier.fillMaxWidth()) {
                        Text(if(busy)"در حال بررسی…" else "تأیید هویت و ادامه")
                    }
                }
                RelayReview.UpdateRequired -> Text("برای این پروتکل به نسخه جدیدتر نیاز است.")
                RelayReview.Invalid -> Text("اطلاعات هویت سرور معتبر نیست. دوباره QR رسمی را درخواست کن.")
                RelayReview.LocalOnly -> Text("سرور این دستگاه را فقط برای اتصال محلی مجاز کرده است.")
                RelayReview.RelayNotAvailable -> Text("Relay برای این سرور در دسترس نیست.")
                RelayReview.IdentityChanged -> Text("هویت سرور تغییر کرده است. اتصال متوقف شد؛ جفت‌سازی جدید لازم است.")
            }
            OutlinedButton(onClick=onCancel,enabled=!busy,modifier=Modifier.fillMaxWidth()) { Text("بازگشت") }
        }
    }
}
