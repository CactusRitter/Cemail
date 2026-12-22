package com.cemail.app.ui.mail

import com.ce.kit.ui.CeRadius
import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.text.format.Formatter
import android.view.View
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import com.ce.kit.ui.glass.fadingTopEdge
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.produceState
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ce.kit.log.AppLog
import com.ce.kit.ui.GlassMenu
import com.cemail.app.data.gmail.HtmlSanitizer
import androidx.compose.foundation.layout.height
import com.cemail.app.R
import com.cemail.app.data.gmail.OutAttachment
import com.ce.kit.ui.glass.GlassKind
import com.ce.kit.ui.glass.GlassPill
import com.ce.kit.ui.glass.PillIcon
import com.ce.kit.ui.glass.glass
import com.cemail.app.ui.icons.CemailIcons
import com.mohamedrejeb.richeditor.model.RichTextState
import com.mohamedrejeb.richeditor.model.rememberRichTextState
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditor
import com.mohamedrejeb.richeditor.ui.material3.RichTextEditorDefaults
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
fun ComposeScreen(
    draft: Draft,
    vm: MailViewModel,
    accounts: List<com.cemail.app.data.db.AccountEntity>,
    defaultFrom: com.cemail.app.data.db.AccountEntity?,
) {
    // The account the message goes out from: the one the draft names (a reply: where the message arrived), or the default.
    val from = accounts.firstOrNull { it.id == draft.fromAccountId } ?: defaultFrom
    val me = from?.email ?: DEMO_ME
    val colors = TextFieldDefaults.colors(
        focusedContainerColor = Color.Transparent,
        unfocusedContainerColor = Color.Transparent,
        focusedIndicatorColor = Color.Transparent,
        unfocusedIndicatorColor = Color.Transparent,
    )
    val context = LocalContext.current
    val snack = com.ce.kit.ui.LocalSnack.current
    val scope = rememberCoroutineScope()
    // Android's autofill would put the same e-mail address into To, Cc, Bcc, subject and body at once: these
    // fields are not a form to fill in, so autofill is turned off for the whole screen.
    val hostView = LocalView.current
    DisposableEffect(hostView) {
        val previous = hostView.importantForAutofill
        hostView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
        onDispose { hostView.importantForAutofill = previous }
    }
    val picker =rememberLauncherForActivityResult(ActivityResultContracts.GetMultipleContents()) { uris ->
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        scope.launch {
            // Files are read here, off the main thread, and kept in memory until the message is sent.
            val files = withContext(Dispatchers.IO) { uris.mapNotNull { readAttachment(context, it) } }
            if (!vm.attach(files)) snack.show(context, R.string.compose_attach_too_big)
        }
    }

    // Recipient suggestions: contacts (once the user allowed it) and the people who wrote to them. The permission
    // is asked a single time, the first time a message is written.
    val senders by produceState(emptyList<com.cemail.app.data.mail.Suggestion>()) { value = vm.senders() }
    val suggest: suspend (String) -> List<com.cemail.app.data.mail.Suggestion> =
        { q -> com.cemail.app.data.mail.ContactSuggestions.search(context, q, senders) }
    // A finished address shows as the name it is known by, also in a reply or a draft opened again.
    val nameOf: suspend (String) -> String? = { address -> com.cemail.app.data.mail.ContactSuggestions.nameOf(context, address, vm.senders()) }
    val askContacts = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    LaunchedEffect(Unit) {
        val prefs = context.getSharedPreferences("asked", android.content.Context.MODE_PRIVATE)
        if (!com.cemail.app.data.mail.ContactSuggestions.hasPermission(context) && !prefs.getBoolean("contacts", false)) {
            prefs.edit().putBoolean("contacts", true).apply()
            askContacts.launch(android.Manifest.permission.READ_CONTACTS)
        }
    }

    // The text is edited with formatting that shows at once (no **marks**). The draft keeps the plain text and
    // the HTML; the editor itself is filled only once, from the text the draft started with.
    val rich = rememberRichTextState()
    val currentDraft by rememberUpdatedState(draft)
    LaunchedEffect(rich) {
        // Addresses that arrive already filled in (a reply) show as pills from the start; the sending account is fixed now.
        currentDraft.let {
            vm.editDraft { d ->
                d.copy(
                    to = committedRecipients(d.to), cc = committedRecipients(d.cc), bcc = committedRecipients(d.bcc),
                    fromAccountId = d.fromAccountId ?: from?.id,
                )
            }
        }
        // The account's signature goes in once, below the cursor (and above the quoted text of a reply).
        var initial = currentDraft.body
        if (!currentDraft.signed) {
            val settings = (context.applicationContext as com.cemail.app.CemailApplication).settings
            val html = settings.signatureHtml(me)
            if (html != null) {
                // An HTML signature is not typed into the editor: it is shown below it and added when sending.
                vm.editDraft { d -> d.copy(signed = true, signatureHtml = html) }
            } else {
                val signature = settings.signature(me).trim()
                if (signature.isNotEmpty()) initial = "\n\n-- \n$signature" + initial
                vm.editDraft { d -> d.copy(signed = true) }
            }
        }
        val savedHtml = currentDraft.html
        if (savedHtml != null) {
            // A saved draft comes back with its formatting.
            rich.setHtml(savedHtml)
            rich.selection = androidx.compose.ui.text.TextRange(0)
        } else if (initial.isNotEmpty()) {
            rich.setText(initial)
            rich.selection = androidx.compose.ui.text.TextRange(0)
        }
        snapshotFlow { rich.annotatedString }.collect {
            val html = rich.toMailHtml()
            vm.editDraft { d -> d.copy(body = rich.toPlainText(), html = html) }
            vm.editorReady()
        }
    }
    // A reopened draft that answers a message: its original is quoted again from the phone (or the server).
    LaunchedEffect(draft.quotePending, draft.quoteMark) {
        if (!draft.quotePending) return@LaunchedEffect
        val original = draft.quoteMark?.let { vm.quoted(it) }
        if (original == null) {
            vm.editDraft { d -> d.copy(quotePending = false, quoteMissing = true) }
            return@LaunchedEffect
        }
        val html = original.bodyHtml.orEmpty()
        val pictures = if (HtmlSanitizer.hasInlineImages(html)) vm.inlineImages(original.id) else emptyMap()
        val (quote, css) = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            if (html.isBlank()) com.cemail.app.data.gmail.SignatureHtml.plainToHtml(original.body) to ""
            else HtmlSanitizer.clean(html, pictures) to HtmlSanitizer.styles(html)
        }
        val quoted = original.body.lines().joinToString("\n") { "> $it" }
        vm.editDraft { d ->
            d.copy(quotePending = false, quoteHtml = quote, quoteCss = css, quoteHeader = quoteHeaderOf(context, original), quoteText = quoted)
        }
    }
    var scheduling by remember { mutableStateOf(false) }
    // The formatting bar is for the text: it shows only while the text is being written, so it never covers the
    // recipient suggestions.
    var writingBody by remember { mutableStateOf(false) }
    var showCopies by rememberSaveable { mutableStateOf(draft.cc.isNotBlank() || draft.bcc.isNotBlank()) }

    // The fixed card of fields shrinks to a small pill (To and Subject) while the message is being written or scrolled, so
    // the message gets the room; it opens again on a tap on the pill or when the message is scrolled back to the top.
    val bodyScroll = rememberScrollState()
    var scrolled by remember { mutableStateOf(false) }
    var headerOpen by remember { mutableStateOf(false) }
    LaunchedEffect(writingBody) { if (writingBody) headerOpen = false }
    LaunchedEffect(bodyScroll) {
        snapshotFlow { bodyScroll.isScrollInProgress to bodyScroll.value }.collect { (moving, value) ->
            if (moving) {
                scrolled = value > 0
                headerOpen = value == 0
            }
        }
    }
    val collapsed = !headerOpen && (writingBody || scrolled)

    // Room under the message for the formatting bar: only while the bar is shown, so no empty gap is left above the
    // keyboard when the focus is in To, Cc or Subject.
    val barRoom by androidx.compose.animation.core.animateDpAsState(
        if (writingBody) 84.dp else 12.dp, com.ce.kit.ui.glass.glassSpring(), label = "formatBarRoom",
    )
    Box(Modifier.fillMaxSize().imePadding()) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = 64.dp, bottom = barRoom),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            // From, To, Cc and Subject stay fixed under the top bar; only the message (below) scrolls, so the fields never
            // pass under the bar. The margin (and the room of the shadow) is inside the animated layer, which cuts to its size.
            androidx.compose.animation.AnimatedContent(
                targetState = collapsed,
                modifier = Modifier.fillMaxWidth(),
                transitionSpec = {
                    (fadeIn(com.ce.kit.ui.glass.glassSpring()) + androidx.compose.animation.scaleIn(com.ce.kit.ui.glass.glassSpring(), initialScale = 0.94f)) togetherWith
                        fadeOut(com.ce.kit.ui.glass.glassSpring()) using
                        androidx.compose.animation.SizeTransform(clip = false) { _, _ -> com.ce.kit.ui.glass.glassSpring() }
                },
                label = "composeHeader",
            ) { isCollapsed ->
            if (isCollapsed) {
                Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
                    Column(
                        Modifier.fillMaxWidth().glass(CircleShape, GlassKind.Card)
                            .clickable(role = Role.Button) {
                                scrolled = false
                                headerOpen = true
                                scope.launch { bodyScroll.animateScrollTo(0) }
                            }
                            .padding(horizontal = 24.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            draft.to.ifBlank { stringResource(R.string.compose_to) },
                            style = MaterialTheme.typography.bodyMedium,
                            color = if (draft.to.isBlank()) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            draft.subject.ifBlank { stringResource(R.string.compose_subject) },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            } else {
            Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 8.dp)) {
            Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(CeRadius.panel), GlassKind.Card)) {
                if (from != null) {
                    FromField(from, accounts) { picked ->
                        if (picked.id == from.id) return@FromField
                        // The signature follows the account: the old one is swapped for the new one's.
                        val settings = (context.applicationContext as com.cemail.app.CemailApplication).settings
                        val oldPlain = settings.signature(from.email).trim()
                        val newPlain = settings.signature(picked.email).trim()
                        val oldHtml = settings.signatureHtml(from.email)
                        val newHtml = settings.signatureHtml(picked.email)
                        val text = rich.toPlainText()
                        val oldBlock = "-- \n$oldPlain"
                        val newText = when {
                            newHtml != null -> if (oldPlain.isNotEmpty()) text.replace("\n\n$oldBlock", "") else text
                            oldPlain.isNotEmpty() && text.contains(oldBlock) ->
                                if (newPlain.isEmpty()) text.replace("\n\n$oldBlock", "") else text.replace(oldBlock, "-- \n$newPlain")
                            oldPlain.isEmpty() && oldHtml == null && newPlain.isNotEmpty() -> "\n\n-- \n$newPlain$text"
                            else -> text
                        }
                        if (newText != text) {
                            rich.setText(newText)
                            rich.selection = androidx.compose.ui.text.TextRange(0)
                        }
                        vm.editDraft { d ->
                            // An HTML signature the user removed from this message stays removed.
                            val keepHtml = d.signatureHtml != null || oldHtml == null
                            d.copy(fromAccountId = picked.id, signatureHtml = if (keepHtml) newHtml else null)
                        }
                    }
                    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                }
                RecipientField(
                    label = stringResource(R.string.compose_to),
                    value = draft.to,
                    onValueChange = { vm.editDraft { d -> d.copy(to = it) } },
                    suggest = suggest, nameOf = nameOf,
                    trailing = {
                        Box(
                            Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { showCopies = !showCopies },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                if (showCopies) Icons.Filled.KeyboardArrowUp else Icons.Filled.KeyboardArrowDown,
                                stringResource(R.string.compose_copies_toggle),
                            )
                        }
                    },
                )
                AnimatedVisibility(
                    visible = showCopies,
                    enter = fadeIn() + expandVertically(),
                    exit = fadeOut() + shrinkVertically(),
                ) {
                    Column {
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        RecipientField(
                            label = stringResource(R.string.compose_cc),
                            value = draft.cc,
                            onValueChange = { vm.editDraft { d -> d.copy(cc = it) } },
                            suggest = suggest, nameOf = nameOf,
                        )
                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        RecipientField(
                            label = stringResource(R.string.compose_bcc),
                            value = draft.bcc,
                            onValueChange = { vm.editDraft { d -> d.copy(bcc = it) } },
                            suggest = suggest, nameOf = nameOf,
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                // Flat, like the fields above it: the card is already its box.
                androidx.compose.foundation.text.BasicTextField(
                    value = draft.subject,
                    onValueChange = { vm.editDraft { d -> d.copy(subject = it) } },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    textStyle = MaterialTheme.typography.bodyLarge.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = androidx.compose.ui.graphics.SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, autoCorrectEnabled = true, keyboardType = KeyboardType.Text, imeAction = ImeAction.Next),
                    decorationBox = { inner ->
                        // The margin is inside the field, so a tap on it counts too.
                        Box(Modifier.padding(16.dp)) {
                            if (draft.subject.isEmpty()) Text(stringResource(R.string.compose_subject), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            inner()
                        }
                    },
                )
            }
            }
            }
            }
            // The message, its signature, the quoted mail and the attachments: the part that scrolls.
            // The 12 dp side margin is inside the scrolling area so the cards' shadows are not cut at its sides; once scrolled,
            // the text fades out at the top instead of ending in a hard line under the fields.
            Column(
                Modifier.weight(1f)
                    .then(if (bodyScroll.canScrollBackward) Modifier.fadingTopEdge(20.dp) else Modifier)
                    .verticalScroll(bodyScroll)
                    .padding(horizontal = 12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
            Column(Modifier.fillMaxWidth().glass(RoundedCornerShape(CeRadius.panel), GlassKind.Card)) {
                RichTextEditor(
                    state = rich,
                    modifier = Modifier.fillMaxWidth().heightIn(min = 240.dp)
                        .onFocusChanged { writingBody = it.isFocused },
                    placeholder = { Text(stringResource(R.string.compose_body)) },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Sentences, autoCorrectEnabled = true, keyboardType = KeyboardType.Text),
                    colors = RichTextEditorDefaults.richTextEditorColors(
                        containerColor = Color.Transparent,
                        focusedIndicatorColor = Color.Transparent,
                        unfocusedIndicatorColor = Color.Transparent,
                    ),
                )
            }
            draft.signatureHtml?.let { signature ->
                // The HTML signature, as it will look; the x leaves it out of this message.
                // The x sits in its own row above the picture, so it never covers the signature's icons.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                        Box(
                            Modifier.size(40.dp)
                                .glass(CircleShape, GlassKind.Chrome)
                                .clickable(role = Role.Button) { vm.editDraft { d -> d.copy(signatureHtml = null) } },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Filled.Close, stringResource(R.string.compose_signature_remove), Modifier.size(20.dp)) }
                    }
                    Box(Modifier.fillMaxWidth().height(170.dp).clip(com.ce.kit.ui.theme.LocalSkin.current.shape(RoundedCornerShape(CeRadius.panel)))) {
                        HtmlBody(HtmlSanitizer.page(signature, 0, ""), true, Modifier.fillMaxSize()) { }
                    }
                }
            }
            if (draft.quoteMissing) {
                // A reopened draft whose original message has since been deleted.
                Row(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(CeRadius.panel), GlassKind.Card).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.compose_quote_gone), style = MaterialTheme.typography.bodyMedium)
                }
            }
            draft.quoteHtml?.let { quote ->
                // The message being answered, as the mail it is (layout and pictures); it is added below the text when sending.
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            draft.quoteHeader,
                            Modifier.weight(1f),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Box(
                            Modifier.size(40.dp)
                                .glass(CircleShape, GlassKind.Chrome)
                                .clickable(role = Role.Button) { vm.editDraft { d -> d.copy(quoteHtml = null) } },
                            contentAlignment = Alignment.Center,
                        ) { Icon(Icons.Filled.Close, stringResource(R.string.compose_quote_remove), Modifier.size(20.dp)) }
                    }
                    Box(Modifier.fillMaxWidth().height(320.dp).clip(com.ce.kit.ui.theme.LocalSkin.current.shape(RoundedCornerShape(CeRadius.panel)))) {
                        HtmlBody(HtmlSanitizer.page(quote, 0, draft.quoteCss), draft.quoteShowImages, Modifier.fillMaxSize()) { }
                    }
                }
            }
            draft.attachments.forEach { file ->
                Row(
                    Modifier.fillMaxWidth().glass(CircleShape, GlassKind.Card).padding(start = 16.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(CemailIcons.Attachment, null, tint = MaterialTheme.colorScheme.primary)
                    Column(Modifier.weight(1f).padding(vertical = 8.dp)) {
                        Text(file.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(
                            Formatter.formatShortFileSize(context, file.size.toLong()),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    Box(
                        Modifier.size(48.dp).clip(CircleShape).clickable(role = Role.Button) { vm.detach(file) },
                        contentAlignment = Alignment.Center,
                    ) { Icon(Icons.Filled.Close, stringResource(R.string.compose_attach_remove)) }
                }
            }
            if (draft.attachmentsMissing) {
                // Attachments of a reopened draft that could not be fetched again: its earlier copy, with them, stays.
                Row(
                    Modifier.fillMaxWidth().glass(RoundedCornerShape(CeRadius.panel), GlassKind.Card).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Icon(Icons.Filled.Warning, null, tint = MaterialTheme.colorScheme.error)
                    Text(stringResource(R.string.compose_attachments_missing), style = MaterialTheme.typography.bodyMedium)
                }
            }
            if (draft.attachmentsPending) {
                Text(
                    stringResource(R.string.compose_attachments_loading),
                    Modifier.padding(horizontal = 8.dp),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            }
        }

        // Top bar: back, attach, discard, send.
        Box(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing).padding(horizontal = 12.dp)) {
            com.ce.kit.ui.CeBackHeader({ vm.closeCompose(me) }, stringResource(R.string.back), "", end = {
            GlassPill(height = com.ce.kit.ui.glass.GlassButtonSize) {
                PillIcon(CemailIcons.Attachment, stringResource(R.string.compose_attach), { picker.launch("*/*") }, width = 44.dp)
                PillIcon(Icons.Filled.Delete, stringResource(R.string.compose_discard), vm::discardDraft, width = 44.dp)
                PillIcon(
                    CemailIcons.Snooze, stringResource(R.string.compose_schedule), {
                        if (hasRecipientProblem(draft.to, draft.cc, draft.bcc)) {
                            snack.show(context, R.string.compose_recipient_problem)
                        } else {
                            scheduling = true
                        }
                    },
                    width = 44.dp,
                )
                PillIcon(
                    Icons.AutoMirrored.Filled.Send, stringResource(R.string.compose_send), {
                        if (hasRecipientProblem(draft.to, draft.cc, draft.bcc)) {
                            snack.show(context, R.string.compose_recipient_problem)
                        } else {
                            val undoSeconds = (context.applicationContext as com.cemail.app.CemailApplication).settings.state.value.undoSendSeconds
                            vm.send(me, undoMillis = undoSeconds * 1000L)
                        }
                    },
                    selected = true, width = 52.dp,
                )
            }
            })
        }

        if (scheduling) {
            ScheduleSendDialog(
                onPick = { at -> scheduling = false; vm.send(me, at = at) },
                onDismiss = { scheduling = false },
            )
        }

        // Formatting toolbar, floating over the keyboard.
        // While it fades in or out it is drawn in a layer cut to its own size, which cut away its shadow (the solid one of
        // Brutalist, the soft one of the other looks). The 12 dp margin is inside that layer, so the shadow is too; the bar
        // stays exactly where it was.
        AnimatedVisibility(
            visible = writingBody,
            modifier = Modifier.align(Alignment.BottomCenter).windowInsetsPadding(WindowInsets.safeDrawing),
            enter = fadeIn(com.ce.kit.ui.glass.glassSpring()) +
                androidx.compose.animation.scaleIn(com.ce.kit.ui.glass.bounceSpring(), initialScale = 0.9f),
            exit = fadeOut(com.ce.kit.ui.glass.glassSpring()) +
                androidx.compose.animation.scaleOut(com.ce.kit.ui.glass.glassSpring(), targetScale = 0.9f),
        ) {
            Box(Modifier.padding(12.dp)) { FormatBar(rich) }
        }
    }
}

/**
 * "From": the account the message is sent from. A tap opens the list of every connected account; nothing is typed,
 * since only those accounts can send.
 */
@Composable
private fun FromField(
    from: com.cemail.app.data.db.AccountEntity,
    accounts: List<com.cemail.app.data.db.AccountEntity>,
    onPick: (com.cemail.app.data.db.AccountEntity) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val several = accounts.size > 1
    Box {
        Row(
            Modifier
                .fillMaxWidth()
                .then(if (several) Modifier.clickable(role = Role.DropdownList) { open = true } else Modifier)
                .padding(start = 16.dp, end = 4.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // Same sizes as the "To" row below (its label and its address pills).
            Text(
                stringResource(R.string.compose_from),
                Modifier.widthIn(min = 40.dp),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                from.email,
                Modifier.weight(1f),
                style = MaterialTheme.typography.labelLarge,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
                if (several) Icon(Icons.Filled.KeyboardArrowDown, stringResource(R.string.compose_from_pick))
            }
        }
        GlassMenu(expanded = open, onDismiss = { open = false }) {
            accounts.forEach { account ->
                DropdownMenuItem(
                    leadingIcon = { AccountAvatar(account, accounts, size = 34, ring = true) },
                    text = {
                        Column {
                            val name = account.shownName()
                            Text(
                                name,
                                style = MaterialTheme.typography.bodyLarge,
                                fontWeight = if (account.id == from.id) FontWeight.Bold else FontWeight.Normal,
                            )
                            if (name != account.email) {
                                Text(
                                    account.email,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    },
                    trailingIcon = if (account.id == from.id) {
                        { Icon(Icons.Filled.Check, null, tint = MaterialTheme.colorScheme.primary) }
                    } else {
                        null
                    },
                    onClick = {
                        open = false
                        onPick(account)
                    },
                )
            }
        }
    }
}

/** Bold, italic, underline, font, lists and "clear formatting" for the text being written. */
@Composable
private fun FormatBar(rich: RichTextState) {
    var fonts by remember { mutableStateOf(false) }
    val style = rich.currentSpanStyle
    GlassPill {
        PillIcon(
            CemailIcons.Bold, stringResource(R.string.format_bold),
            { rich.toggleSpanStyle(SpanStyle(fontWeight = FontWeight.Bold)) },
            selected = style.fontWeight == FontWeight.Bold, width = 44.dp,
        )
        PillIcon(
            CemailIcons.Italic, stringResource(R.string.format_italic),
            { rich.toggleSpanStyle(SpanStyle(fontStyle = FontStyle.Italic)) },
            selected = style.fontStyle == FontStyle.Italic, width = 44.dp,
        )
        PillIcon(
            CemailIcons.Underline, stringResource(R.string.format_underline),
            { rich.toggleSpanStyle(SpanStyle(textDecoration = TextDecoration.Underline)) },
            selected = style.textDecoration?.contains(TextDecoration.Underline) == true, width = 44.dp,
        )
        Box {
            PillIcon(
                CemailIcons.Font, stringResource(R.string.format_font), { fonts = true },
                selected = style.fontFamily != null, width = 44.dp,
            )
            GlassMenu(expanded = fonts, onDismiss = { fonts = false }) {
                FONTS.forEach { (label, family) ->
                    DropdownMenuItem(
                        text = { Text(stringResource(label), fontFamily = family) },
                        onClick = {
                            fonts = false
                            rich.addSpanStyle(SpanStyle(fontFamily = family))
                        },
                    )
                }
            }
        }
        PillIcon(
            CemailIcons.ListBulleted, stringResource(R.string.format_bullets), { rich.toggleUnorderedList() },
            selected = rich.isUnorderedList, width = 44.dp,
        )
        PillIcon(
            CemailIcons.ListNumbered, stringResource(R.string.format_numbers), { rich.toggleOrderedList() },
            selected = rich.isOrderedList, width = 44.dp,
        )
        PillIcon(
            CemailIcons.ClearFormat, stringResource(R.string.format_clear),
            { rich.removeSpanStyle(rich.currentSpanStyle) }, width = 44.dp,
        )
    }
}

private val FONTS = listOf(
    R.string.font_sans to FontFamily.SansSerif,
    R.string.font_serif to FontFamily.Serif,
    R.string.font_mono to FontFamily.Monospace,
    R.string.font_cursive to FontFamily.Cursive,
)

/** Reads a file chosen with the system picker (name, type and bytes); null if it cannot be read. */
internal fun readAttachment(context: Context, uri: Uri): OutAttachment? = try {
    val resolver = context.contentResolver
    val name = resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    } ?: uri.lastPathSegment ?: "file"
    val bytes = resolver.openInputStream(uri)?.use { it.readBytes() } ?: throw java.io.IOException("empty")
    OutAttachment(name, resolver.getType(uri) ?: "application/octet-stream", bytes)
} catch (e: Exception) {
    AppLog.e("attach", "could not read the chosen file", e)
    null
}

/** "On <date>, <name> wrote:" for the message being answered. */
internal fun quoteHeaderOf(context: android.content.Context, mail: com.cemail.app.data.mail.Mail): String {
    val whenText = android.text.format.DateUtils.formatDateTime(
        context, mail.timeMillis,
        android.text.format.DateUtils.FORMAT_SHOW_DATE or android.text.format.DateUtils.FORMAT_SHOW_TIME or android.text.format.DateUtils.FORMAT_ABBREV_MONTH,
    )
    return context.getString(R.string.quote_header, whenText, mail.senderName)
}
