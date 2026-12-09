package dev.grey.quire.ui

import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.input.TextFieldLineLimits
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedSecureTextField
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.grey.quire.data.BookRepository
import dev.grey.quire.data.ServerAccount
import dev.grey.quire.data.ServerUser
import kotlinx.coroutines.launch

private const val DEFAULT_SERVER = "https://greyxp1.root.sx/quire"

private val NAME_KEYBOARD = KeyboardOptions(autoCorrectEnabled = false)

private val SHAPE = RoundedCornerShape(12.dp)

/** [onSignedIn] runs once signing in succeeds. */
@Composable
fun ServerSection(repo: BookRepository, onSignedIn: () -> Unit) {
    val server by repo.server.collectAsStateWithLifecycle()
    SectionHeader("Server")
    Column(Modifier.padding(end = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        server?.let { SignedIn(repo, it) } ?: SignInForm(repo, onSignedIn)
    }
}

@Composable
private fun SignedIn(repo: BookRepository, account: ServerAccount) {
    val scope = rememberCoroutineScope()
    var showUsers by remember { mutableStateOf(false) }
    var changingPassword by remember { mutableStateOf(false) }
    Column {
        Text(account.user, style = MaterialTheme.typography.bodyLarge)
        Text(
            Uri.parse(account.url).run { host.orEmpty() + path.orEmpty().trimEnd('/') },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedButton(onClick = { changingPassword = true }, Modifier.weight(1f), shape = SHAPE) { Text("Password") }
        if (account.isAdmin) OutlinedButton(onClick = { showUsers = true }, Modifier.weight(1f), shape = SHAPE) { Text("Users") }
        OutlinedButton(onClick = { scope.launch { repo.signOut() } }, Modifier.weight(1f), shape = SHAPE) { Text("Sign out") }
    }
    if (changingPassword) PasswordDialog(repo) { changingPassword = false }
    if (showUsers) UsersDialog(repo, account.user) { showUsers = false }
}

@Composable
private fun SignInForm(repo: BookRepository, onSignedIn: () -> Unit) {
    val scope = rememberCoroutineScope()
    val url = rememberTextFieldState(DEFAULT_SERVER)
    val name = rememberTextFieldState()
    val password = rememberTextFieldState()
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    OutlinedTextField(
        url,
        Modifier.fillMaxWidth(),
        label = { Text("Address") },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        lineLimits = TextFieldLineLimits.SingleLine,
        shape = SHAPE,
    )
    OutlinedTextField(
        name,
        Modifier.fillMaxWidth(),
        label = { Text("Name") },
        keyboardOptions = NAME_KEYBOARD,
        lineLimits = TextFieldLineLimits.SingleLine,
        shape = SHAPE,
    )
    OutlinedSecureTextField(password, Modifier.fillMaxWidth(), label = { Text("Password") }, shape = SHAPE)
    error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
    Button(
        onClick = {
            busy = true
            error = null
            scope.launch {
                error = repo.signIn(url.text.toString(), name.text.toString(), password.text.toString())
                busy = false
                if (error == null) onSignedIn()
            }
        },
        Modifier.fillMaxWidth().heightIn(min = 52.dp),
        enabled = !busy && url.text.isNotBlank() && name.text.isNotBlank() && password.text.isNotEmpty(),
        shape = SHAPE,
    ) {
        if (busy) CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp) else Text("Sign in")
    }
}

/** Lets an admin add users, reset passwords and remove anyone but themselves. */
@Composable
private fun UsersDialog(repo: BookRepository, self: String, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var users by remember { mutableStateOf<List<ServerUser>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var resetting by remember { mutableStateOf<ServerUser?>(null) }
    var removing by remember { mutableStateOf<ServerUser?>(null) }
    var adding by remember { mutableStateOf(false) }
    suspend fun load() {
        runCatching { repo.serverUsers() }.onSuccess { users = it }.onFailure {
            users = users.orEmpty()
            error = "Could not load users"
        }
    }
    LaunchedEffect(Unit) { load() }

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = { TextButton(onClick = { adding = true }) { Text("Add user") } },
        title = { Text("Users") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (users == null) CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally).padding(16.dp))
                users.orEmpty().forEach { user ->
                    Row(Modifier.heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text(user.name, Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (user.isAdmin) {
                            Text(
                                "admin",
                                Modifier.padding(start = 8.dp),
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        if (user.name != self) {
                            TextButton(onClick = { resetting = user }) { Text("Reset") }
                            TextButton(onClick = { removing = user }) { Text("Remove") }
                        }
                    }
                }
            }
        },
    )

    resetting?.let { user ->
        val password = rememberTextFieldState()
        FormDialog(
            title = "New password for ${user.name}",
            action = "Save",
            ready = password.text.isNotEmpty(),
            onDismiss = { resetting = null },
            submit = { repo.resetPassword(user, password.text.toString()) },
        ) {
            OutlinedSecureTextField(password, Modifier.fillMaxWidth())
        }
    }

    removing?.let { user ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Remove ${user.name}?") },
            text = { Text("Their reading progress on the server is deleted too.") },
            confirmButton = {
                TextButton(onClick = {
                    removing = null
                    scope.launch {
                        error = runCatching { repo.removeUser(user) }.exceptionOrNull()?.let { "Could not remove ${user.name}" }
                        load()
                    }
                }) { Text("Remove") }
            },
        )
    }

    if (adding) {
        val name = rememberTextFieldState()
        val password = rememberTextFieldState()
        FormDialog(
            title = "Add user",
            action = "Add",
            ready = name.text.isNotBlank() && password.text.isNotEmpty(),
            onDismiss = { adding = false },
            submit = { repo.addUser(name.text.toString(), password.text.toString()).also { if (it == null) load() } },
        ) {
            OutlinedTextField(name, Modifier.fillMaxWidth(), label = { Text("Name") }, keyboardOptions = NAME_KEYBOARD, lineLimits = TextFieldLineLimits.SingleLine)
            OutlinedSecureTextField(password, Modifier.fillMaxWidth(), label = { Text("Password") })
        }
    }
}

@Composable
private fun PasswordDialog(repo: BookRepository, onDismiss: () -> Unit) {
    val current = rememberTextFieldState()
    val new = rememberTextFieldState()
    FormDialog(
        title = "Change password",
        action = "Save",
        ready = current.text.isNotEmpty() && new.text.isNotEmpty(),
        onDismiss = onDismiss,
        submit = { repo.changePassword(current.text.toString(), new.text.toString()) },
    ) {
        OutlinedSecureTextField(current, Modifier.fillMaxWidth(), label = { Text("Current password") })
        OutlinedSecureTextField(new, Modifier.fillMaxWidth(), label = { Text("New password") })
    }
}

/** Keeps the dialog open with [submit]'s error until it succeeds. */
@Composable
private fun FormDialog(
    title: String,
    action: String,
    ready: Boolean,
    onDismiss: () -> Unit,
    submit: suspend () -> String?,
    fields: @Composable () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                fields()
                error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium) }
            }
        },
        confirmButton = {
            TextButton(
                onClick = {
                    busy = true
                    error = null
                    scope.launch {
                        error = submit()
                        busy = false
                        if (error == null) onDismiss()
                    }
                },
                enabled = ready && !busy,
            ) { Text(action) }
        },
    )
}
