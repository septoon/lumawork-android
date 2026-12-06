package ru.lumastack.lumawork.ui.assistant

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material.icons.outlined.Edit
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ru.lumastack.lumawork.data.assistant.AssistantConversation
import ru.lumastack.lumawork.data.assistant.AssistantState
import ru.lumastack.lumawork.ui.theme.AppModalHeader
import ru.lumastack.lumawork.ui.theme.AppModalSheet
import ru.lumastack.lumawork.ui.theme.AppRefreshContainer
import ru.lumastack.lumawork.ui.theme.AppTextField

@Composable
internal fun AssistantHistory(model: AssistantViewModel, state: AssistantState, offline: Boolean, onClose: () -> Unit) {
    var rename by remember { mutableStateOf<AssistantConversation?>(null) }
    var title by remember { mutableStateOf("") }
    var delete by remember { mutableStateOf<AssistantConversation?>(null) }

    AppModalSheet(onDismiss = onClose, maxWidth = 560.dp) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.85f).padding(horizontal = 16.dp)) {
            AppModalHeader("История чатов", onClose)
            OutlinedButton(
                onClick = {
                    model.newChat()
                    onClose()
                },
                enabled = !state.initializing,
                modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp),
            ) {
                Icon(AssistantIcons.NewChat, null, Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Новый чат")
            }
            AppRefreshContainer(Modifier.weight(1f), state.loadingHistory, { model.history() }, enabled = !offline) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
                ) {
                    if (state.saved.conversations.isEmpty() && !state.loadingHistory) item {
                        Text(
                            "Предыдущих чатов пока нет.",
                            Modifier.padding(horizontal = 12.dp, vertical = 16.dp),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    items(state.saved.conversations, key = { it.id }) { conversation ->
                        HistoryChat(
                            conversation = conversation,
                            current = conversation.id.equals(state.saved.conversationId, ignoreCase = true),
                            canOpen = conversation.id !in state.deleting,
                            canRename = !offline && conversation.id !in state.deleting,
                            canDelete = !offline && canDeleteChat(state, conversation.id),
                            onOpen = {
                                model.open(conversation.id)
                                onClose()
                            },
                            onRename = {
                                title = conversation.title
                                rename = conversation
                            },
                            onDelete = { delete = conversation },
                        )
                    }
                    if (state.historyCursor != null) item {
                        TextButton(onClick = { model.history(true) }, enabled = !state.loadingHistory) { Text("Ещё чаты") }
                    }
                }
            }
        }
    }
    rename?.let { conversation ->
        AlertDialog(
            onDismissRequest = { rename = null },
            title = { Text("Название чата") },
            text = { AppTextField(title, { title = it.take(80) }, "Название", singleLine = true) },
            confirmButton = {
                TextButton(
                    onClick = {
                        model.rename(conversation.id, title)
                        rename = null
                    },
                    enabled = !offline && conversation.id !in state.deleting && title.isNotBlank(),
                ) { Text("Сохранить") }
            },
            dismissButton = { TextButton(onClick = { rename = null }) { Text("Отмена") } },
        )
    }
    delete?.let { conversation ->
        AlertDialog(
            onDismissRequest = { delete = null },
            title = { Text("Удалить чат?") },
            text = { Text("Чат «${conversation.title}» будет удалён из серверной истории.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        model.delete(conversation.id)
                        delete = null
                    },
                    enabled = !offline && canDeleteChat(state, conversation.id),
                ) { Text("Удалить") }
            },
            dismissButton = { TextButton(onClick = { delete = null }) { Text("Отмена") } },
        )
    }
}

@Composable
private fun HistoryChat(
    conversation: AssistantConversation,
    current: Boolean,
    canOpen: Boolean,
    canRename: Boolean,
    canDelete: Boolean,
    onOpen: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
) {
    var menuOpen by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        color = if (current) colors.primaryContainer else colors.surfaceContainerLow,
        contentColor = if (current) colors.onPrimaryContainer else colors.onSurface,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Row(
                Modifier.weight(1f).heightIn(min = 60.dp)
                    .semantics { selected = current }
                    .clickable(enabled = canOpen, role = Role.Button, onClick = onOpen)
                    .padding(start = 14.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        conversation.title,
                        style = MaterialTheme.typography.bodyLarge,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (conversation.preview.isNotBlank() && conversation.preview != conversation.title) {
                        Text(
                            conversation.preview,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (current) colors.onPrimaryContainer else colors.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (current) Icon(Icons.Outlined.Check, null, Modifier.size(18.dp))
            }
            if (canRename || canDelete) {
                Box {
                    IconButton(onClick = { menuOpen = true }) {
                        Icon(Icons.Outlined.MoreVert, "Действия с чатом «${conversation.title}»", Modifier.size(20.dp))
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("Переименовать") },
                            leadingIcon = { Icon(Icons.Outlined.Edit, null) },
                            onClick = { menuOpen = false; onRename() },
                            enabled = canRename,
                        )
                        DropdownMenuItem(
                            text = { Text("Удалить", color = if (canDelete) colors.error else LocalContentColor.current) },
                            leadingIcon = { Icon(Icons.Outlined.Delete, null, tint = if (canDelete) colors.error else LocalContentColor.current) },
                            onClick = { menuOpen = false; onDelete() },
                            enabled = canDelete,
                        )
                    }
                }
            } else {
                Spacer(Modifier.width(14.dp))
            }
        }
    }
}

private fun canDeleteChat(state: AssistantState, id: String): Boolean =
    id !in state.deleting && !state.loadingMessages && !(state.sending && id == state.saved.conversationId)
