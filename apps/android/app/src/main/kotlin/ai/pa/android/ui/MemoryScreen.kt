package ai.pa.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.data.MemorySearchHit
import ai.pa.android.data.MemoryTargetSummary
import ai.pa.android.data.PaClient
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaDimens
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.foundation.layout.widthIn
import androidx.compose.ui.text.style.TextOverflow

/**
 * 记忆屏。
 * server 目前只实现 listTargets + search（无编辑路由），所以：
 *  - 常态：显示「我对你的了解」卡片列表（对齐 Today 的 memory_about_user_title）
 *  - 搜索态：输入关键词后列表切到结果区（标题 + 命中条目），
 *    无命中显示「没有找到相关内容，换个关键词试试。」，输入框右侧换成清除按钮。
 */
@Composable
fun MemoryScreen(client: PaClient) {
    val scope = rememberCoroutineScope()
    var targets by remember { mutableStateOf<List<MemoryTargetSummary>?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<List<MemorySearchHit>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var searchedFor by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var searchJob by remember { mutableStateOf<Job?>(null) }
    var searchGeneration by remember { mutableStateOf(0) }
    val focusManager = LocalFocusManager.current

    LaunchedEffect(client) {
        scope.launch {
            try {
                targets = client.fetchMemoryTargets()
            } catch (e: Exception) {
                error = "记忆加载失败"
            }
        }
    }

    fun clearSearch() {
        searchGeneration++
        searchJob?.cancel()
        searchQuery = ""
        hits = null
        searchedFor = ""
        searching = false
        error = null
        focusManager.clearFocus()
    }

    fun doSearch() {
        val q = searchQuery.trim()
        if (q.isEmpty()) {
            clearSearch()
            return
        }
        searchJob?.cancel()
        val generation = ++searchGeneration
        searching = true
        error = null
        hits = null
        searchedFor = q
        focusManager.clearFocus()
        searchJob = scope.launch {
            try {
                val result = client.searchMemory(q)
                if (generation == searchGeneration) hits = result
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (generation == searchGeneration) error = "检索失败，请重试"
            } finally {
                if (generation == searchGeneration) searching = false
            }
        }
    }

    // 错误仍停留在本次检索中，避免悄悄回到普通列表。
    val inSearch = searchedFor.isNotEmpty()

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(
            horizontal = PaDimens.PagePadding,
            vertical = 12.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(PaDimens.CardRadius))
                    .background(PaColors.Surface)
                    .padding(PaDimens.CardPadding),
            ) {
                if (inSearch) {
                    // 搜索态标题：结果数 + 清除入口，对齐 Today 的「清除搜索」
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = if (searching) "正在搜索…" else "搜索结果",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = PaColors.Ink,
                        )
                        if (searchedFor.isNotEmpty()) {
                            Spacer(modifier = Modifier.height(0.dp))
                            Text(
                                text = " · $searchedFor",
                                modifier = Modifier.widthIn(max = 120.dp),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                fontSize = 13.sp,
                                color = PaColors.Muted,
                            )
                        }
                        Spacer(modifier = Modifier.weight(1f))
                        Text(
                            text = "清除",
                            modifier = Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(PaColors.Press)
                                .clickable { clearSearch() }
                                .padding(horizontal = 12.dp, vertical = 5.dp),
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = PaColors.Ink,
                        )
                    }
                    if (error != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(error!!, fontSize = 12.sp, color = PaColors.Danger)
                    }
                    if (!searching && hits != null) {
                        Spacer(modifier = Modifier.height(6.dp))
                        Text(
                            text = "共 ${hits!!.size} 条命中",
                            fontSize = 12.sp,
                            color = PaColors.Muted,
                        )
                    }
                } else {
                    // 常态：我对你的了解
                    Text(
                        text = "我对你的了解",
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = PaColors.Ink,
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    when {
                        error != null && targets == null -> Text(error!!, fontSize = 13.sp, color = PaColors.Danger)
                        targets == null -> Text("正在加载…", fontSize = 13.sp, color = PaColors.Muted)
                        targets!!.isEmpty() -> Text(
                            "这里还没有内容。继续聊天，它会慢慢丰富起来。",
                            fontSize = 13.sp,
                            lineHeight = 20.sp,
                            color = PaColors.Muted,
                        )
                        else -> targets!!.forEach { t ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(16.dp))
                                    .clickable { }
                                    .padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(
                                    text = t.displayTitle,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = PaColors.Ink,
                                )
                            }
                        }
                    }
                }
            }
        }

        // 检索区
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(PaDimens.CardRadius))
                    .background(PaColors.Surface)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                TextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    modifier = Modifier.weight(1f),
                    placeholder = { Text("搜索记忆", color = PaColors.Faint) },
                    textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp, color = PaColors.Ink),
                    colors = TextFieldDefaults.colors(
                        focusedContainerColor = Color.Transparent,
                        unfocusedContainerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                    keyboardActions = KeyboardActions(onSearch = { doSearch() }),
                    singleLine = true,
                )
                if (searchQuery.isNotEmpty()) {
                    IconButton(onClick = { clearSearch() }) {
                        Icon(Icons.Filled.Close, contentDescription = "清除搜索", tint = PaColors.Muted)
                    }
                }
                IconButton(onClick = { doSearch() }, enabled = searchQuery.isNotBlank() && !searching) {
                    Icon(
                        imageVector = Icons.Filled.Search,
                        contentDescription = "搜索",
                        tint = if (searchQuery.isBlank() || searching) PaColors.Faint else PaColors.Ink,
                    )
                }
            }
        }

        when {
            // 搜索中
            searching -> item {
                Text(
                    text = "正在搜索…",
                    modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    fontSize = 13.sp,
                    color = PaColors.Muted,
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
            }
            // 命中为空：对齐 Today 的「没有找到相关内容，换个关键词试试。」
            hits != null && hits!!.isEmpty() -> item {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(PaDimens.CardRadius))
                        .background(PaColors.Surface)
                        .padding(PaDimens.CardPadding),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = "没有找到相关内容",
                        fontSize = 14.sp,
                        fontWeight = FontWeight.Medium,
                        color = PaColors.Ink,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        text = "换个关键词试试。",
                        fontSize = 13.sp,
                        color = PaColors.Muted,
                    )
                }
            }
            // 命中列表
            hits != null -> items(hits!!, key = { it.hashCode() }) { hit ->
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(PaDimens.CardRadius))
                        .background(PaColors.Surface)
                        .padding(PaDimens.CardPadding),
                ) {
                    Text(
                        text = hit.target.path?.trimEnd('/')?.substringAfterLast('/')
                            ?: "关于你",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = PaColors.Muted,
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = hit.snippet,
                        fontSize = 14.sp,
                        lineHeight = 20.sp,
                        color = PaColors.Ink,
                    )
                }
            }
        }
    }
}
