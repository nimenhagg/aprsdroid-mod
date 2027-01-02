package org.aprsdroid.app

import org.aprsdroid.app.data.local.DatabaseStore
import org.aprsdroid.app.service.ServiceEventBus
import android.annotation.SuppressLint
import android.os.Bundle
import android.util.Log
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.aprsdroid.app.data.repository.MessageRepository
import org.aprsdroid.app.ui.component.StationBottomSheetHelper
import org.aprsdroid.app.ui.screen.MessageChatScreen
import org.aprsdroid.app.ui.theme.AprsTheme
import org.aprsdroid.app.ui.viewmodel.MessageChatViewModel

class MessageActivity : StationHelper() {

    companion object {
        const val TAG = "APRSdroid.Message"
    }

    private val storage: DatabaseStore by lazy { DatabaseStore.get(this) }
    private val repository: MessageRepository by lazy { MessageRepository(storage) }
    private val viewModel: MessageChatViewModel by lazy {
        ViewModelProvider(
            this,
            viewModelFactory {
                initializer {
                    MessageChatViewModel(repository, ServiceEventBus)
                }
            },
        )[MessageChatViewModel::class.java]
    }
    private val mycall: String by lazy { prefs.getCallSsid() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        watchStorage(storage)

        val target = targetcall ?: ""

        setContent {
            AprsTheme {
                val state = viewModel.uiState.collectAsStateWithLifecycle().value
                MessageChatScreen(
                    targetCall = target,
                    myCall = mycall,
                    messages = state.messages,
                    onBack = { onBackPressedDispatcher.onBackPressed() },
                    onCallsignClick = { showTargetStation(target) },
                    onSendMessage = { msg -> sendMessage(msg) },
                    onDeleteMessage = { id ->
                        viewModel.deleteMessage(id, target)
                    },
                    onRestartMessage = { item ->
                        viewModel.restartMessage(item, target) {
                            sendBroadcast(AprsService.privateIntent(this, AprsService.MESSAGETX))
                        }
                    },
                    onAbortMessage = { item ->
                        viewModel.abortMessage(item, target) {}
                    },
                    onClearAllMessages = {
                        viewModel.deleteAll(target)
                    },
                    onExportLogs = {
                        LogExporter(this, storage, target) {}.execute()
                    }
                )
            }
        }

        if (target.isNotEmpty()) {
            viewModel.refresh(target)
        }

        if (savedInstanceState == null) {
            val message = intent.getStringExtra("message")
            if (message != null && target.isNotEmpty()) {
                Log.d(TAG, "sending message to $target: $message")
                sendMessage(message)
            }
        }
    }

    @SuppressLint("WrongConstant")
    override fun onResume() {
        super.onResume()
        targetcall?.let {
            ServiceNotifier.instance.cancelMessage(this, it)
            viewModel.refresh(it)
        }
    }

    private fun showTargetStation(call: String) {
        if (call.isBlank()) return

        StationBottomSheetHelper.show(
            context = this,
            call = call,
            repository = org.aprsdroid.app.data.repository.StationRepository(storage),
            myCall = mycall,
            showMessageAction = false
        )
    }

    internal fun sendMessage(msg: String) {
        val target = targetcall ?: return
        if (msg.isEmpty()) return
        Log.d(TAG, "sending $msg")

        lifecycleScope.launch(Dispatchers.IO) {
            repository.enqueue(target, msg)
            // Once persisted, wake the outbox before a lifecycle cancellation can skip the main-thread hop.
            sendMessageBroadcast(target, msg)
            ServiceEventBus.invalidateConversation(target)
            withContext(Dispatchers.Main) {
                if (!AprsService.running) {
                    Toast.makeText(this@MessageActivity, R.string.msg_stored_offline, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }
}
