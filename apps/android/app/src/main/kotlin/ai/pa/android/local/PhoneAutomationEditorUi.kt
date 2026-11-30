package ai.pa.android.local

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

@Composable
internal fun PhoneAutomationEditorDialog(
    initialSource: PhoneAgentPreset?,
    copyAsNew: Boolean,
    onDismiss: () -> Unit,
    onSave: (PhoneAgentPreset) -> Unit,
) {
    val context = LocalContext.current
    val uiScope = rememberCoroutineScope()

    val isNewOrCopy = initialSource == null || copyAsNew || initialSource.builtIn
    val editingId = if (isNewOrCopy) "" else initialSource.id
    var draftName by remember(initialSource, copyAsNew) {
        mutableStateOf(
            when {
                initialSource == null -> ""
                copyAsNew || initialSource.builtIn -> "${initialSource.name} 副本"
                else -> initialSource.name
            },
        )
    }
    var draftDesc by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.description.orEmpty()) }
    var draftMode by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.mode ?: PhoneAgentMode.SCRIPT_AUTO) }
    var draftPrompt by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.prompt.orEmpty()) }
    var draftHandoffToAi by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.handoffToAi ?: false) }
    var draftAllowAiSelfHeal by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.allowAiSelfHeal ?: true) }
    var stepsList by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.steps.orEmpty()) }
    var variablesList by remember(initialSource, copyAsNew) { mutableStateOf(initialSource?.variables.orEmpty()) }
    var stepsJson by remember(initialSource, copyAsNew) {
        mutableStateOf(
            if (initialSource != null && initialSource.steps.isNotEmpty()) {
                PhoneAgentScriptCodec.encodeSteps(initialSource.steps, pretty = true)
            } else "",
        )
    }
    var editorTab by remember { mutableIntStateOf(0) } // 0 = Visual steps, 1 = JSON
    var expandedStepIdx by remember { mutableIntStateOf(-1) }
    var varTargetStepIdx by remember { mutableIntStateOf(-1) }
    var varNameDraft by remember { mutableStateOf("") }
    var generating by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    fun syncStepsToJson(next: List<PhoneScriptStep>) {
        stepsList = next
        stepsJson = if (next.isEmpty()) "" else PhoneAgentScriptCodec.encodeSteps(next, pretty = true)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(
                when {
                    initialSource == null -> "新建自动化脚本"
                    isNewOrCopy -> "保存 / 复制为自动化脚本"
                    else -> "编辑自动化脚本"
                },
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
            )
        },
        text = {
            Column(
                Modifier.fillMaxWidth().heightIn(max = 520.dp).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedTextField(
                    value = draftName,
                    onValueChange = { draftName = it; errorMsg = null },
                    label = { Text("脚本名称") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = draftDesc,
                    onValueChange = { draftDesc = it },
                    label = { Text("简要说明（可选）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    PhoneAgentMode.entries.forEach { mode ->
                        FilterChip(
                            selected = draftMode == mode,
                            onClick = { draftMode = mode },
                            label = { Text(mode.label, fontSize = 12.sp) },
                        )
                    }
                }
                Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 10.dp, vertical = 6.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Column(Modifier.weight(1f)) {
                                Text("混合容错（遇阻自动 AI 自愈）", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink)
                                Text(
                                    if (draftAllowAiSelfHeal) "优先 0 Token 跑脚本，页面变化时切 AI 自愈" else "纯确定 0 Token 模式：遇阻即停，绝不调云端模型",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = TodayPalette.Muted,
                                )
                            }
                            Switch(checked = draftAllowAiSelfHeal, onCheckedChange = { draftAllowAiSelfHeal = it })
                        }
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("跑完步骤后交由 AI 接管动态操作", style = MaterialTheme.typography.labelMedium, color = TodayPalette.Ink, modifier = Modifier.weight(1f))
                            Switch(checked = draftHandoffToAi, onCheckedChange = { draftHandoffToAi = it })
                        }
                    }
                }
                OutlinedTextField(
                    value = draftPrompt,
                    onValueChange = { draftPrompt = it; errorMsg = null },
                    label = { Text("指令提示词 / 读屏要求（支持 {{变量名}}）") },
                    minLines = 2,
                    maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )

                // Visual / JSON tabs + AI generalize button
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FilterChip(
                            selected = editorTab == 0,
                            onClick = {
                                if (editorTab == 1) {
                                    if (stepsJson.isBlank()) {
                                        stepsList = emptyList()
                                        editorTab = 0
                                    } else {
                                        val parsed = PhoneAgentScriptCodec.parseSteps(stepsJson)
                                        if (parsed.isSuccess) {
                                            stepsList = parsed.getOrThrow()
                                            errorMsg = null
                                            editorTab = 0
                                        } else {
                                            errorMsg = parsed.exceptionOrNull()?.message ?: "JSON 格式有误，请修正后再切回可视化视图"
                                        }
                                    }
                                }
                            },
                            label = { Text("可视化步骤 (${stepsList.size})", fontSize = 11.5.sp) },
                        )
                        FilterChip(
                            selected = editorTab == 1,
                            onClick = {
                                stepsJson = if (stepsList.isEmpty()) "" else PhoneAgentScriptCodec.encodeSteps(stepsList, pretty = true)
                                editorTab = 1
                            },
                            label = { Text("JSON 源码", fontSize = 11.5.sp) },
                        )
                    }
                    TextButton(
                        enabled = !generating,
                        onClick = {
                            if (stepsList.isEmpty() && draftPrompt.isBlank()) {
                                errorMsg = "请先填写指令提示词或添加/录制步骤，再点 AI 优化"
                                return@TextButton
                            }
                            generating = true
                            errorMsg = null
                            uiScope.launch {
                                val res = if (stepsList.isNotEmpty()) {
                                    PhoneAutomationRecorder.generalizeWithAi(context, stepsList, draftName, draftPrompt)
                                } else {
                                    PhoneAgentEngine.generateScriptDraft(context, draftPrompt, draftMode)
                                }
                                generating = false
                                res.onSuccess { gen ->
                                    if (draftName.isBlank() || draftName.startsWith("录制·")) draftName = gen.name
                                    if (draftDesc.isBlank() || draftDesc.startsWith("交互录制")) draftDesc = gen.description
                                    draftHandoffToAi = gen.handoffToAi
                                    if (gen.variables.isNotEmpty()) {
                                        val existingNames = variablesList.map { it.name }.toSet()
                                        variablesList = variablesList + gen.variables.filter { it.name !in existingNames }
                                    }
                                    syncStepsToJson(gen.steps)
                                    expandedStepIdx = -1
                                    editorTab = 0
                                }.onFailure { err ->
                                    errorMsg = err.message ?: "AI 处理失败，请检查模型配置"
                                }
                            }
                        },
                        contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                        modifier = Modifier.height(30.dp),
                    ) {
                        Text(
                            if (generating) "优化中…" else if (stepsList.isNotEmpty()) "✨ AI 泛化优化" else "✨ AI 生成步骤",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                if (editorTab == 0) {
                    // Quick Add Step Strip
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        val quickTemplates = listOf(
                            "+打开App" to PhoneScriptStep(action = "open_app", text = "微信", note = "打开应用"),
                            "+点文字" to PhoneScriptStep(action = "click_text", targetText = "确定"),
                            "+输入" to PhoneScriptStep(action = "input_text", text = "内容"),
                            "+下滑" to PhoneScriptStep(action = "swipe", direction = "down"),
                            "+等文字" to PhoneScriptStep(action = "wait_for_text", targetText = "消息", timeoutMs = 5000L),
                            "+等待" to PhoneScriptStep(action = "wait", durationMs = 1200L),
                            "+返回" to PhoneScriptStep(action = "back"),
                        )
                        quickTemplates.forEach { (label, tpl) ->
                            OutlinedButton(
                                onClick = {
                                    if (stepsList.size >= PhoneAgentScriptCodec.MAX_SCRIPT_STEPS) {
                                        errorMsg = "最多支持 ${PhoneAgentScriptCodec.MAX_SCRIPT_STEPS} 步"
                                    } else {
                                        syncStepsToJson(stepsList + tpl)
                                        expandedStepIdx = stepsList.lastIndex
                                    }
                                },
                                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
                                modifier = Modifier.height(28.dp),
                            ) { Text(label, fontSize = 11.sp) }
                        }
                    }

                    if (stepsList.isEmpty()) {
                        Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                            Text(
                                "暂无固定步骤（保存后将由 AI 根据提示词动态规划）；可点上方「+」手工添加，或点「✨ AI 生成步骤」。",
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.Muted,
                                modifier = Modifier.padding(10.dp),
                            )
                        }
                    } else {
                        stepsList.forEachIndexed { idx, step ->
                            val canon = PhoneAgentSafety.canonicalAction(step.action)
                            val canParameterize = canon in setOf("open_app", "click_text", "input_text", "wait_for_text")
                            Surface(
                                color = TodayPalette.CardSoft,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, TodayPalette.BorderSoft),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            "${idx + 1}. ${step.humanSummary()}",
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = TodayPalette.Ink,
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f),
                                        )
                                    }
                                    Row(
                                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        if (idx > 0) {
                                            TextButton(
                                                onClick = {
                                                    val next = stepsList.toMutableList()
                                                    val tmp = next[idx - 1]
                                                    next[idx - 1] = next[idx]
                                                    next[idx] = tmp
                                                    syncStepsToJson(next)
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(24.dp),
                                            ) { Text("↑", fontSize = 11.sp) }
                                        }
                                        if (idx < stepsList.lastIndex) {
                                            TextButton(
                                                onClick = {
                                                    val next = stepsList.toMutableList()
                                                    val tmp = next[idx + 1]
                                                    next[idx + 1] = next[idx]
                                                    next[idx] = tmp
                                                    syncStepsToJson(next)
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(24.dp),
                                            ) { Text("↓", fontSize = 11.sp) }
                                        }
                                        if (canParameterize) {
                                            TextButton(
                                                onClick = {
                                                    varTargetStepIdx = idx
                                                    varNameDraft = when (canon) {
                                                        "input_text" -> "内容"
                                                        "open_app" -> "应用名"
                                                        else -> "目标文本"
                                                    }
                                                },
                                                contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                                modifier = Modifier.height(24.dp),
                                            ) { Text("设为变量", fontSize = 11.sp) }
                                        }
                                        FilterChip(
                                            selected = step.needsConfirm,
                                            onClick = {
                                                val next = stepsList.toMutableList()
                                                next[idx] = step.copy(needsConfirm = !step.needsConfirm)
                                                syncStepsToJson(next)
                                            },
                                            label = { Text("需确认", fontSize = 10.5.sp) },
                                            modifier = Modifier.height(24.dp),
                                        )
                                        TextButton(
                                            onClick = { expandedStepIdx = if (expandedStepIdx == idx) -1 else idx },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(24.dp),
                                        ) { Text(if (expandedStepIdx == idx) "收起" else "编辑", fontSize = 11.sp) }
                                        TextButton(
                                            onClick = {
                                                val next = stepsList.toMutableList()
                                                next.removeAt(idx)
                                                syncStepsToJson(next)
                                                if (expandedStepIdx == idx) expandedStepIdx = -1
                                            },
                                            contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                                            modifier = Modifier.height(24.dp),
                                        ) { Text("删除", color = TodayPalette.Danger.text, fontSize = 11.sp) }
                                    }

                                    if (expandedStepIdx == idx) {
                                        StepInlineEditor(
                                            step = step,
                                            onChange = { updated ->
                                                val next = stepsList.toMutableList()
                                                next[idx] = updated
                                                syncStepsToJson(next)
                                            },
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Variables Management Section
                    val mergedVars = remember(stepsList, draftPrompt, variablesList) {
                        val pseudo = PhoneAgentPreset(
                            id = "tmp",
                            name = "tmp",
                            description = "",
                            category = "",
                            mode = draftMode,
                            prompt = draftPrompt,
                            steps = stepsList,
                            variables = variablesList,
                        )
                        PhoneScriptTemplateEngine.extractUserVariables(pseudo)
                    }
                    Surface(color = TodayPalette.CardSoft, shape = RoundedCornerShape(10.dp), modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                "模板变量（{{变量名}}）· 内置支持 {{今天日期}} {{当前时间}} {{剪贴板}}",
                                style = MaterialTheme.typography.labelSmall,
                                color = TodayPalette.InkSecondary,
                            )
                            if (mergedVars.isEmpty()) {
                                Text("点击某步的「设为变量」即可提取参数，每次运行可灵活输入不同内容。", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                            } else {
                                mergedVars.forEach { v ->
                                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        Text("{{${v.name}}}", style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.SemiBold, color = TodayPalette.Primary)
                                        OutlinedTextField(
                                            value = v.defaultValue,
                                            onValueChange = { nextDef ->
                                                val mutable = variablesList.toMutableList()
                                                val pos = mutable.indexOfFirst { it.name == v.name }
                                                val updatedVar = v.copy(defaultValue = nextDef)
                                                if (pos >= 0) mutable[pos] = updatedVar else mutable += updatedVar
                                                variablesList = mutable
                                            },
                                            label = { Text("默认值") },
                                            singleLine = true,
                                            modifier = Modifier.weight(1f),
                                        )
                                        TextButton(
                                            onClick = { variablesList = variablesList.filterNot { it.name == v.name } },
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 0.dp),
                                        ) { Text("移除", fontSize = 11.sp, color = TodayPalette.Danger.text) }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    OutlinedTextField(
                        value = stepsJson,
                        onValueChange = { stepsJson = it; errorMsg = null },
                        label = { Text("脚本步骤 JSON（留空则由 AI 动态规划）") },
                        textStyle = LocalTextStyle.current.copy(fontFamily = FontFamily.Monospace, fontSize = 11.5.sp),
                        minLines = 6,
                        maxLines = 12,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                errorMsg?.let { err ->
                    Text(err, color = TodayPalette.Danger.text, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val name = draftName.trim()
                    if (name.isBlank()) {
                        errorMsg = "请填写脚本名称"
                        return@TextButton
                    }
                    val finalSteps = if (editorTab == 1) {
                        if (stepsJson.isBlank()) emptyList()
                        else {
                            val res = PhoneAgentScriptCodec.parseSteps(stepsJson)
                            if (res.isFailure) {
                                errorMsg = res.exceptionOrNull()?.message ?: "脚本 JSON 格式不合法"
                                return@TextButton
                            }
                            res.getOrThrow()
                        }
                    } else stepsList

                    if (draftPrompt.isBlank() && finalSteps.isEmpty()) {
                        errorMsg = "请至少填写指令提示词或添加操作步骤"
                        return@TextButton
                    }
                    val draftPreset = PhoneAgentPreset(
                        id = editingId,
                        name = name,
                        description = draftDesc.trim(),
                        category = "自定义",
                        mode = draftMode,
                        prompt = draftPrompt.trim(),
                        steps = finalSteps,
                        builtIn = false,
                        handoffToAi = draftHandoffToAi,
                        variables = variablesList,
                        allowAiSelfHeal = draftAllowAiSelfHeal,
                    )
                    val mergedVars = PhoneScriptTemplateEngine.extractUserVariables(draftPreset)
                    onSave(draftPreset.copy(variables = mergedVars))
                },
            ) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )

    if (varTargetStepIdx in stepsList.indices) {
        val targetStep = stepsList[varTargetStepIdx]
        val canon = PhoneAgentSafety.canonicalAction(targetStep.action)
        val originalVal = when (canon) {
            "open_app", "input_text" -> targetStep.text
            else -> targetStep.targetText.ifBlank { targetStep.text }
        }
        AlertDialog(
            onDismissRequest = { varTargetStepIdx = -1 },
            title = { Text("将本步内容设为变量", fontSize = 16.sp, fontWeight = FontWeight.SemiBold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text("原值「$originalVal」将作为默认值，替换为 {{变量名}}。", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Muted)
                    OutlinedTextField(
                        value = varNameDraft,
                        onValueChange = { varNameDraft = it },
                        label = { Text("变量名（如：联系人、关键词、内容）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val vn = varNameDraft.trim().take(24)
                        if (vn.isNotBlank() && vn !in PhoneScriptTemplateEngine.BUILTIN_NAMES) {
                            val token = "{{$vn}}"
                            val updatedStep = when (canon) {
                                "open_app", "input_text" -> targetStep.copy(text = token)
                                else -> targetStep.copy(targetText = token)
                            }
                            val nextSteps = stepsList.toMutableList()
                            nextSteps[varTargetStepIdx] = updatedStep
                            syncStepsToJson(nextSteps)

                            val nextVars = variablesList.toMutableList()
                            val vIdx = nextVars.indexOfFirst { it.name == vn }
                            val newVar = PhoneScriptVariable(name = vn, label = vn, defaultValue = originalVal.take(120))
                            if (vIdx >= 0) nextVars[vIdx] = newVar else nextVars += newVar
                            variablesList = nextVars
                        }
                        varTargetStepIdx = -1
                    },
                ) { Text("确定") }
            },
            dismissButton = { TextButton(onClick = { varTargetStepIdx = -1 }) { Text("取消") } },
        )
    }
}

@Composable
private fun StepInlineEditor(
    step: PhoneScriptStep,
    onChange: (PhoneScriptStep) -> Unit,
) {
    val canon = PhoneAgentSafety.canonicalAction(step.action)
    Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val editableActions = listOf(
            "open_app" to "打开App",
            "click_text" to "点文字",
            "click_id" to "点ID",
            "tap_xy" to "点坐标",
            "long_press" to "长按",
            "input_text" to "输入",
            "swipe" to "滑动",
            "wait_for_text" to "等文字",
            "wait" to "等待",
            "back" to "返回",
        )
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            editableActions.forEach { (act, lbl) ->
                FilterChip(
                    selected = canon == act,
                    onClick = { onChange(step.copy(action = act)) },
                    label = { Text(lbl, fontSize = 10.5.sp) },
                )
            }
        }
        when (canon) {
            "open_app", "input_text", "open_uri" -> {
                OutlinedTextField(
                    value = step.text,
                    onValueChange = { onChange(step.copy(text = it)) },
                    label = { Text(if (canon == "input_text") "输入文本" else if (canon == "open_app") "应用名" else "链接 URI") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "click_text", "wait_for_text", "long_press" -> {
                OutlinedTextField(
                    value = step.targetText.ifBlank { step.text },
                    onValueChange = { onChange(step.copy(targetText = it)) },
                    label = { Text("目标文字") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "click_id" -> {
                OutlinedTextField(
                    value = step.viewId,
                    onValueChange = { onChange(step.copy(viewId = it)) },
                    label = { Text("控件 view_id") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "tap_xy" -> {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = if (step.x >= 0) step.x.toString() else "",
                        onValueChange = { v -> onChange(step.copy(x = v.toIntOrNull()?.coerceIn(0, 1000) ?: -1)) },
                        label = { Text("X (0..1000)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = if (step.y >= 0) step.y.toString() else "",
                        onValueChange = { v -> onChange(step.copy(y = v.toIntOrNull()?.coerceIn(0, 1000) ?: -1)) },
                        label = { Text("Y (0..1000)") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                }
            }
            "swipe" -> {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("down" to "向下", "up" to "向上", "left" to "向左", "right" to "向右").forEach { (dir, lbl) ->
                        FilterChip(
                            selected = step.direction.ifBlank { "down" } == dir,
                            onClick = { onChange(step.copy(direction = dir)) },
                            label = { Text(lbl, fontSize = 11.sp) },
                        )
                    }
                }
            }
            "wait" -> {
                OutlinedTextField(
                    value = (step.durationMs.takeIf { it > 0L } ?: 800L).toString(),
                    onValueChange = { v -> onChange(step.copy(durationMs = v.toLongOrNull()?.coerceIn(200L, 10_000L) ?: 800L)) },
                    label = { Text("等待毫秒 (ms)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
internal fun PhonePresetScheduleDialog(
    preset: PhoneAgentPreset,
    onDismiss: () -> Unit,
    onSave: (PhoneAutomationSchedule?) -> Unit,
) {
    val existing = preset.schedule
    var enabled by remember(preset) { mutableStateOf(existing?.enabled ?: true) }
    var timeHm by remember(preset) { mutableStateOf(existing?.timeHm ?: "08:30") }
    var selectedDays by remember(preset) { mutableStateOf(existing?.daysOfWeek?.toSet() ?: emptySet()) }
    var respectQuietHours by remember(preset) { mutableStateOf(existing?.respectQuietHours ?: true) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("定时执行 · ${preset.name}", fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("启用定时自动触发", style = MaterialTheme.typography.bodyMedium, color = TodayPalette.Ink)
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                OutlinedTextField(
                    value = timeHm,
                    onValueChange = { timeHm = it; errorMsg = null },
                    label = { Text("触发时间（24 小时制 HH:mm）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                    listOf("08:00", "09:00", "12:30", "18:00", "21:00", "22:30").forEach { t ->
                        FilterChip(
                            selected = timeHm.trim() == t,
                            onClick = { timeHm = t; errorMsg = null },
                            label = { Text(t, fontSize = 11.sp) },
                        )
                    }
                }
                Text("重复星期（不选则默认每天）", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    listOf(1 to "一", 2 to "二", 3 to "三", 4 to "四", 5 to "五", 6 to "六", 7 to "日").forEach { (d, lbl) ->
                        val active = d in selectedDays
                        FilterChip(
                            selected = active,
                            onClick = {
                                selectedDays = if (active) selectedDays - d else selectedDays + d
                            },
                            label = { Text(lbl, fontSize = 11.5.sp) },
                        )
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                    Column(Modifier.weight(1f)) {
                        Text("遵守全局安静时段", style = MaterialTheme.typography.bodySmall, color = TodayPalette.Ink)
                        Text("亮屏解锁弹 3 秒可取消提示；锁屏时发通知待解锁确认", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                    }
                    Switch(checked = respectQuietHours, onCheckedChange = { respectQuietHours = it })
                }
                errorMsg?.let { err ->
                    Text(err, color = TodayPalette.Danger.text, style = MaterialTheme.typography.labelSmall)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    val cleanHm = timeHm.trim()
                    if (enabled && !ReminderEngine.isValidTimeHm(cleanHm)) {
                        errorMsg = "请填写合法时间格式（例如 08:30）"
                        return@TextButton
                    }
                    onSave(
                        if (!enabled) {
                            PhoneAutomationSchedule(
                                enabled = false,
                                timeHm = if (ReminderEngine.isValidTimeHm(cleanHm)) cleanHm else "08:30",
                                daysOfWeek = selectedDays.sorted(),
                                respectQuietHours = respectQuietHours,
                            )
                        } else {
                            PhoneAutomationSchedule(
                                enabled = true,
                                timeHm = cleanHm,
                                daysOfWeek = selectedDays.sorted(),
                                respectQuietHours = respectQuietHours,
                            )
                        },
                    )
                },
            ) { Text("保存") }
        },
        dismissButton = {
            Row {
                if (existing != null) {
                    TextButton(onClick = { onSave(null) }) { Text("清除定时", color = TodayPalette.Danger.text) }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        },
    )
}

@Composable
internal fun PhonePresetVariableLaunchDialog(
    preset: PhoneAgentPreset,
    triggerSource: String,
    onDismiss: () -> Unit,
    onRun: (Map<String, String>) -> Unit,
) {
    val vars = remember(preset) { PhoneScriptTemplateEngine.extractUserVariables(preset) }
    val valuesMap = remember(preset) {
        mutableStateMapOf<String, String>().apply {
            vars.forEach { put(it.name, it.defaultValue) }
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("运行「${preset.name}」", fontSize = 16.5.sp, fontWeight = FontWeight.SemiBold) },
        text = {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("触发来源：$triggerSource · 请确认或修改以下脚本参数：", style = MaterialTheme.typography.labelSmall, color = TodayPalette.Muted)
                vars.forEach { v ->
                    OutlinedTextField(
                        value = valuesMap[v.name].orEmpty(),
                        onValueChange = { valuesMap[v.name] = it },
                        label = { Text(v.label.ifBlank { v.name }) },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            TextButton(onClick = { onRun(valuesMap.toMap()) }) { Text("立即运行") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        },
    )
}
