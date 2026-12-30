package com.chmouel.chouterm

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri

private const val linkChainIcon =
    "M10 13A5 5 0 0 0 17.54 13.54L20.54 10.54A5 5 0 0 0 13.47 3.47L11.75 5.18 " +
        "M14 11A5 5 0 0 0 6.46 10.46L3.46 13.46A5 5 0 0 0 10.53 20.53L12.24 18.82"
private const val chevronDownIcon = "M7 10L12 15L17 10"
private val badgeAmber = Color(0xFFF3E28A)
private val badgeDarkInk = Color(0xFF1A1A1F)

@Composable
internal fun HintsPanel(
    model: TerminalModel,
    view: TerminalView,
    hints: HintsSession,
    accent: Color,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val dark = colors.surfaceContainer.luminance() < .5f
    val accentInk = if (dark) accent else Color.Black.copy(alpha = .45f).compositeOver(accent)
    val mono = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_regular, FontWeight.Normal)) }
    val monoBold = remember { FontFamily(Font(R.font.jetbrains_mono_nerd_bold, FontWeight.Bold)) }

    val matches = hints.matches
    val selected = hints.selectedMatches
    val singleLink = selected.singleOrNull()?.takeIf { it.kind == HintKind.Link }
    val withLocation = remember(selected) { selected.filter { it.pathOnly != null } }

    fun cancel() = view.closeHints(restore = true)

    fun copySelected() {
        if (selected.isEmpty()) return
        val text = formatHintCopy(selected, hints.pathOnlyIds)
        if (text.toByteArray().size > TerminalActions.MAX_BYTES) {
            Toast.makeText(context, "Selection too large", Toast.LENGTH_SHORT).show()
            return
        }
        context.getSystemService(ClipboardManager::class.java)
            .setPrimaryClip(ClipData.newPlainText("ChouTerm", text))
        val message = when {
            singleLink != null -> "Link copied"
            selected.size == 1 -> "Copied"
            else -> "${selected.size} items copied"
        }
        Toast.makeText(context, message, Toast.LENGTH_SHORT).show()
        cancel()
    }

    fun insertSelected() {
        view.insertHints(model)
    }

    BackHandler(onBack = ::cancel)

    val shape = RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp)
    val borderTint = accent.copy(alpha = if (dark) .26f else .36f)
        .compositeOver(colors.outlineVariant.copy(alpha = .65f))

    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = shape,
        color = colors.surfaceContainer,
        tonalElevation = 3.dp,
        shadowElevation = 6.dp,
        border = BorderStroke(1.dp, borderTint),
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .padding(start = 14.dp, end = 6.dp, top = 4.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                KeyIcon(keyIcon("hints")!!, null, 20.dp, accentInk)
                Text(
                    "Hints",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.onSurface,
                )
                Box {
                    var menuOpen by remember { mutableStateOf(false) }
                    Box(
                        Modifier
                            .heightIn(min = 48.dp)
                            .clip(CircleShape)
                            .clickable { menuOpen = true }
                            .semantics {
                                role = Role.DropdownList
                                contentDescription = "Hint category, ${hints.category.label}"
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Row(
                            Modifier
                                .background(colors.surfaceContainerHighest, CircleShape)
                                .border(1.dp, colors.outlineVariant.copy(alpha = .7f), CircleShape)
                                .padding(horizontal = 12.dp, vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                hints.category.label,
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Medium,
                                color = colors.onSurface,
                            )
                            KeyIcon(chevronDownIcon, null, 14.dp, colors.onSurfaceVariant)
                        }
                    }
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        for (cat in HintCategory.entries) {
                            val active = cat == hints.category
                            val count = hints.countFor(cat)
                            DropdownMenuItem(
                                text = {
                                    Text(
                                        cat.label,
                                        fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
                                    )
                                },
                                leadingIcon = if (active) {
                                    { Glyph(R.drawable.ic_check, null, Modifier.size(18.dp)) }
                                } else null,
                                trailingIcon = {
                                    Text(
                                        count.toString(),
                                        style = MaterialTheme.typography.labelMedium,
                                        color = colors.onSurfaceVariant,
                                    )
                                },
                                onClick = {
                                    menuOpen = false
                                    hints.selectCategory(cat)
                                    view.invalidate()
                                    view.requestFocus()
                                },
                            )
                        }
                    }
                }
                if (hints.typedPrefix.isNotEmpty()) {
                    Box(
                        Modifier
                            .background(badgeAmber, RoundedCornerShape(6.dp))
                            .padding(horizontal = 8.dp, vertical = 3.dp)
                            .semantics { contentDescription = "Typed label prefix ${hints.typedPrefix}" },
                    ) {
                        Text(
                            "${hints.typedPrefix}…",
                            fontFamily = monoBold,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Bold,
                            color = badgeDarkInk,
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                IconButton(onClick = ::cancel, modifier = Modifier.size(48.dp)) {
                    Glyph(R.drawable.ic_close, "Close hints")
                }
            }

            if (singleLink != null) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(end = 8.dp)
                        .background(colors.surfaceContainerHigh, RoundedCornerShape(10.dp))
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    KeyIcon(linkChainIcon, null, 18.dp, accentInk)
                    Text(
                        preview(singleLink.target, 200),
                        fontFamily = mono,
                        style = MaterialTheme.typography.bodySmall,
                        color = colors.onSurface,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                }
            } else if (withLocation.isNotEmpty()) {
                val singleLoc = withLocation.singleOrNull()
                val compactInline = singleLoc != null && singleLoc.text.length <= 28
                val fullLabel = if (compactInline) singleLoc.text else "With line"
                val bareLabel = if (compactInline) singleLoc.pathOnly!! else "Path only"
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(end = 8.dp)
                        .horizontalScroll(rememberScrollState()),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = !hints.usePathOnly,
                        onClick = {
                            hints.usePathOnly = false
                            view.requestFocus()
                        },
                        label = {
                            Text(
                                fullLabel,
                                fontFamily = if (compactInline) mono else null,
                                maxLines = 1,
                            )
                        },
                    )
                    FilterChip(
                        selected = hints.usePathOnly,
                        onClick = {
                            hints.usePathOnly = true
                            view.requestFocus()
                        },
                        label = {
                            Text(
                                bareLabel,
                                fontFamily = if (compactInline) mono else null,
                                maxLines = 1,
                            )
                        },
                    )
                }
            }

            if (singleLink != null) {
                val openAddress = remember(singleLink.target) {
                    webLink(singleLink.target)?.takeIf { singleLink.target.length <= 512 }
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = ::copySelected,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("Copy", maxLines = 1)
                    }
                    OutlinedButton(
                        onClick = ::insertSelected,
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("Insert", maxLines = 1)
                    }
                    Button(
                        onClick = {
                            val address = openAddress ?: return@Button
                            cancel()
                            try {
                                context.startActivity(
                                    Intent(Intent.ACTION_VIEW, address.toUri().normalizeScheme())
                                        .addCategory(Intent.CATEGORY_BROWSABLE),
                                )
                            } catch (_: ActivityNotFoundException) {
                                Toast.makeText(context, "No browser available", Toast.LENGTH_SHORT).show()
                            }
                        },
                        enabled = openAddress != null,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accent,
                            contentColor = badgeDarkInk,
                        ),
                        modifier = Modifier.weight(1f).heightIn(min = 48.dp),
                    ) {
                        Text("Open", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            } else {
                val statusText = when {
                    matches.isEmpty() -> "No matches on screen"
                    selected.isEmpty() -> "Tap matches or type label"
                    else -> "${selected.size} selected"
                }
                Row(
                    Modifier
                        .fillMaxWidth()
                        .padding(end = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        statusText,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected.isNotEmpty()) FontWeight.Medium else FontWeight.Normal,
                        color = if (selected.isNotEmpty()) colors.onSurface else colors.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedButton(
                        onClick = ::copySelected,
                        enabled = selected.isNotEmpty(),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Copy", maxLines = 1)
                    }
                    Button(
                        onClick = ::insertSelected,
                        enabled = selected.isNotEmpty(),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = accent,
                            contentColor = badgeDarkInk,
                        ),
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) {
                        Text("Insert", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
    }
}
