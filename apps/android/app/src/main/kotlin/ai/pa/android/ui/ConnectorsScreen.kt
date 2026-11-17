package ai.pa.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaDimens

/**
 * 连接应用屏。
 * 说明：server 目前没有 /api/connectors 路由（设计文档里有，还没实现），
 * 所以这里渲染对齐 web 的空态占位，不发起请求。
 */
@Composable
fun ConnectorsScreen() {
    Column(
        modifier = Modifier.fillMaxSize().padding(PaDimens.PagePadding),
        verticalArrangement = Arrangement.Top,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(PaDimens.CardRadius))
                .background(PaColors.Surface)
                .padding(24.dp),
        ) {
            Text(
                text = "连接应用",
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = PaColors.Ink,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "还没有可连接的应用。",
                fontSize = 13.sp,
                color = PaColors.Muted,
            )
        }
    }
}
