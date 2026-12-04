package com.caller

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.KeyboardArrowRight
import androidx.compose.material.icons.rounded.Assistant
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Devices
import androidx.compose.material.icons.rounded.HelpOutline
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Shield
import androidx.compose.material.icons.rounded.SystemUpdate
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchColors
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.caller.ui.theme.OneUi
import com.caller.ui.theme.OneUiCollapsingPage
import com.caller.ui.theme.OneUiPalette
import com.caller.ui.theme.oneUiColors

/** The pages of Settings. [MAIN] is the short list; every section has its own page. */
internal enum class SettingsPage(val title: String) {
    MAIN("Settings"),
    PERMISSIONS("Permissions"),
    ANNOUNCEMENT("Caller announcement"),
    ASSISTANT("Assistant"),
    SPAM("Spam and blocking"),
    DEVICES("Linked devices"),
    PHONES("Your other phones"),
    PC("Windows PC"),
    UPDATE("Software update"),
    HELP("Problem report");

    /** Where the back key goes; null = it leaves Settings as before. */
    val parent: SettingsPage?
        get() = when (this) {
            MAIN -> null
            PHONES, PC -> DEVICES
            else -> MAIN
        }

    /** 0 for the main list. */
    val depth: Int get() = generateSequence(parent) { it.parent }.count()
}

/** The page that asks a waiting question: pairing with a phone or this phone's new number first, then a PC; else null. */
/** The Settings page an intent asks MainActivity to open: the PC link notification opens the Windows PC page. */
internal fun settingsPageForAction(action: String?): SettingsPage? = if (action == ACTION_OPEN_PC_LINK) SettingsPage.PC else null

internal fun pageForQuestions(phone: Boolean, pc: Boolean): SettingsPage? = when {
    phone -> SettingsPage.PHONES
    pc -> SettingsPage.PC
    else -> null
}

/** One permission, special access or default-app role on the Permissions page. */
internal data class PermissionItem(
    val title: String,
    /** What it is for, in one line. */
    val purpose: String,
    /** Null: Android does not tell. */
    val isGranted: Boolean?,
    /** The word shown when it is granted: "Allowed", "Default", "Active". */
    val grantedWord: String = "Allowed",
    /** Without it calls or messages do not work; the others are the user's choice. */
    val isNeeded: Boolean = false,
    /** Can be tapped although it is granted. */
    val opensWhenGranted: Boolean = false,
    val onAsk: () -> Unit = {}
)

/** How many needed ones are missing; the rest is no alarm. */
internal fun missingPermissions(items: List<PermissionItem>): Int = items.count { it.isNeeded && it.isGranted == false }

/** The line under Permissions in the main list. */
internal fun permissionSummary(items: List<PermissionItem>): String {
    return when (val missing = missingPermissions(items)) {
        0 -> "All set"
        1 -> "1 needs attention"
        else -> "$missing need attention"
    }
}

/** The line under each entry of the main list: the state, so that a page often need not be opened. */
internal data class SettingsSummary(
    val permissions: String,
    val needsPermission: Boolean,
    val announcement: String,
    val assistant: String,
    val spam: String,
    val devices: String,
    val update: String
)

/** The short list. Permissions first: without them nothing else works. */
@Composable
internal fun SettingsMainList(summary: SettingsSummary, onOpen: (SettingsPage) -> Unit) {
    @Composable
    fun entry(page: SettingsPage, text: String, icon: ImageVector, color: Color, isAttention: Boolean = false) =
        SettingsNavRow(page.title, text, { onOpen(page) }, icon, color, isAttention)

    SettingsPageFrame(SettingsPage.MAIN, onBack = null) {
        SettingsGroup {
            entry(SettingsPage.PERMISSIONS, summary.permissions, Icons.Rounded.Security, Color(0xFF2E9E6B), summary.needsPermission)
        }
        SettingsGroup {
            entry(SettingsPage.SPAM, summary.spam, Icons.Rounded.Shield, Color(0xFFE5484D))
            SettingsDivider(afterIcon = true)
            entry(SettingsPage.ANNOUNCEMENT, summary.announcement, Icons.Rounded.RecordVoiceOver, Color(0xFFE07B1A))
            SettingsDivider(afterIcon = true)
            entry(SettingsPage.ASSISTANT, summary.assistant, Icons.Rounded.Assistant, Color(0xFF6C5CE7))
        }
        SettingsGroup { entry(SettingsPage.DEVICES, summary.devices, Icons.Rounded.Devices, OneUi.Blue) }
        SettingsGroup {
            entry(SettingsPage.UPDATE, summary.update, Icons.Rounded.SystemUpdate, Color(0xFF0B8A97))
            SettingsDivider(afterIcon = true)
            entry(SettingsPage.HELP, "See, copy or share the app's log", Icons.Rounded.HelpOutline, Color(0xFF7A869A))
        }
    }
}

/** A page: One UI's large title (small on the inner pages until pulled down), and [content] in a scrolling column. */
@Composable
internal fun SettingsPageFrame(page: SettingsPage, onBack: (() -> Unit)?, content: @Composable ColumnScope.() -> Unit) =
    SettingsPageFrame(page.title, onBack, content = content)

/** The same page for a tab of its own (Profile, Voicemail): [subtitle] under the large title, [actions] in the toolbar. */
@Composable
internal fun SettingsPageFrame(
    title: String,
    onBack: (() -> Unit)?,
    subtitle: String? = null,
    actions: @Composable RowScope.() -> Unit = {},
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = oneUiColors()
    OneUiCollapsingPage(
        title = title,
        modifier = Modifier.semantics { paneTitle = title },
        subtitle = subtitle,
        startCollapsed = onBack != null,
        actions = actions,
        navigation = onBack?.let { back ->
            {
                IconButton(onClick = back) {
                    Icon(Icons.Rounded.ArrowBack, contentDescription = "Back", tint = palette.textPrimary)
                }
            }
        }
    ) {
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 12.dp).padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
            content = content
        )
    }
}

/** Rows that belong together, in one rounded card, with an optional heading above it. */
@Composable
internal fun SettingsGroup(heading: String? = null, content: @Composable ColumnScope.() -> Unit) {
    val palette = oneUiColors()
    Column(modifier = Modifier.fillMaxWidth()) {
        if (heading != null) SettingsGroupHeading(heading)
        Column(
            modifier = Modifier.fillMaxWidth().clip(RoundedCornerShape(OneUi.CardRadius)).background(palette.card),
            content = content
        )
    }
}

/** The small grey title above a group; also used above the groups of the Recents and Contacts lists. */
@Composable
internal fun SettingsGroupHeading(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        color = oneUiColors().textSecondary,
        fontSize = 14.sp,
        fontWeight = FontWeight.SemiBold,
        modifier = modifier.padding(start = 14.dp, bottom = 6.dp, top = 4.dp).semantics { heading() }
    )
}

@Composable
internal fun SettingsDivider(afterIcon: Boolean = false) {
    Box(
        Modifier.fillMaxWidth().padding(start = if (afterIcon) 74.dp else 20.dp, end = 20.dp).height(1.dp)
            .background(oneUiColors().divider)
    )
}

/** Opens a page (or a dialog). [summary] shows the state, so that the page often need not be opened. */
@Composable
internal fun SettingsNavRow(
    title: String,
    summary: String,
    onClick: () -> Unit,
    icon: ImageVector? = null,
    iconColor: Color = OneUi.Blue,
    isAttention: Boolean = false
) {
    val palette = oneUiColors()
    Row(
        modifier = Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).heightIn(min = 72.dp)
            .padding(start = 20.dp, end = 12.dp, top = 12.dp, bottom = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (icon != null) {
            Box(Modifier.size(38.dp).clip(CircleShape).background(iconColor), contentAlignment = Alignment.Center) {
                Icon(icon, contentDescription = null, tint = Color.White, modifier = Modifier.size(21.dp))
            }
            Spacer(Modifier.width(16.dp))
        }
        Column(modifier = Modifier.weight(1f)) {
            Text(title, color = palette.textPrimary, fontSize = 17.sp)
            if (summary.isNotBlank()) Text(
                summary,
                color = if (isAttention) attentionColor(palette) else palette.textSecondary,
                fontSize = 13.sp,
                lineHeight = 18.sp,
                modifier = Modifier.padding(top = 2.dp)
            )
        }
        Icon(Icons.Rounded.KeyboardArrowRight, contentDescription = null, tint = palette.textTertiary)
    }
}

/** Red that can be read on the card: the light card needs a darker one. */
private fun attentionColor(palette: OneUiPalette): Color = if (palette === OneUi.Light) Color(0xFFC62828) else Color(0xFFFF6B64)

/** The whole row switches, not only the small switch. */
@Composable
internal fun SettingsSwitchRow(title: String, summary: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    val palette = oneUiColors()
    Row(
        modifier = Modifier.fillMaxWidth().toggleable(value = checked, role = Role.Switch, onValueChange = onChange)
            .heightIn(min = 64.dp).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 14.dp)) {
            Text(title, color = palette.textPrimary, fontSize = 17.sp)
            if (summary.isNotBlank()) Text(
                summary, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 2.dp)
            )
        }
        Switch(checked = checked, onCheckedChange = null, colors = settingsSwitchColors())
    }
}

/** The theme's own colours for "off" are almost the card's. */
@Composable
internal fun settingsSwitchColors(): SwitchColors {
    val palette = oneUiColors()
    return SwitchDefaults.colors(
        checkedTrackColor = OneUi.Blue,
        checkedThumbColor = Color.White,
        uncheckedTrackColor = palette.textTertiary,
        uncheckedThumbColor = Color.White,
        uncheckedBorderColor = palette.textTertiary
    )
}

/** A permission. Granted: it only shows so and cannot be tapped (the user's rule for Granted and Active). */
@Composable
internal fun PermissionRow(item: PermissionItem) {
    val palette = oneUiColors()
    val tap = if (item.isGranted == true && !item.opensWhenGranted) Modifier.semantics(mergeDescendants = true) {} else Modifier.clickable(role = Role.Button, onClick = item.onAsk)
    Row(
        modifier = Modifier.fillMaxWidth().then(tap).heightIn(min = 68.dp).padding(horizontal = 20.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(item.title, color = palette.textPrimary, fontSize = 17.sp)
            Text(item.purpose, color = palette.textSecondary, fontSize = 13.sp, lineHeight = 18.sp, modifier = Modifier.padding(top = 2.dp))
        }
        if (item.isGranted == true) {
            Icon(Icons.Rounded.CheckCircle, contentDescription = null, tint = OneUi.CallGreen, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(6.dp))
            Text(item.grantedWord, color = palette.textSecondary, fontSize = 13.sp)
        } else {
            Text(
                if (item.isGranted == null) "Open" else if (item.grantedWord == "Default") "Set" else "Allow",
                color = Color.White,
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color(0xFF2468D8)).padding(horizontal = 16.dp, vertical = 8.dp)
            )
        }
    }
}

/** All permissions: what needs something first, then what the user may choose, what is fine, and what Android does not tell. */
@Composable
internal fun PermissionsPage(items: List<PermissionItem>, onBack: () -> Unit) {
    SettingsPageFrame(SettingsPage.PERMISSIONS, onBack) {
        val groups = listOf(
            "Needs attention" to items.filter { it.isGranted == false && it.isNeeded },
            "You can also allow" to items.filter { it.isGranted == false && !it.isNeeded },
            "Working" to items.filter { it.isGranted == true },
            "Check these yourself" to items.filter { it.isGranted == null }
        )
        for ((heading, group) in groups) {
            if (group.isNotEmpty()) SettingsGroup(heading) {
                group.forEachIndexed { i, item ->
                    if (i > 0) SettingsDivider()
                    PermissionRow(item)
                }
            }
        }
    }
}
