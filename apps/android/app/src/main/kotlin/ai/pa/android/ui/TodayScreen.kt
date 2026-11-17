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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ai.pa.android.data.BriefBatch
import ai.pa.android.data.Card
import ai.pa.android.data.PaApiException
import ai.pa.android.data.PaAuthException
import ai.pa.android.data.PaClient
import ai.pa.android.ui.theme.PaColors
import ai.pa.android.ui.theme.PaDimens
import kotlinx.coroutines.launch
import androidx.compose.runtime.rememberCoroutineScope

/**
 * 今日卡片流。
 * 对齐 web TodayView：批次首条即今日；卡片按 kind 分样式；
 * 加载/错误/空态都走「白卡 + 居中文字」。
 */
@Composable
fun TodayScreen(client: PaClient) {
    var batches by remember { mutableStateOf<List<BriefBatch>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var retryKey by remember { mutableStateOf(0) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(client, retryKey) {
        scope.launch {
            try {
                batches = client.fetchTodayBatches()
                error = null
            } catch (e: PaAuthException) {
                error = e.message
            } catch (e: PaApiException) {
                error = e.message
            } catch (e: Exception) {
                android.util.Log.e("PaToday", "fetchTodayBatches 失败", e)
                error = "无法连接，请确认电脑上的服务正在运行"
            }
        }
    }

    // 批次按 created_at 降序，同一天同一槽位的卡片 id 是幂等的（如 2026-11-16-plan-steps）
    // —— 每个历史批次都带同一张卡，直接 flatMap 会把它重复铺满列表。
    // 这里按 card.id 去重并保留首次出现（即最新批次里的版本）；跨天的卡 id 不同，都会保留。
    val allCards = remember(batches) {
        val seen = HashSet<String>()
        val out = ArrayList<Card>()
        batches?.forEach { batch ->
            for (card in batch.cards) {
                if (seen.add(card.id)) out.add(card)
            }
        }
        out
    }

    when {
        batches == null && error == null -> LoadingCard("正在加载…")
        error != null -> ErrorCard(error ?: "加载失败") { retryKey++ }
        allCards.isEmpty() -> LoadingCard("暂无可用简报。")
        else -> LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(
                horizontal = PaDimens.PagePadding,
                vertical = 12.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(PaDimens.CardGap),
        ) {
            // server 的 plan-steps 卡 id 可能重复，不传 key 让 Compose 按 index 处理，避免崩溃
            itemsIndexed(allCards) { _, card ->
                CardItem(card)
            }
        }
    }
}

@Composable
private fun LoadingCard(text: String) {
    Box(
        modifier = Modifier.fillMaxSize().padding(PaDimens.PagePadding),
        contentAlignment = Alignment.Center,
    ) {
        Text(text = text, fontSize = 13.sp, color = PaColors.Muted)
    }
}

@Composable
private fun ErrorCard(message: String, onRetry: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(PaDimens.PagePadding)
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(vertical = 24.dp, horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(text = "加载失败，点击重试", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
        Spacer(modifier = Modifier.height(4.dp))
        Text(text = message, fontSize = 13.sp, color = PaColors.Muted)
        Spacer(modifier = Modifier.height(12.dp))
        Text(
            text = "重试",
            modifier = Modifier
                .clip(RoundedCornerShape(16.dp))
                .background(PaColors.Press)
                .clickable(onClick = onRetry)
                .padding(horizontal = 16.dp, vertical = 6.dp),
            fontSize = 13.sp,
            fontWeight = FontWeight.Medium,
            color = PaColors.Ink,
        )
    }
}

/** 单张卡片：按 kind 分发。对齐 web CardItem。 */
@Composable
private fun CardItem(card: Card) {
    when (card.kind) {
        "widget" -> WidgetCard(card)
        "client_card" -> ClientCard(card)
        "navigation_card" -> NavigationCard(card)
        "today_page_card" -> TodayPageCard(card)
        else -> UnknownCard(card)
    }
}

/**
 * today_page_card：今日卡片主类型，按 widgetId 渲染内容。
 * 对齐 web TodayPageCard：plan.steps / chat.recent / memory.overview / memory.recall，
 * 未知 widgetId 时回退到「标题 + 未知 widget」提示，不崩。
 */
@Composable
private fun TodayPageCard(card: Card) {
    val widgetId = card.widgetId ?: ""
    when (widgetId) {
        "plan.steps" -> TodayPageCardWithSteps(card)
        "chat.recent" -> TodayPageCardWithItems(card)
        "memory.recall" -> TodayPageCardWithRecall(card)
        "memory.overview" -> TodayPageCardWithCaption(card)
        else -> UnknownWidgetCard(card, widgetId)
    }
}

/** plan.steps：标题 + 有序步骤列表。 */
@Composable
private fun TodayPageCardWithSteps(card: Card) {
    val rawSteps = card.data["steps"]
    val steps = if (rawSteps is kotlinx.serialization.json.JsonArray) {
        rawSteps.mapNotNull { el ->
            runCatching {
                val obj = el as kotlinx.serialization.json.JsonObject
                val title = obj["title"]?.toString()?.removeSurrounding("\"") ?: return@runCatching null
                val seq = obj["seq"]?.toString()?.toIntOrNull() ?: 0
                seq to title
            }.getOrNull()
        }.sortedBy { it.first }
    } else emptyList()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(horizontal = PaDimens.CardPadding, vertical = 12.dp),
    ) {
        Text(
            text = card.title,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = PaColors.Ink,
        )
        if (steps.isEmpty()) {
            Text("暂无计划步骤", modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp), fontSize = 13.sp, color = PaColors.Muted)
        } else {
            steps.forEachIndexed { index, (seq, title) ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(20.dp)
                            .clip(CircleShape)
                            .background(PaColors.Press),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(text = "${seq + 1}", fontSize = 11.sp, fontWeight = FontWeight.Bold, color = PaColors.Ink)
                    }
                    Spacer(modifier = Modifier.width(10.dp))
                    Text(text = title, fontSize = 14.sp, color = PaColors.Ink)
                }
                if (index != steps.lastIndex) {
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(PaColors.Hairline))
                }
            }
        }
    }
}

/** chat.recent：标题 + 消息列表。 */
@Composable
private fun TodayPageCardWithItems(card: Card) {
    val rawItems = card.data["items"]
    val items = if (rawItems is kotlinx.serialization.json.JsonArray) {
        rawItems.mapNotNull { el ->
            if (el is kotlinx.serialization.json.JsonPrimitive) el.content
            else el.toString().trim('"')
        }
    } else emptyList()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(horizontal = PaDimens.CardPadding, vertical = 12.dp),
    ) {
        Text(
            text = card.title,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = PaColors.Ink,
        )
        if (items.isEmpty()) {
            Text("暂无内容", modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp), fontSize = 13.sp, color = PaColors.Muted)
        } else {
            items.forEachIndexed { index, item ->
                Text(
                    text = item,
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp),
                    fontSize = 14.sp,
                    color = PaColors.Ink,
                )
                if (index != items.lastIndex) {
                    Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(PaColors.Hairline))
                }
            }
        }
    }
}

/** memory.recall：记忆条目（name + snippet）。 */
@Composable
private fun TodayPageCardWithRecall(card: Card) {
    val rawItems = card.data["items"]
    val items = if (rawItems is kotlinx.serialization.json.JsonArray) {
        rawItems.mapNotNull { el ->
            runCatching {
                val obj = el as kotlinx.serialization.json.JsonObject
                val name = obj["name"]?.toString()?.trim('"') ?: "记忆"
                val snippet = obj["snippet"]?.toString()?.trim('"') ?: ""
                name to snippet
            }.getOrNull()
        }
    } else emptyList()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(horizontal = PaDimens.CardPadding, vertical = 12.dp),
    ) {
        Text(
            text = card.title,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = PaColors.Ink,
        )
        if (items.isEmpty()) {
            Text("暂无记忆", modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp), fontSize = 13.sp, color = PaColors.Muted)
        } else {
            items.forEach { (name, snippet) ->
                Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)) {
                    Text(text = name, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = PaColors.Muted)
                    Text(text = snippet, fontSize = 14.sp, color = PaColors.Ink)
                }
            }
        }
    }
}

/** memory.overview：标题 + caption 说明。 */
@Composable
private fun TodayPageCardWithCaption(card: Card) {
    val caption = card.data["caption"]?.toString()?.trim('"') ?: ""
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(PaDimens.CardPadding),
    ) {
        Text(text = card.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
        if (caption.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = caption, fontSize = 14.sp, color = PaColors.Muted)
        }
    }
}

/** 未知 widgetId 兜底。 */
@Composable
private fun UnknownWidgetCard(card: Card, widgetId: String) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(PaDimens.CardPadding),
    ) {
        Text(text = card.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
        Spacer(modifier = Modifier.height(4.dp))
        Text(text = "未知 widget：$widgetId", fontSize = 13.sp, color = PaColors.Muted)
    }
}

/** widget 大卡：标题小字 + 主数值大字 + 说明。对齐 web WidgetCard。 */
@Composable
private fun WidgetCard(card: Card) {
    val summary = card.data["summary"]?.toString() ?: ""
    val detail = card.data["detail"]?.toString() ?: ""
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(PaDimens.CardPadding),
    ) {
        Text(text = card.title, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = PaColors.Muted)
        Spacer(modifier = Modifier.height(8.dp))
        Text(text = summary, fontSize = 28.sp, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
        if (detail.isNotEmpty()) {
            Spacer(modifier = Modifier.height(4.dp))
            Text(text = detail, fontSize = 14.sp, color = PaColors.Muted)
        }
    }
}

/** client_card 列表卡。对齐 web ClientCard。 */
@Composable
private fun ClientCard(card: Card) {
    val rawItems = card.data["items"]
    val items = if (rawItems is kotlinx.serialization.json.JsonArray) {
        rawItems.mapNotNull { el ->
            runCatching {
                val obj = el as kotlinx.serialization.json.JsonObject
                val id = obj["id"]?.toString() ?: return@runCatching null
                val text = obj["text"]?.toString() ?: return@runCatching null
                val done = obj["done"]?.toString()?.toBooleanStrictOrNull() ?: false
                ClientListItem(id, text, done)
            }.getOrNull()
        }
    } else emptyList()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(horizontal = PaDimens.CardPadding, vertical = 12.dp),
    ) {
        Text(
            text = card.title,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = PaColors.Ink,
        )
        if (items.isEmpty()) {
            Text(
                text = "暂无最近任务",
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                fontSize = 13.sp,
                color = PaColors.Muted,
            )
        } else {
            items.forEachIndexed { index, item ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier = Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(if (item.done) PaColors.Ok else PaColors.Hairline),
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Text(
                        text = item.text,
                        fontSize = 14.sp,
                        color = if (item.done) PaColors.Faint else PaColors.Ink,
                        textDecoration = if (item.done) androidx.compose.ui.text.style.TextDecoration.LineThrough else null,
                    )
                }
                if (index != items.lastIndex) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(1.dp)
                            .background(PaColors.Hairline),
                    )
                }
            }
        }
    }
}

private data class ClientListItem(val id: String, val text: String, val done: Boolean)

/** navigation_card 导航卡。对齐 web NavigationCard：2 列网格、press 底。 */
@Composable
private fun NavigationCard(card: Card) {
    val rawLinks = card.data["links"]
    val links = if (rawLinks is kotlinx.serialization.json.JsonArray) {
        rawLinks.mapNotNull { el ->
            runCatching {
                val obj = el as kotlinx.serialization.json.JsonObject
                val id = obj["id"]?.toString() ?: return@runCatching null
                val label = obj["label"]?.toString() ?: return@runCatching null
                val href = obj["href"]?.toString() ?: return@runCatching null
                NavLink(id, label, href)
            }.getOrNull()
        }
    } else emptyList()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(horizontal = PaDimens.CardPadding, vertical = 12.dp),
    ) {
        Text(
            text = card.title,
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            color = PaColors.Ink,
        )
        if (links.isEmpty()) {
            Text(
                text = "暂无链接",
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 8.dp),
                fontSize = 13.sp,
                color = PaColors.Muted,
            )
        } else {
            // 2 列网格：web 用 grid-cols-2
            val chunks = links.chunked(2)
            chunks.forEach { row ->
                Row(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    row.forEach { link ->
                        Text(
                            text = link.label,
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(16.dp))
                                .background(PaColors.Press)
                                .padding(horizontal = 12.dp, vertical = 12.dp),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = PaColors.Ink,
                        )
                    }
                    if (row.size == 1) Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

private data class NavLink(val id: String, val label: String, val href: String)

/** 未知卡片类型兜底。对齐 web 默认分支。 */
@Composable
private fun UnknownCard(card: Card) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(PaDimens.CardRadius))
            .background(PaColors.Surface)
            .padding(PaDimens.CardPadding),
    ) {
        Text(text = card.title, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = PaColors.Ink)
        Spacer(modifier = Modifier.height(4.dp))
        Text(text = "未知卡片类型：${card.kind}", fontSize = 13.sp, color = PaColors.Muted)
    }
}
