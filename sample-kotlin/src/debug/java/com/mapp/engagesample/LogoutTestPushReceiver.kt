package com.mapp.engagesample

import com.appoxee.shared.LocalPushBroadcast
import com.appoxee.shared.MappPush
import java.util.concurrent.LinkedBlockingQueue

internal class LogoutTestPushReceiver : LocalPushBroadcast() {
    override fun onReceived(push: MappPush) {
        received.offer(push)
    }

    override fun onOpened(push: MappPush) = Unit
    override fun onSilent(push: MappPush) = onReceived(push)
    override fun onDismissed(push: MappPush) = Unit
    override fun onButtonClick(push: MappPush) = Unit
    override fun onRichPush(push: MappPush) = Unit

    companion object {
        val received = LinkedBlockingQueue<MappPush>()
    }
}
