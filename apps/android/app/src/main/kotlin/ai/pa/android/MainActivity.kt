package ai.pa.android

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.SystemBarStyle
import androidx.compose.animation.Crossfade
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.Modifier
import ai.pa.android.ui.theme.PaColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import ai.pa.android.data.PaClient
import ai.pa.android.data.TokenStore
import ai.pa.android.ui.MainScaffold
import ai.pa.android.ui.PairScreen

class MainActivity : ComponentActivity() {

    private lateinit var tokenStore: TokenStore
    private lateinit var client: PaClient

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.light(android.graphics.Color.TRANSPARENT, android.graphics.Color.TRANSPARENT),
        )
        window.isNavigationBarContrastEnforced = false
        setContent {
            if(ai.pa.android.local.restoreAcceptanceEnabled(this)) ai.pa.android.local.RestoreStartup()
            else ai.pa.android.local.LocalApp()
        }
    }
}

@Composable
fun PaApp(tokenStore: TokenStore, client: PaClient) {
    // 配对态：有 token 直接进主界面；没有则停在配对屏
    var paired by remember { mutableStateOf(tokenStore.hasToken()) }

    MaterialTheme(
        colorScheme = lightColorScheme(
            primary = PaColors.BtnPrimary,
            onPrimary = PaColors.BtnPrimaryInk,
            surface = PaColors.Surface,
            onSurface = PaColors.Ink,
            onSurfaceVariant = PaColors.Muted,
            secondary = PaColors.Accent,
            error = PaColors.Danger,
        ),
    ) {
        Crossfade(targetState = paired, label = "pair-gate") { isPaired ->
            // 背景延伸到系统栏；安全区和键盘避让只在根节点消费一次。
            Box(
                modifier = Modifier.fillMaxSize()
                    .background(if (isPaired) PaColors.PageGradient else PaColors.AuthGradient)
                    .systemBarsPadding()
                    .imePadding(),
            ) {
                if (isPaired) {
                    MainScaffold(client)
                } else {
                    PairScreen(
                        client = client,
                        tokenStore = tokenStore,
                        onPaired = { paired = true },
                    )
                }
            }
        }
    }
}

/** 配对门：有 token 直接进主界面；没有则停在配对屏。 */
