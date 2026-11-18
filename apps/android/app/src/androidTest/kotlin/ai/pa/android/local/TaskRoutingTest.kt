package ai.pa.android.local

import android.test.InstrumentationTestCase

@Suppress("DEPRECATION")
class TaskRoutingTest : InstrumentationTestCase() {
    fun testLearningTextIsCloudDespiteProgrammingTopic() {
        for(text in listOf(
            "请创建一个独立任务，做一份零基础 Python 四周学习计划。列出每天的练习、每周的小项目和自查清单，做完后在聊天里告诉我。",
            "生成 C++ 学习路线，不需要在电脑执行代码。",
            "Write a Python learning plan with daily exercises and weekly projects."
        )) assertEquals(text, "general", TaskRouting.kind("coding", text))
    }
    fun testExecutionAndFileWorkRemainComputerTasks() {
        for(text in listOf(
            "制定 Python 学习计划，并在电脑上运行配套代码",
            "做学习计划并执行测试",
            "生成学习计划，修改本地项目文件",
            "Write a study plan and run tests on my computer",
            "修复 Python 项目",
            "生成学习计划并部署脚本"
        )) assertEquals(text, "coding", TaskRouting.kind("coding", text))
    }
    fun testOtherProposedTypesArePreserved() {
        assertEquals("research", TaskRouting.kind("research", "Python 学习计划"))
        assertEquals("general", TaskRouting.kind("general", "在电脑执行代码"))
    }
}
