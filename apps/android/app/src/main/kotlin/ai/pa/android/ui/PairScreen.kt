package ai.pa.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.data.PaApiException
import ai.pa.android.data.PaAuthException
import ai.pa.android.data.PaClient
import ai.pa.android.data.TokenStore
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaDimens
import ai.pa.android.ui.theme.PaText
import kotlinx.coroutines.launch

/**
 * 配对屏：输入电脑上 `pa serve` 打印的 6 位码。
 *
 * 视觉对齐 Today 登录页（实机采样 shots/today-ref/02-next.png）：
 * 参考淡蓝背景、大字号标题、白色胶囊输入框；配对业务与主按钮使用 PA 的适配布局。
 */
@Composable
fun PairScreen(
    client: PaClient,
    tokenStore: TokenStore,
    onPaired: () -> Unit,
) {
    var code by remember { mutableStateOf("") }
    var serverAddress by remember { mutableStateOf(tokenStore.serverBaseUrl) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    Box(
        modifier = Modifier
            .fillMaxSize(),
        contentAlignment = Alignment.Center,
    ) {
        Column(
            modifier = Modifier
                .widthIn(max = 420.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "连接你的电脑",
                    fontSize = 13.sp,
                    color = PaColors.Muted,
                )
                Text(
                    text = "输入配对码",
                    fontSize = PaText.AuthTitle,
                    fontWeight = FontWeight.Medium,
                    color = PaColors.Ink,
                )
                Text(
                    text = "手机和电脑连接同一 Wi-Fi，填写电脑地址和 6 位配对码。电脑服务需要保持运行。", 
                    fontSize = 14.sp,
                    lineHeight = 21.sp,
                    color = PaColors.Muted,
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("电脑服务地址", fontSize = 13.sp, color = PaColors.Muted)
                TextField(
                    value = serverAddress,
                    onValueChange = { serverAddress = it; error = null },
                    enabled = !busy,
                    modifier = Modifier.fillMaxWidth(),
                    placeholder = { Text("http://192.168.1.100:8787", fontSize = 13.sp) },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    singleLine = true,
                    shape = RoundedCornerShape(PaDimens.PillRadius),
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 13.sp, color = PaColors.Ink),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.White,
                        unfocusedContainerColor = Color.White,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
                Text("真机填写电脑的局域网 IP；10.0.2.2 仅用于安卓模拟器。", fontSize = 11.sp, color = PaColors.Muted)
            }

            // 白底胶囊配对码输入框
            TextField(
                value = code,
                onValueChange = { input ->
                    code = input.filter { it.isDigit() }.take(6)
                    error = null
                },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("000000", color = PaColors.Faint) },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                singleLine = true,
                shape = RoundedCornerShape(PaDimens.PillRadius),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = Color.White,
                    unfocusedContainerColor = Color.White,
                    focusedIndicatorColor = Color.Transparent,
                    unfocusedIndicatorColor = Color.Transparent,
                ),
                textStyle = androidx.compose.ui.text.TextStyle(
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    letterSpacing = 10.sp,
                    color = PaColors.Ink,
                ),
            )

            if (error != null) {
                Text(
                    text = error!!,
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(PaColors.DangerSoft, RoundedCornerShape(PaDimens.ControlRadius))
                        .padding(14.dp),
                    fontSize = 13.sp,
                    color = PaColors.Danger,
                )
            }

            Button(
                onClick = {
                    if (busy || code.length != 6) return@Button
                    val address = serverAddress.trim().trimEnd('/')
                    val parsed = address.toHttpUrlOrNull()
                    if (parsed == null || parsed.username.isNotEmpty() || parsed.password.isNotEmpty() ||
                        parsed.encodedPath != "/" || parsed.query != null || parsed.fragment != null) {
                        error = "请填写完整服务地址，例如 http://192.168.1.100:8787"
                        return@Button
                    }
                    tokenStore.serverBaseUrl = address
                    busy = true
                    error = null
                    scope.launch {
                        try {
                            val (token, expiresAt) = client.pair(code)
                            tokenStore.save(token, expiresAt)
                            onPaired()
                        } catch (e: PaAuthException) {
                            error = "配对码无效或已过期"
                        } catch (e: PaApiException) {
                            error = e.message
                        } catch (e: Exception) {
                            error = "无法连接，请确认电脑上的服务正在运行"
                        } finally {
                            busy = false
                        }
                    }
                },
                enabled = !busy && code.length == 6 && serverAddress.isNotBlank(),
                modifier = Modifier.fillMaxWidth().height(56.dp),
                shape = RoundedCornerShape(PaDimens.PillRadius),
                colors = ButtonDefaults.buttonColors(
                    containerColor = PaColors.BtnPrimary,
                    contentColor = PaColors.BtnPrimaryInk,
                    disabledContainerColor = PaColors.BtnPrimary.copy(alpha = 0.35f),
                    disabledContentColor = PaColors.BtnPrimaryInk.copy(alpha = 0.6f),
                ),
                elevation = ButtonDefaults.buttonElevation(0.dp),
            ) {
                Text(
                    text = if (busy) "连接中…" else "连接",
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            Text(
                text = "配对码 5 分钟内有效。连接后这台设备会记住授权，下次打开不用重新输入。",
                fontSize = 12.sp,
                lineHeight = 18.sp,
                color = PaColors.Faint,
            )
        }
    }
}
