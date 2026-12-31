// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import java.util.Locale
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.appLockWindowContext
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitIconButton
import org.ramflux.designsystem.kit.KitSegmented
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.rememberAppLockCoveredNow
import org.ramflux.feature.chat.impl.R
import org.ramflux.media.StickerCatalog
import org.ramflux.media.StickerEntry
import org.ramflux.media.StickerManifest
import org.ramflux.media.StickerPack
import org.ramflux.media.StickerRecents
import org.ramflux.media.rememberStickerAsset

/**
 * Removes the software keyboard height from a shell bottom inset (typically `WindowInsets.safeDrawing`
 * bottom = `max(navigationBars, displayCutout, ime)`) so an anchored bottom tray keeps a constant
 * navigation-bar inset throughout the IME hide animation instead of double-stacking `ime + trayHeight`.
 * Preserves caller-supplied test insets when `ime` is zero.
 */
class NonImeBottomInsets(
    private val source: WindowInsets,
    private val ime: WindowInsets,
    private val navigationBars: WindowInsets
) : WindowInsets {
    override fun getLeft(density: Density, layoutDirection: LayoutDirection): Int = 0

    override fun getTop(density: Density): Int = 0

    override fun getRight(density: Density, layoutDirection: LayoutDirection): Int = 0

    override fun getBottom(density: Density): Int {
        val total = source.getBottom(density)
        if (total <= 0) return 0
        val keyboard = ime.getBottom(density)
        if (keyboard <= 0) return total
        val nav = navigationBars.getBottom(density)
        return minOf(total, maxOf(total - keyboard, nav))
    }

    override fun equals(other: Any?): Boolean =
        other is NonImeBottomInsets && source == other.source && ime == other.ime && navigationBars == other.navigationBars

    override fun hashCode(): Int = 31 * (31 * source.hashCode() + ime.hashCode()) + navigationBars.hashCode()
}

@Composable
internal fun rememberNonImeBottomInsets(source: WindowInsets): WindowInsets {
    val ime = WindowInsets.ime
    val navBars = WindowInsets.navigationBars
    return remember(source, ime, navBars) { NonImeBottomInsets(source, ime, navBars) }
}

/**
 * Bottom expression tray anchored beneath the chat composer (STICKER-MEDIA-SPEC-01 section 4):
 * - Tab 0: Curated offline Stickers (Recents + bundled packs, 4-column grid, single-tap immediate send)
 * - Tab 1: Platform Emoji picker (`androidx.emoji2.emojipicker.EmojiPickerView`) inserting into the draft
 */
@Composable
internal fun ChatExpressionTray(
    bottomInset: WindowInsets,
    onSticker: (packId: String, stickerId: String) -> Unit,
    onEmoji: (String) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    maxHeight: Dp = TRAY_HEIGHT.dp
) {
    val theme = LocalRFTheme.current
    val context = LocalContext.current
    val locale = LocalConfiguration.current.locales[0]
    val covered = LocalAppLockCovered.current
    val coveredNow = rememberAppLockCoveredNow()
    val trayBottomInset = rememberNonImeBottomInsets(bottomInset.only(WindowInsetsSides.Bottom))
    val trayHeight = minOf(TRAY_HEIGHT.dp, maxHeight)
    LaunchedEffect(covered) { if (covered) onClose() }
    BackHandler(onBack = onClose)

    val manifest = remember(context) { StickerCatalog.load(context) }
    var recents by remember(context) { mutableStateOf(StickerRecents.load(context)) }
    var selectedTab by remember { mutableIntStateOf(TAB_STICKERS) }
    var selectedPackId by remember(manifest) {
        mutableStateOf(
            if (recents.isNotEmpty()) RECENTS_TAB_ID else manifest.packs.firstOrNull()?.id.orEmpty()
        )
    }

    Column(
        modifier
            .fillMaxWidth()
            .background(theme.bg)
            .windowInsetsPadding(trayBottomInset)
            .height(trayHeight)
            .testTag("expression-tray")
    ) {
        Box(Modifier.fillMaxWidth().height(Dp.Hairline).background(theme.line))
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = (theme.gap * HALF).dp, vertical = (theme.gap * QUARTER).dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
        ) {
            KitSegmented(
                labels = listOf(
                    stringResource(R.string.chat_expression_tab_stickers),
                    stringResource(R.string.chat_expression_tab_emoji)
                ),
                selected = selectedTab,
                onSelect = { selectedTab = it },
                modifier = Modifier.weight(1f),
                tag = "expression-tray-tabs"
            )
            KitIconButton(
                "x",
                stringResource(R.string.chat_expression_close),
                onClose,
                tag = "expression-tray-close"
            )
        }
        if (selectedTab == TAB_STICKERS) {
            StickerTrayBody(
                manifest = manifest,
                recents = recents,
                selectedPackId = selectedPackId,
                locale = locale,
                onSelectPack = { selectedPackId = it },
                onPickSticker = { packId, stickerId ->
                    if (!enabled) return@StickerTrayBody
                    recents = StickerRecents.record(context, packId, stickerId)
                    onSticker(packId, stickerId)
                },
                modifier = Modifier.weight(1f).fillMaxWidth()
            )
        } else if (!covered) {
            val enabledRef = androidx.compose.runtime.rememberUpdatedState(enabled)
            AndroidView(
                factory = { viewContext ->
                    androidx.emoji2.emojipicker.EmojiPickerView(viewContext.appLockWindowContext()).apply {
                        setOnEmojiPickedListener { picked -> if (!coveredNow() && enabledRef.value) onEmoji(picked.emoji) }
                    }
                },
                modifier = Modifier.weight(1f).fillMaxWidth().testTag("expression-emoji-picker")
            )
        }
    }
}

@Composable
private fun StickerTrayBody(
    manifest: StickerManifest,
    recents: List<org.ramflux.media.StickerRef>,
    selectedPackId: String,
    locale: Locale,
    onSelectPack: (String) -> Unit,
    onPickSticker: (packId: String, stickerId: String) -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    val density = LocalDensity.current
    val packIconPx = with(density) { PACK_ICON_DECODE.dp.roundToPx() }
    val cellPx = with(density) { STICKER_CELL_DECODE.dp.roundToPx() }
    val resolvedRecents = remember(manifest, recents) {
        recents.mapNotNull { ref -> manifest.find(ref.packId, ref.stickerId) }
    }
    val activePackId = when {
        selectedPackId == RECENTS_TAB_ID && resolvedRecents.isNotEmpty() -> RECENTS_TAB_ID
        manifest.packs.any { it.id == selectedPackId } -> selectedPackId
        else -> manifest.packs.firstOrNull()?.id.orEmpty()
    }
    val items: List<Pair<StickerPack, StickerEntry>> = remember(manifest, resolvedRecents, activePackId) {
        if (activePackId == RECENTS_TAB_ID) {
            resolvedRecents
        } else {
            val pack = manifest.packs.firstOrNull { it.id == activePackId }
            pack?.stickers?.map { pack to it }.orEmpty()
        }
    }

    Column(modifier) {
        LazyRow(
            Modifier.fillMaxWidth().testTag("sticker-pack-strip"),
            contentPadding = PaddingValues(horizontal = (theme.gap * HALF).dp, vertical = (theme.gap * QUARTER).dp),
            horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (resolvedRecents.isNotEmpty()) {
                item(key = RECENTS_TAB_ID) {
                    PackChip(
                        label = stringResource(R.string.chat_stickers_recents),
                        selected = activePackId == RECENTS_TAB_ID,
                        onClick = { onSelectPack(RECENTS_TAB_ID) },
                        tag = "sticker-pack-recents"
                    ) {
                        KitIcon(
                            "clock-3",
                            PACK_GLYPH_SIZE,
                            if (activePackId == RECENTS_TAB_ID) theme.text else theme.secondary
                        )
                    }
                }
            }
            items(manifest.packs, key = { it.id }) { pack ->
                val isSelected = activePackId == pack.id
                val iconBitmap = rememberStickerAsset(pack.iconSticker?.thumbAssetPath(), packIconPx)
                PackChip(
                    label = pack.localizedName(locale),
                    selected = isSelected,
                    onClick = { onSelectPack(pack.id) },
                    tag = "sticker-pack-" + pack.id
                ) {
                    if (iconBitmap != null) {
                        Image(
                            iconBitmap,
                            null,
                            Modifier.size(PACK_ICON_SIZE.dp),
                            contentScale = ContentScale.Fit
                        )
                    } else {
                        KitIcon("smile-plus", PACK_GLYPH_SIZE, if (isSelected) theme.text else theme.secondary)
                    }
                }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(STICKER_COLUMNS),
            modifier = Modifier.weight(1f).fillMaxWidth().testTag("sticker-grid"),
            contentPadding = PaddingValues(
                horizontal = (theme.gap * HALF).dp,
                vertical = (theme.gap * QUARTER).dp
            ),
            horizontalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp),
            verticalArrangement = Arrangement.spacedBy((theme.gap * HALF).dp)
        ) {
            items(items, key = { (pack, entry) -> pack.id + "/" + entry.id }) { (pack, entry) ->
                val label = entry.localizedLabel(locale)
                val bitmap = rememberStickerAsset(entry.thumbAssetPath(), cellPx)
                Box(
                    Modifier
                        .aspectRatio(1f)
                        .clip(RoundedCornerShape(theme.radius_md.dp))
                        .background(Color.Transparent)
                        .clickable(role = Role.Button, onClickLabel = label) { onPickSticker(pack.id, entry.id) }
                        .semantics { contentDescription = label }
                        .padding((theme.gap * QUARTER).dp)
                        .testTag("sticker-" + pack.id + "-" + entry.id),
                    contentAlignment = Alignment.Center
                ) {
                    if (bitmap != null) {
                        Image(bitmap, null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
                    }
                }
            }
        }
    }
}

@Composable
private fun PackChip(label: String, selected: Boolean, onClick: () -> Unit, tag: String, icon: @Composable () -> Unit) {
    val theme = LocalRFTheme.current
    val shape = RoundedCornerShape(theme.radius_chip.dp)
    // A selected category is the selected tint with a strong hairline, never an ink outline (A10).
    val borderColor = if (selected) theme.line_strong else Color.Transparent
    val bgColor = if (selected) theme.selected else theme.surface
    Row(
        Modifier
            .clip(shape)
            .background(bgColor)
            .border(PACK_BORDER.dp, borderColor, shape)
            .clickable(role = Role.Tab, onClick = onClick)
            .semantics { this.selected = selected }
            .padding(horizontal = (theme.gap * PACK_PAD_H).dp, vertical = (theme.gap * PACK_PAD_V).dp)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy((theme.gap * PACK_GAP).dp)
    ) {
        icon()
        KitText(
            label,
            style = kitStyle(
                theme.size_mobile_caption,
                if (selected) FontWeight.SemiBold else FontWeight.Medium,
                if (selected) theme.text else theme.secondary,
                PACK_LINE_HEIGHT
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

private const val TAB_STICKERS = 0
private const val RECENTS_TAB_ID = "recents"
private const val STICKER_COLUMNS = 4
private const val TRAY_HEIGHT = 292f
private const val PACK_ICON_SIZE = 20f
private const val PACK_ICON_DECODE = 48f
private const val PACK_GLYPH_SIZE = 16f
private const val STICKER_CELL_DECODE = 144f
private const val PACK_BORDER = 0.75f
private const val PACK_PAD_H = 0.625f
private const val PACK_PAD_V = 0.375f
private const val PACK_GAP = 0.375f
private const val PACK_LINE_HEIGHT = 1.3f
private const val HALF = 0.5f
private const val QUARTER = 0.25f
