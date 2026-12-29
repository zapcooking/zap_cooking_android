package cooking.zap.app.viewmodel

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import cooking.zap.app.nostr.DmConversation
import cooking.zap.app.repo.DmRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

class DmListViewModel(app: Application) : AndroidViewModel(app) {
    val conversationList: StateFlow<List<DmConversation>>
        get() = dmRepo?.conversationList ?: MutableStateFlow(emptyList())

    val hasUnreadDms: StateFlow<Boolean>
        get() = dmRepo?.hasUnreadDms ?: MutableStateFlow(false)

    private var dmRepo: DmRepository? = null

    fun init(dmRepository: DmRepository) {
        dmRepo = dmRepository
    }

    fun markDmsRead() {
        dmRepo?.markDmsRead()
    }
}
