package com.cemail.app.widget

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceIn
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.glance.ColorFilter
import androidx.glance.GlanceId
import androidx.glance.GlanceModifier
import androidx.glance.Image
import androidx.glance.ImageProvider
import androidx.glance.LocalSize
import androidx.glance.action.clickable
import androidx.glance.appwidget.GlanceAppWidget
import androidx.glance.appwidget.GlanceAppWidgetManager
import androidx.glance.appwidget.GlanceAppWidgetReceiver
import androidx.glance.appwidget.SizeMode
import androidx.glance.appwidget.action.actionStartActivity
import androidx.glance.appwidget.cornerRadius
import androidx.glance.appwidget.lazy.LazyColumn
import androidx.glance.appwidget.lazy.items
import androidx.glance.appwidget.provideContent
import androidx.glance.appwidget.updateAll
import androidx.glance.background
import androidx.glance.layout.Alignment
import androidx.glance.layout.Box
import androidx.glance.layout.Column
import androidx.glance.layout.Row
import androidx.glance.layout.Spacer
import androidx.glance.layout.fillMaxSize
import androidx.glance.layout.fillMaxWidth
import androidx.glance.layout.padding
import androidx.glance.layout.size
import androidx.glance.layout.width
import androidx.glance.semantics.contentDescription
import androidx.glance.semantics.semantics
import androidx.glance.text.FontWeight
import androidx.glance.text.Text
import androidx.glance.text.TextStyle
import androidx.glance.unit.ColorProvider
import com.ce.kit.widget.NARROW_WIDGET
import com.ce.kit.widget.WidgetBar
import com.ce.kit.widget.WidgetCard
import com.ce.kit.widget.WidgetColors
import com.ce.kit.widget.WidgetHeader
import com.ce.kit.widget.WidgetIconButton
import com.ce.kit.widget.WidgetMainButton
import com.ce.kit.widget.WidgetPage
import com.ce.kit.widget.WidgetTokens
import com.ce.kit.widget.widgetListEnd
import com.cemail.app.CemailApplication
import com.cemail.app.LaunchRequest
import com.cemail.app.Launches
import com.cemail.app.R
import com.cemail.app.data.AppSettings
import com.cemail.app.data.db.AccountEntity
import com.cemail.app.data.mail.MailBox
import com.cemail.app.ui.theme.AccountColor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/** The kit's widget colours plus the one of each account, as in the app. */
private class MailWidgetColors(private val settings: AppSettings) : WidgetColors(settings) {
    fun account(id: String, accounts: List<AccountEntity>): ColorProvider {
        if (accounts.size < 2) return accent
        val chosen = settings.accountLooks[id]?.color
            ?: AccountColor.automatic[accounts.indexOfFirst { it.id == id }.coerceAtLeast(0) % AccountColor.automatic.size]
        return pair(chosen.light, chosen.dark)
    }
}

private fun app(context: Context) = context.applicationContext as CemailApplication

/** Redraws every Cemail widget (after new mail, a change in the Inbox or in the look of the app). */
suspend fun updateWidgets(context: Context) {
    val manager = GlanceAppWidgetManager(context)
    if (manager.getGlanceIds(InboxWidget::class.java).isNotEmpty()) InboxWidget().updateAll(context)
    if (manager.getGlanceIds(ToolsWidget::class.java).isNotEmpty()) ToolsWidget().updateAll(context)
}

/** Widget 1: the newest messages of the Inbox (all accounts) with how many are unread, the search and a button to write. */
class InboxWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val dao = app(context).database.messages()
        val now = System.currentTimeMillis()
        val rows = withContext(Dispatchers.IO) { dao.recentInbox(now, 15) }
        val unread = withContext(Dispatchers.IO) { dao.unreadInboxCount(now) }
        val accounts = app(context).accountRepository.accounts.first()
        provideContent {
            val settings by app(context).settings.state.collectAsState()
            val colors = MailWidgetColors(settings)
            val narrow = LocalSize.current.width < NARROW_WIDGET
            fun open(request: LaunchRequest) = actionStartActivity(Launches.intent(context, request))
            WidgetPage(colors) {
                WidgetHeader(
                    title = context.getString(R.string.box_inbox),
                    subtitle = if (unread > 0) context.resources.getQuantityString(R.plurals.widget_unread, unread, unread) else null,
                    colors = colors,
                    sideSlots = 1,
                    onTitle = open(LaunchRequest.OpenBox(MailBox.INBOX)),
                    leading = if (narrow) null else { { WidgetIconButton(R.drawable.ic_action_search, context.getString(R.string.search), colors.ink, open(LaunchRequest.Search)) } },
                    trailing = { WidgetMainButton(R.drawable.ic_action_compose, context.getString(R.string.compose), colors, open(LaunchRequest.Compose())) },
                )
                if (rows.isEmpty()) {
                    Box(GlanceModifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text(context.getString(R.string.empty_title), style = TextStyle(color = colors.secondary, fontSize = WidgetTokens.bodySize))
                    }
                } else {
                    LazyColumn(GlanceModifier.fillMaxSize()) {
                        items(rows, itemId = { it.localId }) { mail ->
                            Row(
                                GlanceModifier.fillMaxWidth().padding(vertical = 5.dp).clickable(open(LaunchRequest.OpenMail(mail.accountId, mail.localId))),
                                verticalAlignment = Alignment.Top,
                            ) {
                                WidgetBar(colors.account(mail.accountId, accounts))
                                Spacer(GlanceModifier.width(10.dp))
                                Column(GlanceModifier.defaultWeight()) {
                                    Row(GlanceModifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            mail.senderName,
                                            GlanceModifier.defaultWeight(),
                                            maxLines = 1,
                                            style = TextStyle(color = colors.ink, fontSize = WidgetTokens.bodySize, fontWeight = if (mail.read) FontWeight.Normal else FontWeight.Bold),
                                        )
                                        Spacer(GlanceModifier.width(8.dp))
                                        Text(timeLabel(context, mail.timeMillis), style = TextStyle(color = colors.secondary, fontSize = WidgetTokens.smallSize), maxLines = 1)
                                    }
                                    Text(
                                        mail.subject.ifBlank { context.getString(R.string.no_subject) },
                                        maxLines = 1,
                                        style = TextStyle(color = if (mail.read) colors.secondary else colors.ink, fontSize = WidgetTokens.smallSize),
                                    )
                                }
                            }
                        }
                        widgetListEnd()
                    }
                }
            }
        }
    }
}

class InboxWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = InboxWidget()
}

/** Widget 2: buttons to write, open the Inbox (with the unread count), search and open Starred. */
class ToolsWidget : GlanceAppWidget() {
    override val sizeMode = SizeMode.Exact

    override suspend fun provideGlance(context: Context, id: GlanceId) {
        val unread = withContext(Dispatchers.IO) { app(context).database.messages().unreadInboxCount(System.currentTimeMillis()) }
        provideContent {
            val settings by app(context).settings.state.collectAsState()
            val colors = WidgetColors(settings)
            // The buttons shrink with the widget: four always fit.
            val size = minOf(LocalSize.current.width / 4 - 8.dp, LocalSize.current.height - 14.dp).coerceIn(32.dp, 48.dp)
            WidgetCard(colors) {
                Row(GlanceModifier.fillMaxSize().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Tool(context, R.drawable.ic_action_compose, R.string.compose, LaunchRequest.Compose(), colors, size, GlanceModifier.defaultWeight(), main = true)
                    Tool(context, R.drawable.ic_action_inbox, R.string.box_inbox, LaunchRequest.OpenBox(MailBox.INBOX), colors, size, GlanceModifier.defaultWeight(), badge = unread)
                    Tool(context, R.drawable.ic_action_search, R.string.search, LaunchRequest.Search, colors, size, GlanceModifier.defaultWeight())
                    Tool(context, R.drawable.ic_action_star, R.string.box_starred, LaunchRequest.OpenBox(MailBox.STARRED), colors, size, GlanceModifier.defaultWeight())
                }
            }
        }
    }
}

class ToolsWidgetReceiver : GlanceAppWidgetReceiver() {
    override val glanceAppWidget: GlanceAppWidget = ToolsWidget()
}

/** One round button; the unread count sits on the corner of its icon. */
@Composable
private fun Tool(
    context: Context,
    icon: Int,
    label: Int,
    request: LaunchRequest,
    colors: WidgetColors,
    size: Dp,
    modifier: GlanceModifier,
    main: Boolean = false,
    badge: Int = 0,
) {
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(
            GlanceModifier.size(size).clickable(actionStartActivity(Launches.intent(context, request))).semantics { contentDescription = context.getString(label) },
            contentAlignment = Alignment.Center,
        ) {
            if (main) {
                Image(ImageProvider(com.ce.kit.R.drawable.ce_widget_circle), contentDescription = null, modifier = GlanceModifier.size(size - 4.dp), colorFilter = ColorFilter.tint(colors.accent))
            }
            Image(ImageProvider(icon), contentDescription = null, modifier = GlanceModifier.size(size / 2), colorFilter = ColorFilter.tint(if (main) colors.onAccent else colors.ink))
            if (badge > 0) {
                Box(GlanceModifier.fillMaxSize(), contentAlignment = Alignment.TopEnd) {
                    Text(
                        if (badge > 99) "99+" else badge.toString(),
                        modifier = GlanceModifier.background(colors.accent).cornerRadius(8.dp).padding(horizontal = 5.dp, vertical = 1.dp),
                        style = TextStyle(color = colors.onAccent, fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

private fun timeLabel(context: Context, millis: Long): String =
    if (DateUtils.isToday(millis)) {
        DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_TIME)
    } else {
        DateUtils.formatDateTime(context, millis, DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH)
    }
