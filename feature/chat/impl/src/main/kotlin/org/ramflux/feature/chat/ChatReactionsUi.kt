// SPDX-License-Identifier: AGPL-3.0-or-later
// Copyright (c) 2026 Sylvode LLC

package org.ramflux.feature.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import java.util.Locale
import org.ramflux.data.ChatReaction
import org.ramflux.designsystem.Bidi
import org.ramflux.designsystem.LocalAppLockCovered
import org.ramflux.designsystem.LocalRFTheme
import org.ramflux.designsystem.UntrustedKind
import org.ramflux.designsystem.kit.KitAiMarker
import org.ramflux.designsystem.kit.KitAvatar
import org.ramflux.designsystem.kit.KitAvatarKind
import org.ramflux.designsystem.kit.KitButton
import org.ramflux.designsystem.kit.KitButtonKind
import org.ramflux.designsystem.kit.KitButtonSize
import org.ramflux.designsystem.kit.KitEmpty
import org.ramflux.designsystem.kit.KitIcon
import org.ramflux.designsystem.kit.KitModalSheet
import org.ramflux.designsystem.kit.KitSearchField
import org.ramflux.designsystem.kit.KitText
import org.ramflux.designsystem.kit.UntrustedText
import org.ramflux.designsystem.kit.kitStyle
import org.ramflux.designsystem.rememberAppLockCoveredNow
import org.ramflux.feature.chat.impl.R

private fun decodeCodePoints(hexSeq: String): String {
    val parts = hexSeq.split('-')
    val points = IntArray(parts.size) { idx -> parts[idx].toInt(16) }
    return String(points, 0, points.size)
}

/**
 * Canonical 7 default quick-reaction emojis (`WA-TG-REACTION-BAR-SPEC-01`):
 * thumbs-up, red heart, tears of joy, open-mouth surprise, crying, folded hands, party popper.
 */
internal val CHAT_QUICK_REACTIONS: List<String> = listOf(
    "1f44d",
    "2764-fe0f",
    "1f602",
    "1f62e",
    "1f622",
    "1f64f",
    "1f389"
).map(::decodeCodePoints)

internal enum class EmojiCategory(val id: String, val labelRes: Int) {
    RECENTS("recents", R.string.chat_emoji_cat_recents),
    SMILEYS("smileys", R.string.chat_emoji_cat_smileys),
    GESTURES("gestures", R.string.chat_emoji_cat_gestures),
    HEARTS("hearts", R.string.chat_emoji_cat_hearts),
    NATURE("nature", R.string.chat_emoji_cat_nature),
    FOOD("food", R.string.chat_emoji_cat_food),
    ACTIVITIES("activities", R.string.chat_emoji_cat_activities),
    OBJECTS("objects", R.string.chat_emoji_cat_objects),
    FLAGS("flags", R.string.chat_emoji_cat_flags)
}

@Immutable
internal data class EmojiCatalogEntry(
    val glyph: String,
    val category: EmojiCategory,
    val keywords: List<String>
)

private fun parseCategoryEntries(category: EmojiCategory, specs: List<String>): List<EmojiCatalogEntry> = specs.map { raw ->
    val colon = raw.indexOf(':')
    val hex = if (colon >= 0) raw.substring(0, colon) else raw
    val words = if (colon >= 0) raw.substring(colon + 1).split('_').filter { it.isNotEmpty() } else emptyList()
    EmojiCatalogEntry(
        glyph = decodeCodePoints(hex),
        category = category,
        keywords = words
    )
}

internal val CHAT_EMOJI_CATALOG: List<EmojiCatalogEntry> by lazy {
    buildList {
        addAll(
            parseCategoryEntries(
                EmojiCategory.SMILEYS,
                listOf(
                    "1f600:grinning_smile_happy",
                    "1f603:smiley_happy_open",
                    "1f604:smile_laugh_happy",
                    "1f601:grin_beam_happy",
                    "1f606:laughing_satisfied_haha",
                    "1f605:sweat_smile_relief",
                    "1f923:rofl_rolling_laugh_lol",
                    "1f602:joy_tears_laugh_lol",
                    "1f642:slight_smile",
                    "1f643:upside_down_silly",
                    "1fae0:melting_hot_embarrassed",
                    "1f609:wink",
                    "1f60a:blush_warm_happy",
                    "1f607:innocent_angel_halo",
                    "1f970:smiling_hearts_adore_love",
                    "1f60d:heart_eyes_love",
                    "1f929:star_struck_excited_wow",
                    "1f618:kiss_blow_love",
                    "1f60b:yum_delicious",
                    "1f61c:winking_tongue_playful",
                    "1f92a:zany_crazy",
                    "1f911:money_rich",
                    "1f917:hug_warm",
                    "1f92d:giggle_hand_over_mouth",
                    "1fae2:open_eyes_gasp_shock",
                    "1fae3:peeking_shy",
                    "1f92b:shush_quiet_secret",
                    "1f914:thinking_hmm_ponder",
                    "1fae1:salute_respect_yes_sir",
                    "1f910:zipper_lips_sealed",
                    "1f928:raised_eyebrow_skeptical",
                    "1f610:neutral_meh",
                    "1f611:expressionless",
                    "1f636:no_mouth_silent",
                    "1fae5:dotted_line_invisible",
                    "1f60f:smirk",
                    "1f612:unamused",
                    "1f644:eye_roll",
                    "1f62c:grimacing_awkward",
                    "1f62e-200d-1f4a8:exhale_sigh_relief",
                    "1f60c:relieved_calm",
                    "1f614:pensive_sad",
                    "1f62a:sleepy",
                    "1f634:sleeping_zzz",
                    "1f637:mask_sick",
                    "1f912:thermometer_fever",
                    "1f922:nauseated",
                    "1f975:hot_sweating",
                    "1f976:cold_freezing",
                    "1f974:woozy_dizzy",
                    "1f92f:exploding_mind_blown_shock",
                    "1f920:cowboy",
                    "1f973:partying_celebrate_birthday",
                    "1f978:disguise_glasses",
                    "1f60e:sunglasses_cool",
                    "1f913:nerd_glasses",
                    "1f9d0:monocle_inspect",
                    "1f615:confused",
                    "1fae4:diagonal_mouth_unsure",
                    "1f61f:worried",
                    "1f641:slight_frown",
                    "2639-fe0f:frown_sad",
                    "1f62e:open_mouth_wow_surprised",
                    "1f62f:hushed",
                    "1f632:astonished_shocked",
                    "1f633:flushed_embarrassed",
                    "1f97a:pleading_puppy_eyes",
                    "1f979:holding_back_tears_touched",
                    "1f626:frowning_open",
                    "1f628:fearful_scared",
                    "1f630:anxious_cold_sweat",
                    "1f625:sad_relieved",
                    "1f622:cry_tear_sad",
                    "1f62d:sob_crying_loud",
                    "1f631:scream_omg_fear",
                    "1f616:confounded",
                    "1f623:persevere",
                    "1f61e:disappointed",
                    "1f624:triumph_steam",
                    "1f621:rage_angry_mad",
                    "1f620:angry",
                    "1f92c:cursing_symbols_angry",
                    "1f480:skull_dead",
                    "1f47b:ghost_boo",
                    "1f47d:alien_ufo",
                    "1f916:robot_bot_ai",
                    "1f468-200d-1f4bb:technologist_developer_coder"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.GESTURES,
                listOf(
                    "1f44d:thumbsup_yes_ok_like_approve",
                    "1f44d-1f3fd:thumbsup_medium_skin_like",
                    "1f44e:thumbsdown_no_dislike",
                    "1f44f:clap_applause_bravo",
                    "1f64c:raised_hands_hooray_praise",
                    "1faf6:heart_hands_love_thanks",
                    "1f450:open_hands",
                    "1f932:palms_up",
                    "1f91d:handshake_deal_agree",
                    "1f64f:pray_thanks_please_namaste",
                    "270d-fe0f:writing_hand_note",
                    "1f44b:wave_hello_bye",
                    "1f91a:raised_back_hand",
                    "1f590-fe0f:hand_splayed",
                    "270b:raised_hand_stop",
                    "1f596:vulcan_spock",
                    "1faf0:hand_with_index_thumb",
                    "1f90c:pinched_fingers_chef",
                    "1f44c:ok_hand_perfect",
                    "270c-fe0f:victory_peace",
                    "1f91e:crossed_fingers_luck",
                    "1f91f:love_you_gesture",
                    "1f918:rock_on_horns",
                    "1f919:call_me_shaka",
                    "1f448:point_left",
                    "1f449:point_right",
                    "1f446:point_up_back",
                    "1f447:point_down",
                    "261d-fe0f:index_up_one",
                    "1faf5:index_pointing_at_viewer",
                    "1f4aa:muscle_strong_flex",
                    "1f9be:mechanical_arm",
                    "1f440:eyes_look_watching_seen",
                    "1f441-fe0f:eye_single",
                    "1f9e0:brain_smart_mind"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.HEARTS,
                listOf(
                    "2764-fe0f:red_heart_love",
                    "1fa77:pink_heart_love",
                    "1f9e1:orange_heart",
                    "1f49b:yellow_heart",
                    "1f49a:green_heart",
                    "1f499:blue_heart",
                    "1fa75:light_blue_heart",
                    "1f49c:purple_heart",
                    "1f90e:brown_heart",
                    "1f5a4:black_heart",
                    "1fa76:grey_heart",
                    "1f90d:white_heart",
                    "1f494:broken_heart",
                    "2764-fe0f-200d-1f525:heart_on_fire_passion",
                    "2764-fe0f-200d-1fa79:mending_heart",
                    "1f495:two_hearts",
                    "1f496:sparkling_heart",
                    "1f497:growing_heart",
                    "1f498:cupid_heart_arrow",
                    "1f49d:heart_ribbon",
                    "1f4af:hundred_100_perfect_score",
                    "1f525:fire_flame_lit_hot",
                    "2728:sparkles_magic_clean_new",
                    "1f4a5:boom_collision_bang",
                    "1f4ab:dizzy_star",
                    "1f4ac:speech_balloon_chat",
                    "1f4ad:thought_balloon",
                    "2705:check_mark_done_yes_green",
                    "2611-fe0f:ballot_check_box",
                    "274c:cross_mark_no_error",
                    "2757:exclamation_important_alert",
                    "2753:question_help",
                    "26a1:zap_lightning_fast_bolt",
                    "1f4a4:zzz_sleep",
                    "1f3b5:musical_note",
                    "267b-fe0f:recycle",
                    "26a0-fe0f:warning_caution"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.NATURE,
                listOf(
                    "1f436:dog_puppy",
                    "1f431:cat_kitty",
                    "1f42d:mouse",
                    "1f430:rabbit_bunny",
                    "1f98a:fox",
                    "1f43b:bear",
                    "1f43c:panda",
                    "1f428:koala",
                    "1f42f:tiger",
                    "1f981:lion",
                    "1f438:frog",
                    "1f435:monkey",
                    "1f648:see_no_evil_monkey",
                    "1f649:hear_no_evil_monkey",
                    "1f64a:speak_no_evil_monkey",
                    "1f427:penguin",
                    "1f985:eagle",
                    "1f989:owl",
                    "1f98b:butterfly",
                    "1f41d:bee_honeybee",
                    "1f422:turtle",
                    "1f419:octopus",
                    "1f42c:dolphin",
                    "1f433:whale",
                    "1f984:unicorn",
                    "1f338:cherry_blossom_flower",
                    "1f339:rose_flower",
                    "1f33b:sunflower",
                    "1f340:four_leaf_clover_luck",
                    "1f332:evergreen_tree",
                    "1f308:rainbow",
                    "2600-fe0f:sun_sunny",
                    "1f319:crescent_moon_night",
                    "2b50:star_gold",
                    "1f31f:glowing_star",
                    "2744-fe0f:snowflake_snow"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.FOOD,
                listOf(
                    "1f34e:red_apple",
                    "1f34c:banana",
                    "1f353:strawberry",
                    "1f352:cherries",
                    "1f351:peach",
                    "1f951:avocado",
                    "1f355:pizza",
                    "1f354:hamburger_burger",
                    "1f35f:fries",
                    "1f32e:taco",
                    "1f363:sushi",
                    "1f35c:ramen_noodles",
                    "1f950:croissant",
                    "1f382:birthday_cake",
                    "1f370:shortcake_dessert",
                    "1f369:doughnut_donut",
                    "1f36a:cookie",
                    "1f36b:chocolate",
                    "1f37f:popcorn",
                    "2615:coffee_tea_hot_cafe",
                    "1f9cb:bubble_tea_boba",
                    "1f37a:beer_mug",
                    "1f37b:cheers_clinking_beers",
                    "1f942:champagne_toast_cheers",
                    "1f377:wine_glass"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.ACTIVITIES,
                listOf(
                    "1f389:tada_party_celebrate_congrats",
                    "1f38a:confetti_ball_celebrate",
                    "1f388:balloon",
                    "1f381:gift_present",
                    "1f3c6:trophy_winner_champion",
                    "1f947:first_place_gold_medal",
                    "1f3af:dart_bullseye_target",
                    "1f3ae:video_game_controller",
                    "1f3b2:game_die_dice",
                    "1f9e9:puzzle_piece",
                    "1f3a8:art_palette_design",
                    "1f3ac:clapper_movie_film",
                    "1f3a4:microphone_sing",
                    "1f3a7:headphones_music",
                    "1f3b8:guitar",
                    "26bd:soccer_football",
                    "1f3c0:basketball",
                    "1f3be:tennis",
                    "1f3c8:american_football",
                    "26be:baseball",
                    "1f3d3:ping_pong_table_tennis",
                    "1f6b4:biking_cycling"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.OBJECTS,
                listOf(
                    "1f680:rocket_launch_ship_fast",
                    "2708-fe0f:airplane_flight_travel",
                    "1f697:car_automobile",
                    "1f3e0:house_home",
                    "1f30d:earth_globe_world",
                    "1f4a1:bulb_idea_light",
                    "1f4bb:laptop_computer_code",
                    "1f4f1:mobile_phone",
                    "2328-fe0f:keyboard",
                    "1f4f7:camera_photo",
                    "1f50d:magnifying_glass_search",
                    "1f512:lock_secure_encrypted",
                    "1f511:key_secret",
                    "1f6e1-fe0f:shield_security_protect",
                    "1f4dd:memo_note_notepad_write",
                    "1f4cc:pushpin_pin",
                    "1f4ce:paperclip_attachment",
                    "1f4c4:page_document_pdf_file",
                    "1f4c1:file_folder",
                    "1f4da:books_study",
                    "1f516:bookmark_save",
                    "1f4e6:package_box_ship",
                    "1f4b0:money_bag",
                    "1f48e:gem_diamond",
                    "23f0:alarm_clock_time",
                    "23f3:hourglass_waiting",
                    "1f527:wrench_tool_fix",
                    "1f9f2:magnet",
                    "1f9ea:test_tube_experiment"
                )
            )
        )
        addAll(
            parseCategoryEntries(
                EmojiCategory.FLAGS,
                listOf(
                    "1f3c1:chequered_flag_finish",
                    "1f6a9:triangular_flag_milestone",
                    "1f3f3-fe0f:white_flag",
                    "1f3f4:black_flag",
                    "1f1fa-1f1f8:usa_united_states_flag",
                    "1f1ec-1f1e7:uk_united_kingdom_flag",
                    "1f1ea-1f1fa:eu_europe_flag",
                    "1f1e8-1f1f3:china_cn_flag",
                    "1f1ef-1f1f5:japan_jp_flag",
                    "1f1f0-1f1f7:korea_kr_flag",
                    "1f1ea-1f1f8:spain_es_flag",
                    "1f1eb-1f1f7:france_fr_flag",
                    "1f1e9-1f1ea:germany_de_flag",
                    "1f1ec-1f1ea:georgia_ge_tbilisi_flag",
                    "1f1e8-1f1e6:canada_ca_flag",
                    "1f1e7-1f1f7:brazil_br_flag"
                )
            )
        )
    }
}

internal object SessionRecentReactions {
    private val items = mutableStateListOf<String>()
    private const val MAX_RECENTS = 24

    val current: List<String> get() = items

    fun record(token: String) {
        if (!ChatReaction.accepts(token)) return
        items.remove(token)
        items.add(0, token)
        while (items.size > MAX_RECENTS) {
            items.removeAt(items.lastIndex)
        }
    }
}

/**
 * WhatsApp / Telegram-style fully-rounded stadium floating quick-reaction bar (`WA-TG-REACTION-BAR-SPEC-01`):
 * displays the 7 default quick emojis (plus any custom `mine` emoji on the target message), highlights active
 * `mine` reactions, and ends with a circular `+` button opening the full searchable Emoji Picker sheet.
 */
@Composable
internal fun ChatFloatingReactionPill(
    existingReactions: List<ReactionCount>,
    onPickEmoji: (String) -> Unit,
    onOpenPicker: () -> Unit,
    modifier: Modifier = Modifier
) {
    val theme = LocalRFTheme.current
    val mineTokens = remember(existingReactions) {
        existingReactions.filter { it.mine }.mapTo(LinkedHashSet()) { it.token }
    }
    val shownEmojis = remember(mineTokens) {
        val extras = mineTokens.filter { it !in CHAT_QUICK_REACTIONS && ChatReaction.accepts(it) }
        CHAT_QUICK_REACTIONS + extras
    }
    val moreLabel = stringResource(R.string.chat_react_more)
    val pillShape = RoundedCornerShape(theme.radius_full.dp)
    Row(
        modifier
            .heightIn(min = FLOATING_PILL_HEIGHT.dp)
            .shadow((theme.gap * FLOATING_PILL_SHADOW_SCALE).dp, pillShape, clip = false)
            .clip(pillShape)
            .background(theme.overlay, pillShape)
            .border(Dp.Hairline, theme.overlay_border, pillShape)
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = (theme.gap * FLOATING_PILL_H_PAD_SCALE).dp, vertical = (theme.gap * FLOATING_PILL_V_PAD_SCALE).dp)
            .testTag("message-reactions"),
        horizontalArrangement = Arrangement.spacedBy((theme.gap * FLOATING_PILL_GAP_SCALE).dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        shownEmojis.forEachIndexed { index, glyph ->
            val isMine = glyph in mineTokens
            val label = stringResource(R.string.chat_react_with, glyph)
            Box(
                Modifier
                    .size(FLOATING_CELL_SIZE.dp)
                    .clip(CircleShape)
                    .background(if (isMine) theme.selected else androidx.compose.ui.graphics.Color.Transparent, CircleShape)
                    .then(
                        if (isMine) {
                            Modifier.border(Dp.Hairline, theme.primary, CircleShape)
                        } else {
                            Modifier
                        }
                    )
                    .semantics {
                        role = Role.Button
                        contentDescription = label
                        selected = isMine
                    }
                    .clickable {
                        SessionRecentReactions.record(glyph)
                        onPickEmoji(glyph)
                    }
                    .testTag("quick-reaction-" + index),
                contentAlignment = Alignment.Center
            ) {
                KitText(
                    glyph,
                    style = kitStyle(FLOATING_EMOJI_FONT_SIZE, FontWeight.Normal, theme.text, FLOATING_EMOJI_LINE)
                )
            }
        }
        Box(
            Modifier
                .size(FLOATING_PLUS_SIZE.dp)
                .clip(CircleShape)
                .background(theme.surface, CircleShape)
                .border(Dp.Hairline, theme.line, CircleShape)
                .semantics {
                    role = Role.Button
                    contentDescription = moreLabel
                }
                .clickable(onClick = onOpenPicker)
                .testTag("message-reactions-more"),
            contentAlignment = Alignment.Center
        ) {
            KitIcon("plus", FLOATING_PLUS_ICON, theme.secondary)
        }
    }
}

/**
 * Multi-category searchable Unicode Emoji Picker modal bottom sheet opened from `+` on the Floating Reaction Pill.
 * Supports category tabs, instant keyword search, recent emojis, and direct single-grapheme Unicode input so any
 * valid emoji accepted by Core (`ChatReaction.accepts`) can be selected.
 */
@Composable
internal fun ChatEmojiPickerSheet(
    existingReactions: List<ReactionCount>,
    bottomInset: WindowInsets,
    onPick: (String) -> Unit,
    onClose: () -> Unit
) {
    val theme = LocalRFTheme.current
    val covered = LocalAppLockCovered.current
    val coveredNow = rememberAppLockCoveredNow()
    LaunchedEffect(covered) {
        if (covered) onClose()
    }
    var query by rememberSaveable { mutableStateOf("") }
    val recents = SessionRecentReactions.current
    val categories = remember(recents.isNotEmpty()) {
        if (recents.isNotEmpty()) {
            EmojiCategory.entries
        } else {
            EmojiCategory.entries.filter { it != EmojiCategory.RECENTS }
        }
    }
    var selectedCategory by rememberSaveable { mutableStateOf(EmojiCategory.SMILEYS.id) }
    val activeCategory = categories.firstOrNull { it.id == selectedCategory } ?: EmojiCategory.SMILEYS
    val mineTokens = remember(existingReactions) {
        existingReactions.filter { it.mine }.mapTo(HashSet()) { it.token }
    }
    val trimmedQuery = query.trim()
    val filteredEmojis = remember(trimmedQuery, activeCategory, recents) {
        if (trimmedQuery.isNotEmpty()) {
            val needle = trimmedQuery.lowercase(Locale.ROOT)
            val catalogMatches = CHAT_EMOJI_CATALOG
                .filter { entry ->
                    entry.glyph.contains(trimmedQuery) ||
                        entry.keywords.any { kw -> kw.contains(needle) }
                }
                .map { it.glyph }
            val directCustom = if (ChatReaction.accepts(trimmedQuery) && trimmedQuery !in catalogMatches) {
                listOf(trimmedQuery)
            } else {
                emptyList()
            }
            (directCustom + catalogMatches).distinct()
        } else if (activeCategory == EmojiCategory.RECENTS) {
            recents.toList()
        } else {
            CHAT_EMOJI_CATALOG.filter { it.category == activeCategory }.map { it.glyph }
        }
    }

    KitModalSheet(
        onDismissRequest = onClose,
        tag = "emoji-picker",
        title = stringResource(R.string.chat_react_more)
    ) {
        Column(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(bottomInset.only(WindowInsetsSides.Bottom)),
            verticalArrangement = Arrangement.spacedBy((theme.gap * PICKER_SECTION_GAP_SCALE).dp)
        ) {
            KitSearchField(
                query,
                { query = it },
                stringResource(R.string.chat_emoji_search_placeholder),
                tag = "emoji-picker-search"
            )
            if (trimmedQuery.isEmpty()) {
                LazyRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((theme.gap * PICKER_TAB_GAP_SCALE).dp)
                ) {
                    items(categories, key = { it.id }) { cat ->
                        val active = cat == activeCategory
                        val tabShape = RoundedCornerShape(theme.radius_chip.dp)
                        val tabLabel = stringResource(cat.labelRes)
                        Box(
                            Modifier
                                .heightIn(min = PICKER_TAB_HEIGHT.dp)
                                .clip(tabShape)
                                .background(if (active) theme.selected else theme.surface, tabShape)
                                .border(PICKER_TAB_STROKE.dp, if (active) theme.line_strong else Color.Transparent, tabShape)
                                .semantics {
                                    role = Role.Tab
                                    selected = active
                                }
                                .clickable { selectedCategory = cat.id }
                                .padding(
                                    horizontal = (theme.gap * PICKER_TAB_H_PAD_SCALE).dp,
                                    vertical = (theme.gap * PICKER_TAB_V_PAD_SCALE).dp
                                )
                                .testTag("emoji-cat-" + cat.id),
                            contentAlignment = Alignment.Center
                        ) {
                            KitText(
                                tabLabel,
                                style = kitStyle(
                                    theme.size_meta,
                                    if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    if (active) theme.text else theme.secondary,
                                    PICKER_TEXT_LINE
                                )
                            )
                        }
                    }
                }
            }
            if (filteredEmojis.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(PICKER_GRID_HEIGHT.dp),
                    contentAlignment = Alignment.Center
                ) {
                    KitEmpty(
                        "smile-plus",
                        stringResource(R.string.chat_emoji_empty),
                        "",
                        action = if (trimmedQuery.isNotEmpty()) stringResource(R.string.chat_emoji_search_clear) else null,
                        onAction = if (trimmedQuery.isNotEmpty()) ({ query = "" }) else null,
                        tag = "emoji-picker-empty"
                    )
                }
            } else {
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(minSize = PICKER_CELL_MIN.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(PICKER_GRID_HEIGHT.dp)
                        .testTag("emoji-picker-grid"),
                    contentPadding = PaddingValues(vertical = (theme.gap * PICKER_GRID_V_PAD_SCALE).dp),
                    horizontalArrangement = Arrangement.spacedBy((theme.gap * PICKER_GRID_GAP_SCALE).dp),
                    verticalArrangement = Arrangement.spacedBy((theme.gap * PICKER_GRID_GAP_SCALE).dp)
                ) {
                    items(filteredEmojis, key = { it }) { glyph ->
                        val isMine = glyph in mineTokens
                        val label = stringResource(R.string.chat_react_with, glyph)
                        val cellShape = RoundedCornerShape(theme.radius_md.dp)
                        Box(
                            Modifier
                                .size(PICKER_CELL_MIN.dp)
                                .clip(cellShape)
                                .background(
                                    if (isMine) theme.selected else androidx.compose.ui.graphics.Color.Transparent,
                                    cellShape
                                )
                                .semantics {
                                    role = Role.Button
                                    contentDescription = label
                                    selected = isMine
                                }
                                .clickable {
                                    if (!coveredNow()) {
                                        SessionRecentReactions.record(glyph)
                                        onPick(glyph)
                                    }
                                }
                                .testTag("emoji-cell-" + glyph),
                            contentAlignment = Alignment.Center
                        ) {
                            KitText(
                                glyph,
                                style = kitStyle(PICKER_EMOJI_FONT_SIZE, FontWeight.Normal, theme.text, FLOATING_EMOJI_LINE)
                            )
                        }
                    }
                }
            }
            KitButton(
                stringResource(R.string.ui_cancel),
                onClose,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Tonal,
                size = KitButtonSize.Compact,
                tag = "emoji-picker-cancel",
                tagTarget = true
            )
        }
    }
}

@Immutable
private data class ResolvedReactorRow(
    val key: String,
    val displayName: String,
    val ai: Boolean,
    val isMe: Boolean,
    val token: String
)

/**
 * Reactor attribution bottom sheet (`WA-TG-REACTION-BAR-SPEC-01` §4.2):
 * opened when long-pressing any reaction chip beneath a message, resolving human contacts,
 * MLS group members, the signed-in user ("You"), and AI Agents (`KitAiMarker`).
 */
@Composable
internal fun ChatReactionDetailsSheet(
    reactions: List<ReactionCount>,
    reactorDirectory: Map<String, ReactorProfile>,
    selfPrincipals: Set<String>,
    onDismiss: () -> Unit
) {
    val theme = LocalRFTheme.current
    val covered = LocalAppLockCovered.current
    LaunchedEffect(covered) {
        if (covered) onDismiss()
    }
    val locale = LocalConfiguration.current.locales[0]
    val youLabel = stringResource(R.string.chat_reactions_you)
    val unknownMemberLabel = stringResource(R.string.chat_member_fallback)
    val ackLabel = stringResource(R.string.ui_reaction_ack)
    var selectedToken by rememberSaveable { mutableStateOf("") }

    val normalizedSelfPrincipals = remember(selfPrincipals, reactions) {
        buildSet {
            fun registerSelf(raw: String) {
                val trimmed = raw.trim()
                if (trimmed.isEmpty()) return
                add(trimmed)
                val bare = trimmed.removePrefix("principal-")
                if (bare.isNotEmpty()) {
                    add(bare)
                    add("principal-" + bare)
                }
            }
            for (principal in selfPrincipals) {
                registerSelf(principal)
            }
            for (reaction in reactions) {
                if (reaction.mine && reaction.count == 1 && reaction.actors.size == 1) {
                    registerSelf(reaction.actors.first())
                }
            }
        }
    }

    val allRows = remember(reactions, reactorDirectory, normalizedSelfPrincipals, youLabel, unknownMemberLabel, ackLabel) {
        buildList {
            for (reaction in reactions) {
                val displayToken = if (reaction.token == ChatReaction.ACK) {
                    ackLabel
                } else {
                    Bidi.sanitize(reaction.token, UntrustedKind.Excerpt)
                }
                var selfAdded = false
                if (reaction.mine) {
                    selfAdded = true
                    add(
                        ResolvedReactorRow(
                            key = reaction.token + ":me",
                            displayName = youLabel,
                            ai = false,
                            isMe = true,
                            token = displayToken
                        )
                    )
                }
                val maxOtherActors = if (selfAdded) (reaction.count - 1).coerceAtLeast(0) else Int.MAX_VALUE
                val otherActors = if (maxOtherActors == 0) {
                    emptyList()
                } else {
                    reaction.actors.filter { actor ->
                        val trimmed = actor.trim()
                        if (trimmed.isEmpty()) {
                            false
                        } else if (!selfAdded) {
                            true
                        } else {
                            val bare = trimmed.removePrefix("principal-")
                            trimmed !in normalizedSelfPrincipals &&
                                bare !in normalizedSelfPrincipals &&
                                ("principal-" + bare) !in normalizedSelfPrincipals
                        }
                    }.take(maxOtherActors)
                }
                otherActors.forEachIndexed { idx, actorId ->
                    val bare = actorId.removePrefix("principal-")
                    val profile = reactorDirectory[actorId]
                        ?: reactorDirectory[bare]
                        ?: reactorDirectory["principal-" + bare]
                    val resolvedName = profile?.name?.trim()?.takeIf { it.isNotEmpty() }
                        ?: bare.take(SHORT_ACTOR_ID_LEN).ifEmpty { unknownMemberLabel }
                    add(
                        ResolvedReactorRow(
                            key = reaction.token + ":" + idx + ":" + actorId,
                            displayName = resolvedName,
                            ai = profile?.ai == true,
                            isMe = false,
                            token = displayToken
                        )
                    )
                }
                val accounted = (if (selfAdded) 1 else 0) + otherActors.size
                val anonymousRemaining = (reaction.count - accounted).coerceAtLeast(0)
                repeat(anonymousRemaining) { idx ->
                    val singlePeerFallback = if (reactorDirectory.size == 1) reactorDirectory.values.first() else null
                    add(
                        ResolvedReactorRow(
                            key = reaction.token + ":anon:" + idx,
                            displayName = singlePeerFallback?.name?.takeIf { it.isNotBlank() } ?: unknownMemberLabel,
                            ai = singlePeerFallback?.ai == true,
                            isMe = false,
                            token = displayToken
                        )
                    )
                }
            }
        }
    }
    val visibleRows = remember(allRows, selectedToken) {
        if (selectedToken.isEmpty()) allRows else allRows.filter { it.key.startsWith(selectedToken + ":") }
    }

    KitModalSheet(
        onDismissRequest = onDismiss,
        tag = "reaction-details-sheet",
        title = stringResource(R.string.chat_reactions_sheet_title)
    ) {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy((theme.gap * PICKER_SECTION_GAP_SCALE).dp)
        ) {
            if (reactions.size > 1) {
                LazyRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy((theme.gap * PICKER_TAB_GAP_SCALE).dp)
                ) {
                    items(reactions, key = { it.token }) { reaction ->
                        val active = selectedToken == reaction.token
                        val chipShape = RoundedCornerShape(theme.radius_chip.dp)
                        val tokenText = if (reaction.token == ChatReaction.ACK) {
                            ackLabel
                        } else {
                            Bidi.sanitize(reaction.token, UntrustedKind.Excerpt)
                        }
                        val label = stringResource(R.string.chat_reaction_count, tokenText, reaction.count)
                        Box(
                            Modifier
                                .heightIn(min = PICKER_TAB_HEIGHT.dp)
                                .clip(chipShape)
                                .background(if (active) theme.selected else theme.surface, chipShape)
                                .border(PICKER_TAB_STROKE.dp, if (active) theme.line_strong else Color.Transparent, chipShape)
                                .clickable {
                                    selectedToken = if (active) "" else reaction.token
                                }
                                .padding(
                                    horizontal = (theme.gap * PICKER_TAB_H_PAD_SCALE).dp,
                                    vertical = (theme.gap * PICKER_TAB_V_PAD_SCALE).dp
                                )
                                .testTag("reaction-details-filter-" + reaction.token),
                            contentAlignment = Alignment.Center
                        ) {
                            KitText(
                                label,
                                style = kitStyle(
                                    theme.size_meta,
                                    if (active) FontWeight.SemiBold else FontWeight.Medium,
                                    theme.text,
                                    PICKER_TEXT_LINE
                                )
                            )
                        }
                    }
                }
            }
            LazyColumn(
                Modifier
                    .fillMaxWidth()
                    .heightIn(max = DETAILS_LIST_MAX_HEIGHT.dp)
                    .testTag("reaction-details-list"),
                verticalArrangement = Arrangement.spacedBy((theme.gap * PICKER_TAB_V_PAD_SCALE).dp)
            ) {
                items(visibleRows, key = { it.key }) { row ->
                    val initial = row.displayName.takeIf { it.isNotBlank() }
                        ?.let { String(Character.toChars(it.codePointAt(0))).uppercase(locale) }
                        .orEmpty()
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = DETAILS_ROW_MIN_HEIGHT.dp)
                            .padding(vertical = (theme.gap * PICKER_GRID_V_PAD_SCALE).dp)
                            .testTag("reaction-details-row-" + row.key),
                        horizontalArrangement = Arrangement.spacedBy((theme.gap * PICKER_SECTION_GAP_SCALE).dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        KitAvatar(
                            label = initial,
                            size = DETAILS_AVATAR_SIZE,
                            kind = if (row.ai) KitAvatarKind.Agent else KitAvatarKind.Person
                        )
                        Row(
                            Modifier.weight(1f),
                            horizontalArrangement = Arrangement.spacedBy((theme.gap * PICKER_TAB_V_PAD_SCALE).dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            // Every reactor row shares one name style; "You" is not a smaller, lighter line (A6).
                            val nameStyle = kitStyle(theme.size_body, FontWeight.Medium, theme.text, PICKER_TEXT_LINE)
                            if (row.isMe) {
                                KitText(row.displayName, style = nameStyle, maxLines = 1)
                            } else {
                                UntrustedText(
                                    row.displayName,
                                    kind = UntrustedKind.Name,
                                    style = nameStyle
                                )
                            }
                            if (row.ai) {
                                KitAiMarker()
                            }
                        }
                        KitText(
                            row.token,
                            Modifier.widthIn(min = DETAILS_TOKEN_MIN_WIDTH.dp),
                            style = kitStyle(DETAILS_EMOJI_FONT_SIZE, FontWeight.Normal, theme.text, FLOATING_EMOJI_LINE)
                        )
                    }
                }
            }
            KitButton(
                stringResource(R.string.group_chat_mention_close),
                onDismiss,
                Modifier.fillMaxWidth(),
                kind = KitButtonKind.Tonal,
                size = KitButtonSize.Compact,
                tag = "reaction-details-close",
                tagTarget = true
            )
        }
    }
}

private const val FLOATING_PILL_HEIGHT = 44f
private const val FLOATING_PILL_SHADOW_SCALE = 0.375f
private const val FLOATING_PILL_H_PAD_SCALE = 0.375f
private const val FLOATING_PILL_V_PAD_SCALE = 0.25f
private const val FLOATING_PILL_GAP_SCALE = 0.125f
private const val FLOATING_CELL_SIZE = 32f
private const val FLOATING_PLUS_SIZE = 30f
private const val FLOATING_PLUS_ICON = 16f
private const val FLOATING_EMOJI_FONT_SIZE = 20f
private const val FLOATING_EMOJI_LINE = 1.15f
private const val PICKER_SECTION_GAP_SCALE = 0.625f
private const val PICKER_TAB_GAP_SCALE = 0.375f
private const val PICKER_TAB_HEIGHT = 32f
private const val PICKER_TAB_STROKE = 0.75f
private const val PICKER_TAB_H_PAD_SCALE = 0.625f
private const val PICKER_TAB_V_PAD_SCALE = 0.25f
private const val PICKER_TEXT_LINE = 1.3f
private const val PICKER_GRID_HEIGHT = 280f
private const val PICKER_CELL_MIN = 44f
private const val PICKER_EMOJI_FONT_SIZE = 24f
private const val PICKER_GRID_GAP_SCALE = 0.25f
private const val PICKER_GRID_V_PAD_SCALE = 0.25f
private const val DETAILS_LIST_MAX_HEIGHT = 260f
private const val DETAILS_ROW_MIN_HEIGHT = 44f
private const val DETAILS_AVATAR_SIZE = 32f
private const val DETAILS_TOKEN_MIN_WIDTH = 28f
private const val DETAILS_EMOJI_FONT_SIZE = 20f
private const val SHORT_ACTOR_ID_LEN = 12
