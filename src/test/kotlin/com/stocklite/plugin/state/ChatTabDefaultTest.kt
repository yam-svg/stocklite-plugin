package com.stocklite.plugin.state

import com.intellij.util.xmlb.XmlSerializer
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 聊天标签页「仅新安装默认打开」的回归测试。
 *
 * 新安装没有持久化配置（hadPersistedConfig=false），由启动流程一次性打开聊天页；
 * 老用户升级或用户手动关闭后，设置中的选择必须原样保留。
 */
class ChatTabDefaultTest {

    @Test
    fun freshInstallEnablesChatTabByDefaultAndPersists() {
        val state = StockliteState()
        assertFalse(state.hadPersistedConfig)
        assertTrue(state.shouldEnableChatTabByDefault())
        // 默认值仍为 false：老用户的旧配置缺少该 option 时不会被缺省打开
        assertFalse(state.enableChatPanel)

        state.chatAutoEnabledOnce = true
        state.enableChatPanel = true
        val restored = XmlSerializer.deserialize(
            XmlSerializer.serialize(state),
            StockliteState::class.java
        )
        assertTrue(restored.chatAutoEnabledOnce)
        assertTrue(restored.enableChatPanel)
        assertFalse(restored.shouldEnableChatTabByDefault())
    }

    @Test
    fun existingUserKeepsSavedChatToggle() {
        val state = StockliteState()
        state.hadPersistedConfig = true
        assertFalse(state.shouldEnableChatTabByDefault())

        // 升级前的共享状态：不含 enableChatPanel 选项（旧默认 false 被跳过序列化）
        val oldState = StockliteState().apply { chatAutoEnabledOnce = true }
        val restored = XmlSerializer.deserialize(
            XmlSerializer.serialize(oldState),
            StockliteState::class.java
        )
        assertFalse(restored.enableChatPanel)
    }
}
