package com.cemail.app.ui.settings

import android.net.Uri
import com.ce.kit.backup.NotABackupException
import com.ce.kit.ui.settings.BackupController
import com.ce.kit.ui.settings.BackupDialogs
import com.ce.kit.ui.settings.BackupOps
import com.ce.kit.ui.settings.BackupTexts
import com.ce.kit.ui.settings.rememberBackupController
import com.ce.kit.ui.settings.rememberBackupFiles
import com.ce.kit.ui.settings.ChoiceChip
import com.ce.kit.ui.SoftButton
import com.ce.kit.ui.settings.SettingsCard
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.cemail.app.CemailApplication
import com.cemail.app.R
import com.cemail.app.data.backup.BackupAccount
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.serialization.json.JsonObject
import com.ce.kit.ui.theme.CeTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Saving the backup to a file the user picks, and restoring one. */
class BackupLaunchers(private val controller: BackupController, val save: () -> Unit, val restore: () -> Unit, val dialog: @Composable () -> Unit) {
    /** What to say about the last save or restore (null before any). */
    val message: String? get() = controller.message
}

/**
 * The two file pickers of the backup (a .zip, see data/backup/Backup.kt), and the question before restoring. Cemail has
 * nothing to choose, so it uses the common backup with no sections: the restore just asks to confirm. The work runs in
 * the app's scope (a restore that changes the language recreates the screen).
 */
@Composable
fun rememberBackupLaunchers(): BackupLaunchers {
    val context = LocalContext.current
    val app = context.applicationContext as CemailApplication
    val resources = androidx.compose.ui.platform.LocalResources.current
    val controller = rememberBackupController(remember(app) { CemailBackupOps(app, resources) }, emptyList(), TEXTS, app.appScope)
    val files = rememberBackupFiles(controller)
    // Not drawn here: a GlassDialog fills the box it is in, so the screen that owns the launchers calls
    // [BackupLaunchers.dialog] as the last child of its full-screen Box.
    return BackupLaunchers(controller, files.create, files.restore) { BackupDialogs(controller) }
}

private val TEXTS = BackupTexts(
    title = R.string.backup_title,
    summary = R.string.backup_body,
    create = R.string.backup_export,
    import = R.string.backup_import,
    working = R.string.backup_restored, // unused: Cemail draws its own page and shows no "working" line
    createTitle = R.string.backup_title,
    createConfirm = R.string.backup_export,
    restoreTitle = R.string.backup_restore_title,
    restoreConfirm = R.string.backup_restore_confirm,
    notThisApp = R.string.backup_invalid,
    tooNew = R.string.backup_invalid,
    failed = R.string.backup_failed,
    restoreBody = R.string.backup_restore_body,
)

private class CemailBackupOps(private val app: CemailApplication, private val resources: android.content.res.Resources) : BackupOps {
    // The backup that was picked and read, waiting for the user to confirm it.
    private var picked: JsonObject? = null

    override suspend fun inspect(uri: Uri): Set<String> {
        val backup = try {
            withContext(Dispatchers.IO) { app.contentResolver.openInputStream(uri)!!.use { app.backup.read(it) } }
        } catch (e: Exception) {
            com.ce.kit.log.AppLog.e("backup", "the backup could not be read", e)
            throw e
        }
        picked = backup ?: throw NotABackupException()
        return emptySet()
    }

    override suspend fun export(uri: Uri, chosen: Set<String>): String {
        runCatching { app.backup.export(app.contentResolver.openOutputStream(uri)!!) }
            .onFailure { com.ce.kit.log.AppLog.e("backup", "the backup could not be saved", it); throw it }
        return resources.getString(R.string.backup_saved)
    }

    override suspend fun import(uri: Uri, chosen: Set<String>): String {
        val backup = picked ?: throw NotABackupException()
        picked = null
        runCatching { app.backup.restore(backup) }
            .onFailure { com.ce.kit.log.AppLog.e("backup", "the backup could not be restored", it); throw it }
        return resources.getString(R.string.backup_restored)
    }

    // A date in the name tells the copies apart; ISO, because a local date can have slashes.
    override fun fileName(chosen: Set<String>, date: String) = resources.getString(R.string.backup_file, date)
}

/**
 * "Accounts to add": the accounts of a restored backup that are not on this device. Each one is signed in again with
 * its address already chosen (IMAP: the form comes filled in, only the password is missing); their settings are
 * already in place.
 */
@Composable
fun AccountsToAdd(accounts: List<BackupAccount>, onAdd: (BackupAccount) -> Unit, onForget: () -> Unit, modifier: Modifier = Modifier) {
    if (accounts.isEmpty()) return
    SettingsCard(modifier) {
        Text(stringResource(R.string.backup_accounts_title), style = MaterialTheme.typography.titleSmall)
        Text(
            stringResource(R.string.backup_accounts_body),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        accounts.forEach { account ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(
                        account.displayName ?: account.email,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (account.displayName != null) {
                        Text(
                            account.email,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                ChoiceChip(stringResource(R.string.backup_accounts_add), false) { onAdd(account) }
            }
        }
        SoftButton(stringResource(R.string.backup_accounts_forget), onForget)
    }
}

@Preview
@Composable
private fun AccountsToAddPreview() {
    CeTheme {
        AccountsToAdd(
            listOf(
                BackupAccount("1", "GMAIL", "ana@example.com", "Ana"),
                BackupAccount("imap:ana@example.org", "IMAP", "ana@example.org", null),
            ),
            onAdd = {},
            onForget = {},
        )
    }
}
