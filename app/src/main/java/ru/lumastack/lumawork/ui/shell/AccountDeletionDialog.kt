package ru.lumastack.lumawork.ui.shell

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import ru.lumastack.lumawork.data.auth.normalizeEmail

private val emailKeyRows = listOf("1234567890", "qwertyuiop", "asdfghjkl", "zxcvbnm", "@._+-'")

@Composable
internal fun AccountDeletionDialog(
    accountEmail: String,
    onDelete: suspend (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var email by remember { mutableStateOf("") }
    var deleting by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val matches = email.isNotEmpty() && email == normalizeEmail(accountEmail)

    AlertDialog(
        onDismissRequest = { if (!deleting) onDismiss() },
        properties = DialogProperties(dismissOnClickOutside = false),
        title = { Text("Удаление аккаунта") },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text("Аккаунт и связанные с ним данные LumaWork будут удалены. Восстановить их не получится.")
                Text("Введите вручную почту, привязанную к аккаунту.")
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                ) {
                    Text(
                        email.ifEmpty { "Почта аккаунта" },
                        Modifier.padding(10.dp),
                        fontFamily = FontFamily.Monospace,
                    )
                }
                // The display has no editable text node. Only these keys change the email.
                emailKeyRows.forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        row.forEach { character ->
                            EmailKey(character.toString(), Modifier.weight(1f), !deleting) {
                                if (email.length < 254) email += character
                                error = null
                            }
                        }
                        if (row == emailKeyRows.last()) {
                            EmailKey("⌫", Modifier.weight(1f).semantics { contentDescription = "Удалить символ" }, !deleting) {
                                email = email.dropLast(1)
                                error = null
                            }
                        }
                    }
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(
                enabled = matches && !deleting,
                colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                onClick = {
                    deleting = true
                    error = null
                    scope.launch {
                        try {
                            onDelete(email)
                            onDismiss()
                        } catch (failure: CancellationException) {
                            throw failure
                        } catch (failure: Exception) {
                            error = failure.message ?: "Не удалось удалить аккаунт. Попробуйте ещё раз."
                        } finally {
                            deleting = false
                        }
                    }
                },
            ) {
                if (deleting) {
                    CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(8.dp))
                }
                Text("Удалить")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !deleting) { Text("Отмена") } },
    )
}

@Composable
private fun EmailKey(title: String, modifier: Modifier, enabled: Boolean, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(40.dp),
        enabled = enabled,
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Box(contentAlignment = Alignment.Center) { Text(title, fontFamily = FontFamily.Monospace) }
    }
}
