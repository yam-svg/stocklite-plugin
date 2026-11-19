package com.stocklite.plugin.service

import com.intellij.openapi.application.ApplicationManager
import com.intellij.openapi.project.Project
import com.intellij.openapi.project.ProjectManager
import com.intellij.openapi.wm.ToolWindowManager
import com.stocklite.plugin.state.StockliteState
import com.stocklite.plugin.util.StealthName

/**
 * 自定义插件显示名：把工具窗口的 stripe 标题换成用户配置的名称，侧边栏与左上角标签都随之更新。
 * 工具窗口 ID 仍是 "StockLite"（布局、状态与 getToolWindow 查找都依赖它），只改展示。
 */
class StealthTitleService {

    init {
        // 设置页保存、👁 快捷切换、其他 IDE 窗口同步都会走 notifyStealthChanged
        StockliteState.getInstance().addStealthListener(object : StockliteState.StealthListener {
            override fun onStealthChanged() {
                ApplicationManager.getApplication().invokeLater { applyToAllOpenProjects() }
            }
        })
    }

    fun applyTo(project: Project) {
        val toolWindow = ToolWindowManager.getInstance(project).getToolWindow(TOOL_WINDOW_ID) ?: return
        val name = StealthName.pluginName()
        // 只改 stripeTitle：新 UI 下 toolWindow.title 的值就是选中内容的显示名，
        // setTitle 会额外生成一个与标题重复的内容 tab；stripeTitle 同时驱动侧边栏和标签显示
        toolWindow.setStripeTitle(name)
    }

    fun applyToAllOpenProjects() {
        ProjectManager.getInstance().openProjects.forEach { runCatching { applyTo(it) } }
    }

    companion object {
        const val TOOL_WINDOW_ID = "StockLite"

        fun getInstance(): StealthTitleService =
            ApplicationManager.getApplication().getService(StealthTitleService::class.java)
    }
}
