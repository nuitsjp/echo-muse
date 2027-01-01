package jp.nuits.echomuse.ui

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import jp.nuits.echomuse.R
import jp.nuits.echomuse.audio.WakeCuePlayer
import jp.nuits.echomuse.customwake.Speaker
import jp.nuits.echomuse.customwake.WakeEngine
import jp.nuits.echomuse.customwake.WakeProfile
import jp.nuits.echomuse.customwake.WakeSensitivity
import jp.nuits.echomuse.service.ChatAction
import jp.nuits.echomuse.service.ChatTargets
import jp.nuits.echomuse.service.EchoMuseRuntime
import jp.nuits.echomuse.service.EchoMuseUiState
import jp.nuits.echomuse.service.Turn
import jp.nuits.echomuse.service.primaryCustomProfile
import jp.nuits.muse.protocol.CommandFailure
import java.io.IOException
import java.util.Locale
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** The settings: a menu on the left and the values on the right. No page scrolls. */
internal class SettingsView(
    context: Context,
    private val scope: CoroutineScope,
    private val engine: WakeEngine,
    private val flow: () -> VoiceFlow,
    private val enterToken: () -> Unit,
    private val onOpenChanged: () -> Unit = {},
) : FrameLayout(context) {
    enum class Page(val parent: Page? = null) {
        TALK, WAKE, LINK, TRY(WAKE), VOICES(WAKE), PAIR(LINK), TOKEN(LINK);

        val menu: Page get() = parent ?: this
    }

    private val runtime = EchoMuseRuntime
    /** One at a time, so that quick taps are stored in their order. */
    private val writing = Dispatchers.IO.limitedParallelism(1)
    private val menu = FrameLayout(context)
    private val body = FrameLayout(context)
    private val dialogs = FrameLayout(context).apply { visibility = View.GONE }
    private var page = Page.TALK
    private var menuKey: Any? = null
    private var pageKey: Any? = null
    private var chatPage = 0
    private var voicePage = 0
    private var selectedVoice: Int? = null
    private var pairingStarted = false
    private var paired = false
    private var listening: Job? = null
    private var progress: TextView? = null

    val isOpen get() = visibility == View.VISIBLE
    val isPairing get() = isOpen && page == Page.PAIR

    init {
        visibility = View.GONE
        isClickable = true
        addView(Backdrop(context), LayoutParams(MATCH_PARENT, MATCH_PARENT))
        addView(menu, LayoutParams(960, 480, Gravity.CENTER))
        addView(body, LayoutParams(960, 480, Gravity.CENTER))
        addView(dialogs, LayoutParams(MATCH_PARENT, MATCH_PARENT))
    }

    private fun str(id: Int, vararg args: Any): String = context.getString(id, *args)

    // ---------------------------------------------------------------- opening and closing

    fun open(next: Page = Page.TALK) {
        val wasOpen = isOpen
        visibility = View.VISIBLE
        if (!wasOpen) onOpenChanged()
        go(next)
    }

    fun close() {
        if (!isOpen) return
        leave()
        dismissDialog()
        visibility = View.GONE
        onOpenChanged()
    }

    fun back() {
        when {
            dialogs.visibility == View.VISIBLE -> dismissDialog()
            page.parent != null -> go(page.menu)
            else -> close()
        }
    }

    /** Listening for a test must not go on while another app is in front. */
    fun pause() {
        if (isOpen && page == Page.TRY) go(Page.WAKE)
    }

    fun showPaired() {
        paired = true
        refresh()
    }

    private fun go(next: Page) {
        leave()
        if (next == Page.TRY && !runtime.beginWakeTuning(allowWhenDisabled = true)) {
            toast(str(R.string.cw_unavailable))
            return go(Page.WAKE)
        }
        page = next
        if (next != Page.VOICES) selectedVoice = null
        refresh()
    }

    private fun leave() {
        if (page == Page.TRY && listening != null) {
            listening?.cancel()
            listening = null
            runtime.clearFamilyTest()
            runtime.endWakeTuning()
        }
        if (page == Page.PAIR) {
            if (runtime.state.value.pairingWindowOpen) runtime.stopBlePairing()
            pairingStarted = false
            paired = false
        }
    }

    private fun toast(message: String) = Toast.makeText(context, message, Toast.LENGTH_LONG).show()

    private fun refresh() = render(runtime.state.value)

    /** Writes to the stored voices off the main thread, then shows the result. */
    private fun change(write: () -> Unit) {
        scope.launch {
            try {
                withContext(writing) { write() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("EchoMuse", "Wake-word data was not saved: ${e.message}")
                toast(str(R.string.cw_save_failed))
            }
            refresh()
        }
    }

    // ---------------------------------------------------------------- drawing

    private fun profile(): WakeProfile? = engine.store.takeIf { !it.loadFailed }?.library?.primaryCustomProfile()
    private fun active(): WakeProfile? = engine.store.takeIf { !it.loadFailed }?.library?.active
    private fun sensitivity() = Sensitivity.of(active(), runtime.getStandardWakeThreshold())
    private fun readout(cutoff: Int) = String.format(Locale.ROOT, "%.2f", cutoff / 100f)
    private fun chatLabel(key: String?) = when (key) {
        null -> str(R.string.settings_chat_load_error)
        ChatTargets.MAIN -> str(R.string.chat_main)
        else -> key
    }

    fun render(st: EchoMuseUiState) {
        if (!isOpen) return
        val library = if (engine.store.loadFailed) null else engine.store.library
        val common = listOf(
            st.chats, st.videoCallEnabled, st.wakeDataError, st.canTalkWithMuse, st.linkStatusText, library,
            st.wakeWordEnabled, runtime.getStandardWakeThreshold(),
        )
        val nextMenu = listOf(page.menu) + common
        if (nextMenu != menuKey) {
            menuKey = nextMenu
            menu.removeAllViews()
            buildMenu(st)
        }
        val activeProfile = active()
        val nextPage = if (page == Page.TRY) {
            listOf(page, activeProfile?.number, activeProfile?.model?.weightsIdentity, activeProfile?.recommendedThreshold)
        } else common + listOf(
            page, chatPage, voicePage, selectedVoice, st.callLimitMinutes, st.trainingPercent != null, st.trainingFailed,
            st.hasSdkToken, st.bleName, MuseFace.bitmap, pairingStarted, paired,
            if (page == Page.PAIR) listOf(st.pairingWindowOpen, st.pairingRemainingSec, st.pairingStatusText) else null,
        )
        if (nextPage != pageKey || (page == Page.TRY && listening == null)) {
            pageKey = nextPage
            progress = null
            body.removeAllViews()
            when (page) {
                Page.TALK -> body.buildTalk(st)
                Page.WAKE -> body.buildWake(st)
                Page.LINK -> body.buildLink(st)
                Page.TRY -> body.buildTry()
                Page.VOICES -> body.buildVoices(st)
                Page.PAIR -> body.buildPairing(st)
                Page.TOKEN -> body.buildToken()
            }
        }
        st.trainingPercent?.let { progress?.text = str(R.string.settings_training_percent, it) }
    }

    private fun buildMenu(st: EchoMuseUiState) {
        menu.place(context.roundButton(R.drawable.ic_close, str(R.string.cd_close)) { close() }, 24, 24, 54, 54)
        menu.place(context.text(str(R.string.settings_title), 26, bold = true), 92, 24, 170, 54)
        val separator = str(R.string.settings_separator)
        val sens = sensitivity().preset.let {
            str(when (it) {
                0 -> R.string.cw_sens_low
                1 -> R.string.cw_sens_default
                2 -> R.string.cw_sens_high
                else -> R.string.cw_sens_adjusted
            })
        }
        val word = str(if (active() != null) R.string.cw_custom_label else R.string.wake_default)
        listOf(
            Triple(Page.TALK, R.drawable.ic_chat, str(R.string.settings_group_chat)) to
                chatLabel(st.chats?.selected) + separator +
                str(if (st.videoCallEnabled) R.string.settings_mode_video else R.string.settings_mode_voice),
            Triple(Page.WAKE, R.drawable.ic_wave, str(R.string.settings_group_wake)) to
                if (st.wakeDataError) str(R.string.settings_wake_stopped) else word + separator + sens,
            Triple(Page.LINK, R.drawable.ic_link, str(R.string.settings_group_link)) to
                if (st.canTalkWithMuse) str(R.string.settings_linked) else st.linkStatusText,
        ).forEachIndexed { i, (item, summary) ->
            val (target, image, name) = item
            val on = page.menu == target
            val row = FrameLayout(context).apply {
                background = if (on) shape(0x24FFFFFF, 28f, 0x38FFFFFF) else shape(0, 28f)
                addView(context.icon(image, if (on) Tone.mint else Tone.text2), LayoutParams(30, 30, Gravity.CENTER_VERTICAL).apply { leftMargin = 13 })
                place(context.text(name, 22, bold = true).fit(172), 62, 14, 176, 28)
                val warn = target == Page.WAKE && st.wakeDataError
                place(context.text(summary, 17, if (warn) Tone.amber else if (on) Color.WHITE else Tone.text3), 62, 45, 176, 24)
                isSelected = on
                contentDescription = "$name $summary"
                setOnClickListener { go(target) }
            }
            menu.place(row, 24, 96 + i * 90, 248, 84)
        }
    }

    private fun FrameLayout.tile(
        x: Int, y: Int, w: Int, h: Int, title: String = "", note: String = "", noteColor: Int = Tone.text3,
        content: FrameLayout.() -> Unit,
    ) {
        val tile = FrameLayout(context).apply { background = shape(0x8F0D1937.toInt(), 32f, Tone.edge) }
        if (title.isNotEmpty()) tile.place(context.text(title, 19, Tone.text2, bold = true).fit(w - 44), 22, if (h < 130) 14 else 18, w - 44, 30)
        if (note.isNotEmpty()) {
            tile.place(context.text(note, 17, noteColor, gravity = Gravity.END or Gravity.CENTER_VERTICAL).fit(w - 130), 110, 20, w - 130, 26)
        }
        tile.content()
        place(tile, x, y, w, h)
    }

    private fun FrameLayout.header(title: String) {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(context.roundButton(R.drawable.ic_back, str(R.string.cw_back_cd)) { back() }, LinearLayout.LayoutParams(54, 54))
            addView(context.text(title, 26, bold = true), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = 14 })
        }
        place(row, 288, 24, 400, 54)
    }

    private fun FrameLayout.headerNote(value: String, color: Int = Tone.text2) =
        context.text(value, 18, color, gravity = Gravity.END or Gravity.CENTER_VERTICAL).fit(300).also { place(it, 636, 24, 300, 54) }

    private fun option(height: Int, selected: Boolean, action: (() -> Unit)?) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        background = shape(if (selected) Tone.mint else Tone.glass, height / 2f)
        setPadding(18, 0, 18, 0)
        isSelected = selected
        if (action != null) setOnClickListener { action() }
    }

    /** "New" always starts a conversation with Muse, so it carries the face and needs the connection. */
    private fun addOption(label: String, height: Int, lead: Int, enabled: Boolean, action: () -> Unit) = option(height, false) { action() }.apply {
        background = shape(0, height / 2f, 0x66FFFFFF, 1, 5f)
        setPadding(if (lead > 24) 10 else 18, 0, 12, 0)
        addView(FrameLayout(context).apply {
            addView(context.icon(R.drawable.ic_plus), LayoutParams(24, 24, Gravity.CENTER))
        }, LinearLayout.LayoutParams(lead, 40))
        addView(context.text(label, 22, bold = true).fit(170), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 10 })
        addView(FaceView(context), LinearLayout.LayoutParams(38, 38))
        isEnabled = enabled
        if (!enabled) alpha = .42f
    }

    private fun pagerRow(label: String, height: Int, now: Int, pages: Int, enabled: Boolean, add: () -> Unit, turn: (Int) -> Unit) =
        LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(FrameLayout(context).apply {
                background = shape(0, height / 2f, 0x66FFFFFF, 1, 5f)
                addView(context.icon(R.drawable.ic_plus), LayoutParams(26, 26, Gravity.CENTER))
                contentDescription = label
                isEnabled = enabled
                if (!enabled) alpha = .42f
                setOnClickListener { add() }
            }, LinearLayout.LayoutParams(74, height))
            addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
            addView(context.roundButton(R.drawable.ic_back, str(R.string.settings_previous_page), 24, if (now > 0) ({ turn(now - 1) }) else null), LinearLayout.LayoutParams(56, 56))
            addView(context.text("${now + 1} / $pages", 20, Tone.text2, gravity = Gravity.CENTER), LinearLayout.LayoutParams(66, height))
            addView(context.roundButton(R.drawable.ic_next, str(R.string.settings_next_page), 24, if (now < pages - 1) ({ turn(now + 1) }) else null), LinearLayout.LayoutParams(56, 56))
        }

    // ---------------------------------------------------------------- 会話

    private fun FrameLayout.buildTalk(st: EchoMuseUiState) {
        val chats = st.chats
        val offline = if (st.canTalkWithMuse) "" else str(R.string.settings_offline_chat)
        tile(288, 24, 316, 432, str(R.string.settings_row_chat), offline, Tone.amber) {
            if (chats == null) {
                place(context.text(str(R.string.chat_error_invalid_chats), 20, Tone.amber, lines = 3, lineHeight = 30), 22, 68, 272, 90)
                return@tile
            }
            val keys = listOf(ChatTargets.MAIN) + chats.threads.keys
            val pages = (keys.size + 3) / 4
            chatPage = chatPage.coerceIn(0, pages - 1)
            val create = { flow().newChat() }
            keys.drop(chatPage * 4).take(4).forEachIndexed { i, key ->
                val on = key == chats.selected
                val row = option(60, on) { if (!on) selectChat(st.pairedOwnerKey, key) }.apply {
                    addView(
                        context.text(chatLabel(key), 22, if (on) Tone.ink else Color.WHITE, bold = true),
                        LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f),
                    )
                    if (on) addView(context.icon(R.drawable.ic_check, Tone.ink), LinearLayout.LayoutParams(26, 26))
                }
                place(row, 16, 68 + i * 71, 282, 60)
            }
            val label = str(R.string.settings_chat_new)
            if (pages == 1) {
                place(addOption(label, 60, 24, st.canTalkWithMuse, create), 16, 68 + keys.size * 71, 282, 60)
            } else {
                place(pagerRow(label, 60, chatPage, pages, st.canTalkWithMuse, create) {
                    chatPage = it
                    refresh()
                }, 16, 68 + 4 * 71, 282, 60)
            }
        }
        tile(620, 24, 316, 208, str(R.string.settings_row_call_mode)) {
            listOf(
                Triple(false, R.drawable.ic_mic, R.string.settings_mode_voice),
                Triple(true, R.drawable.ic_video, R.string.settings_mode_video),
            ).forEachIndexed { i, (video, image, name) ->
                val on = st.videoCallEnabled == video
                val color = if (on) Tone.ink else Color.WHITE
                val cell = option(48, on) { if (!on) runtime.toggleVideoCallMode() }.apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER
                    setPadding(0, 0, 0, 0)
                    addView(context.icon(image, color), LinearLayout.LayoutParams(40, 40))
                    addView(context.text(str(name), 21, color, bold = true).fit(125), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = 10 })
                }
                place(cell, 16 + i * 147, 64, 135, 126)
            }
        }
        tile(620, 248, 316, 208, str(R.string.settings_row_call_limit)) {
            val number = NumberView(context, 86f, str(R.string.settings_minutes), 22f).apply { value = st.callLimitMinutes.toString() }
            fun step(by: Int): (() -> Unit)? = (st.callLimitMinutes + by).takeIf { it in 1..60 }?.let { { runtime.setCallLimitMinutes(it) } }
            place(context.roundButton(R.drawable.ic_minus, str(R.string.settings_limit_less), 28, step(-1)), 16, 68, 60, 60)
            place(number, 76, 56, 162, 84)
            place(context.roundButton(R.drawable.ic_plus, str(R.string.settings_limit_more), 28, step(1)), 238, 68, 60, 60)
            place(MinuteSlider(context, st.callLimitMinutes, { number.value = it.toString() }) { runtime.setCallLimitMinutes(it) }, 20, 146, 274, 48)
        }
    }

    private fun selectChat(owner: String, name: String) {
        scope.launch {
            try {
                runtime.changeChat(owner, name, ChatAction.SELECT)
            } catch (e: CancellationException) {
                throw e
            } catch (e: CommandFailure) {
                toast(e.message.orEmpty())
            } catch (e: Exception) {
                Log.w("EchoMuse", "Chat switch failed: ${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- ウェイクワード

    private fun FrameLayout.buildWake(st: EchoMuseUiState) {
        val broken = st.wakeDataError
        val profile = profile()
        val custom = active() != null
        tile(288, 24, 648, 136, str(R.string.settings_wake_title)) {
            val toggle = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                val on = st.wakeWordEnabled && !broken
                addView(context.text(str(R.string.settings_wake_switch), 22, bold = true).fit(190), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                addView(FrameLayout(context).apply {
                    background = shape(if (on) Tone.mint else 0x33FFFFFF, 23f)
                    place(View(context).apply { background = shape(if (on) Tone.ink else Color.WHITE, 18f) }, if (on) 43 else 5, 5, 36, 36)
                }, LinearLayout.LayoutParams(84, 46))
                contentDescription = str(R.string.settings_wake_switch) + " " + str(if (on) R.string.settings_on else R.string.settings_off)
                isEnabled = !broken
                if (broken) alpha = .45f
                setOnClickListener { runtime.setWakeWordEnabled(!on) }
            }
            place(toggle, 22, 60, 284, 60)
            place(segment(listOf(str(R.string.wake_default), str(R.string.cw_custom_label)), if (custom) 1 else 0, 20) { i ->
                when {
                    broken || (i == 1) == custom -> Unit
                    i == 1 && profile == null ->
                        if (st.canTalkWithMuse) flow().addVoice(startsOver = true) else toast(str(R.string.settings_offline_first))
                    else -> change { runtime.useCustomWake(i == 1) }
                }
            }.apply { if (broken) alpha = .45f }, 332, 58, 298, 64)
        }
        val sens = sensitivity()
        tile(288, 176, 316, 280, str(R.string.cw_sensitivity_title), str(R.string.cw_threshold_value, readout(sens.cutoff))) {
            listOf(R.string.cw_sens_low to 34, R.string.cw_sens_default to 66, R.string.cw_sens_high to 98).forEachIndexed { i, (name, height) ->
                val cell = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                    addView(View(context).apply { background = shape(if (i < sens.bars) Tone.mint else 0x24FFFFFF, 14f) }, LinearLayout.LayoutParams(MATCH_PARENT, height))
                    val on = sens.preset == i
                    addView(context.text(str(name), 20, if (on) Tone.mint else Tone.text2, bold = true, gravity = Gravity.CENTER).fit(82), LinearLayout.LayoutParams(MATCH_PARENT, 28).apply { topMargin = 8 })
                    isSelected = on
                    contentDescription = str(name)
                    setOnClickListener { if (!broken) setCutoff(sens.presets[i]) }
                }
                place(cell, 20 + i * 95, 56, 83, 138)
            }
            place(context.pill(str(R.string.settings_try), 20, 282, tail = R.drawable.ic_next, enabled = !broken) { go(Page.TRY) }, 16, 206, 282, 58)
            if (broken) alpha = .45f
        }
        voicesTile(st, profile, custom)
    }

    private fun FrameLayout.voicesTile(st: EchoMuseUiState, profile: WakeProfile?, custom: Boolean) {
        fun avatar(value: String, edge: Int) = context.text(value, if (value.length > 1) 22 else 26, gravity = Gravity.CENTER)
            .apply { background = shape(0x1FFFFFFF, 32f, edge, 2) }
        fun symbol(id: Int, color: Int) = FrameLayout(context).apply {
            background = shape(0, 32f, 0x66FFFFFF, 2, 5f)
            addView(context.icon(id, color), LayoutParams(30, 30, Gravity.CENTER))
        }
        val title = str(R.string.settings_voices_title)
        if (st.wakeDataError) return tile(620, 176, 316, 280, title) {
            place(symbol(R.drawable.ic_alert, Tone.amber), 18, 60, 64, 64)
            place(context.text(str(R.string.settings_voices_broken), 18, Tone.text2).fit(280), 18, 138, 280, 28)
            place(context.pill(str(R.string.cw_reset), 20, 282, PillStyle.DANGER) { confirmReset() }, 16, 206, 282, 58)
        }
        if (profile == null) return tile(620, 176, 316, 280, title) {
            place(symbol(R.drawable.ic_people, Tone.text2), 18, 60, 64, 64)
            val note = str(if (st.canTalkWithMuse) R.string.settings_voices_none else R.string.settings_offline_first)
            place(context.text(note, 18, if (st.canTalkWithMuse) Tone.text2 else Tone.amber).fit(280), 18, 138, 280, 28)
            place(context.pill(str(R.string.settings_voices_first), 20, 282, PillStyle.GO, enabled = st.canTalkWithMuse) {
                flow().addVoice(startsOver = true)
            }, 16, 206, 282, 58)
        }
        val note = trainingNote(st, profile) ?: str(if (custom) R.string.settings_trained else R.string.settings_for_custom)
        tile(620, 176, 316, 280, title, note, if (isDirty(st, profile)) Tone.amber else Tone.text3) {
            val names = profile.speakers.mapIndexed { i, s -> label(i, s) }
            val row = LinearLayout(context).apply { isBaselineAligned = false }
            names.take(3).forEach { row.addView(avatar(initialOf(it), Tone.mint), LinearLayout.LayoutParams(64, 64).apply { marginEnd = 9 }) }
            if (names.size > 3) row.addView(avatar("+${names.size - 3}", 0x59FFFFFF), LinearLayout.LayoutParams(64, 64))
            row.setOnClickListener { go(Page.VOICES) }
            row.contentDescription = str(R.string.settings_voices_edit)
            place(row, 18, 60, 284, 64)
            val line = if (st.canTalkWithMuse) context.text(names.joinToString(str(R.string.settings_separator)), 18, Tone.text2)
            else context.text(str(R.string.settings_offline_add), 18, Tone.amber).fit(280)
            place(line, 18, 138, 280, 28)
            if (!custom) {
                row.alpha = .5f
                if (st.canTalkWithMuse) line.alpha = .5f
            }
            place(context.pill(str(R.string.settings_voices_add), 20, 118, PillStyle.OUTLINE, lead = R.drawable.ic_plus, enabled = st.canTalkWithMuse) {
                flow().addVoice(startsOver = false)
            }, 16, 206, 118, 58)
            place(context.pill(str(R.string.settings_voices_edit), 20, 156, tail = R.drawable.ic_next) { go(Page.VOICES) }, 142, 206, 156, 58)
        }
    }

    private fun label(index: Int, speaker: Speaker) = speaker.alias.ifBlank { str(R.string.cw_member_default, index + 1) }

    private fun isDirty(st: EchoMuseUiState, profile: WakeProfile) = st.trainingPercent == null &&
        runtime.isCustomProfileDirty(profile, engine.store.library.householdSounds.size)

    private fun trainingNote(st: EchoMuseUiState, profile: WakeProfile): String? = when {
        st.trainingPercent != null -> str(R.string.settings_training)
        isDirty(st, profile) -> str(R.string.settings_dirty)
        else -> null
    }

    private fun segment(names: List<String>, selected: Int?, size: Int, choose: (Int) -> Unit) = LinearLayout(context).apply {
        background = shape(Tone.glass, 32f, Tone.edge)
        setPadding(4, 4, 4, 4)
        names.forEachIndexed { i, name ->
            val on = i == selected
            addView(context.text(name, size, if (on) Tone.ink else Tone.text2, bold = true, gravity = Gravity.CENTER).apply {
                if (on) background = shape(Tone.mint, 28f)
                isSelected = on
                setOnClickListener { choose(i) }
            }, LinearLayout.LayoutParams(0, MATCH_PARENT, 1f))
        }
    }

    private fun setCutoff(cutoff: Int) {
        val profile = active()
        if (profile == null) {
            runtime.setStandardWakeThreshold(cutoff)
            return refresh()
        }
        change {
            engine.updateLibrary { library ->
                if (library.profileOrNull(profile.number) == null) library
                else library.update(profile.number) { it.withThreshold(cutoff) }
            }
        }
    }

    // ---------------------------------------------------------------- 感度を試す

    private fun FrameLayout.buildTry() {
        header(str(R.string.settings_try_title))
        headerNote(str(R.string.settings_try_note))
        val model = active()?.model
        var sens = sensitivity()
        if (model != null) {
            runtime.stopStandardLiveTest()
            engine.startLiveTest(model, sens.cutoff)
        } else {
            engine.stopLiveTest()
            runtime.startStandardLiveTest(sens.cutoff)
        }
        runtime.suppressLiveTestFor(TOUCH_MS)
        val mic = SmallOrb(context)
        val caption = context.text("", 20, bold = true, gravity = Gravity.CENTER)
        tile(288, 94, 248, 246) {
            place(mic, 23, -4, 200, 200)
            place(caption, 6, 186, 236, 40)
        }
        val chart = WakeScoreChartView(context).apply { configure(sens.cutoff, standardMode = model == null) }
        tile(552, 94, 384, 246) { place(chart, 22, 24, 338, 198) }
        tile(288, 356, 648, 100) {
            val controls = FrameLayout(context)
            addView(controls, MATCH_PARENT, MATCH_PARENT)
            fun show() {
                controls.removeAllViews()
                fun set(cutoff: Int) {
                    sens = sens.copy(cutoff = cutoff)
                    // The sound of the touch must not count.
                    runtime.suppressLiveTestFor(TOUCH_MS)
                    if (model != null) engine.updateLiveTestThreshold(cutoff) else runtime.updateStandardLiveTestThreshold(cutoff)
                    chart.configure(cutoff, standardMode = model == null)
                    setCutoff(cutoff)
                    show()
                }
                fun step(by: Int): (() -> Unit)? = (sens.cutoff + by).takeIf { it in sens.range }?.let { { set(it) } }
                val names = listOf(R.string.cw_sens_low, R.string.cw_sens_default, R.string.cw_sens_high).map { str(it) }
                controls.place(segment(names, sens.preset, 20) { set(sens.presets[it]) }, 18, 17, 320, 64)
                controls.place(context.roundButton(R.drawable.ic_minus, str(R.string.cw_decrease_threshold), 28, step(-1)), 384, 19, 60, 60)
                controls.place(NumberView(context, 48f).apply { value = readout(sens.cutoff) }, 448, 19, 116, 60)
                controls.place(context.roundButton(R.drawable.ic_plus, str(R.string.cw_increase_threshold), 28, step(1)), 568, 19, 60, 60)
            }
            show()
        }
        fun turn(next: Turn) {
            mic.turn = next
            caption.text = when (next) {
                Turn.GOT -> str(R.string.settings_try_hit)
                Turn.WARN -> str(R.string.standby_mic_off)
                else -> context.turnWords(next)
            }
            caption.setTextColor(next.textColor)
            caption.textSize = 1f
            caption.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, 20f)
            caption.fit(228)
        }
        turn(Turn.GO)
        listening?.cancel()
        listening = scope.launch {
            launch {
                runtime.state.collect { st ->
                    if (st.hardwareMicMuted && mic.turn != Turn.WARN) turn(Turn.WARN)
                    if (!st.hardwareMicMuted && mic.turn == Turn.WARN) turn(Turn.GO)
                }
            }
            val back = Runnable { if (mic.turn == Turn.GOT) turn(Turn.GO) }
            var seq = runtime.wakeLiveTelemetry.value.seq
            var hits = runtime.wakeLiveTelemetry.value.hitCount
            runtime.wakeLiveTelemetry.collect { t ->
                if (t.seq <= seq) return@collect
                seq = t.seq
                val hit = t.hitCount > hits
                hits = t.hitCount
                if (hit) {
                    turn(Turn.GOT)
                    removeCallbacks(back)
                    postDelayed(back, HIT_MS)
                    launch { WakeCuePlayer.playCapturedOk() }
                }
                chart.pushFrame(t.score, hit)
            }
        }
    }

    // ---------------------------------------------------------------- 登録した声

    private fun FrameLayout.buildVoices(st: EchoMuseUiState) {
        header(str(R.string.settings_voices_title))
        val profile = profile()
        if (profile == null) {
            post { if (page == Page.VOICES) go(Page.WAKE) }
            return
        }
        val dirty = isDirty(st, profile)
        when {
            st.trainingPercent != null -> progress = headerNote(str(R.string.settings_training_percent, st.trainingPercent))
            dirty -> {
                place(context.text(str(R.string.settings_dirty), 18, Tone.amber, gravity = Gravity.END or Gravity.CENTER_VERTICAL), 636, 24, 142, 54)
                place(context.pill(str(R.string.settings_train), 20, 146, PillStyle.GO) { runtime.trainInBackground(profile.number) }, 790, 24, 146, 54)
            }
            !st.canTalkWithMuse -> headerNote(st.linkStatusText, Tone.amber)
            else -> headerNote(str(R.string.settings_trained))
        }
        val people = profile.speakers
        val selected = people.firstOrNull { it.number == selectedVoice } ?: people.first()
        val pages = (people.size + 3) / 4
        voicePage = voicePage.coerceIn(0, pages - 1)
        val add = { flow().addVoice(startsOver = false) }
        tile(288, 94, 316, 362) {
            people.withIndex().drop(voicePage * 4).take(4).forEachIndexed { i, (index, speaker) ->
                val on = speaker.number == selected.number
                val color = if (on) Tone.ink else Color.WHITE
                val name = label(index, speaker)
                val row = option(58, on) {
                    selectedVoice = speaker.number
                    refresh()
                }.apply {
                    setPadding(10, 0, 14, 0)
                    addView(context.text(initialOf(name), 19, color, gravity = Gravity.CENTER).apply {
                        background = shape(0, 20f, if (on) Tone.ink else Tone.mint, 2)
                    }, LinearLayout.LayoutParams(40, 40))
                    addView(context.text(name, 22, color, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 10 })
                }
                place(row, 16, 16 + i * 67, 282, 58)
            }
            val label = str(R.string.stage_title_add)
            if (pages == 1) {
                place(addOption(label, 58, 40, st.canTalkWithMuse, add), 16, 16 + people.size * 67, 282, 58)
            } else {
                place(pagerRow(label, 58, voicePage, pages, st.canTalkWithMuse, add) {
                    voicePage = it
                    selectedVoice = people[it * 4].number
                    refresh()
                }, 16, 16 + 4 * 67, 282, 58)
            }
        }
        val name = label(people.indexOf(selected), selected)
        tile(620, 94, 316, 222) {
            place(context.text(initialOf(name), 24, gravity = Gravity.CENTER).apply { background = shape(0x1FFFFFFF, 28f, Tone.mint, 2) }, 18, 13, 56, 56)
            place(context.text(name, 27, bold = true), 88, 13, 212, 56)
            val rename = LinearLayout(context).apply {
                gravity = Gravity.CENTER_VERTICAL
                background = shape(Tone.glass, 32f, Tone.edge)
                setPadding(12, 0, 14, 0)
                addView(FaceView(context).apply { if (!st.canTalkWithMuse) alpha = .42f }, LinearLayout.LayoutParams(44, 44))
                addView(LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    addView(context.text(str(R.string.stage_title_rename), 21, bold = true).fit(196).apply { if (!st.canTalkWithMuse) alpha = .42f })
                    val about = if (st.canTalkWithMuse) R.string.settings_rename_note else R.string.settings_offline_rename
                    addView(context.text(str(about), 17, if (st.canTalkWithMuse) Tone.text2 else Tone.amber).fit(196), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = 3 })
                }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 14 })
                isEnabled = st.canTalkWithMuse
                contentDescription = str(R.string.stage_title_rename)
                setOnClickListener { flow().rename(selected, name) }
            }
            place(rename, 16, 80, 282, 64)
            if (people.size > 1) {
                place(context.pill(str(R.string.settings_voice_remove), 20, 282, PillStyle.DANGER, lead = R.drawable.ic_trash, leadSize = 22) {
                    confirm(
                        str(R.string.settings_remove_title, name), str(R.string.settings_remove_body), str(R.string.settings_remove_do),
                        PillStyle.DANGER_GO,
                    ) {
                        selectedVoice = null
                        change {
                            engine.removeSpeaker(profile.number, selected.number)
                            runtime.trainInBackground(profile.number)
                        }
                    }
                }, 16, 152, 282, 54)
            } else {
                place(context.text(str(R.string.settings_last_voice), 18, Tone.text3, gravity = Gravity.CENTER).fit(276), 16, 152, 282, 54)
            }
        }
        tile(620, 332, 316, 124, str(R.string.settings_everyone)) {
            place(context.pill(str(R.string.cw_recreate_btn), 20, 136, enabled = st.canTalkWithMuse) {
                confirm(str(R.string.settings_recreate_title), str(R.string.settings_recreate_body), str(R.string.cw_recreate_btn), PillStyle.GO) {
                    flow().addVoice(startsOver = true)
                }
            }, 16, 52, 136, 58)
            place(context.pill(str(R.string.settings_clear), 20, 136, PillStyle.DANGER) {
                confirm(
                    str(R.string.settings_clear_title, str(R.string.wake_default)), str(R.string.settings_clear_body), str(R.string.settings_clear),
                    PillStyle.DANGER_GO,
                ) {
                    runtime.cancelTraining()
                    change {
                        engine.clearAllProfiles()
                        runtime.clearCustomTrainedSignature()
                        runtime.clearWakeCaptures()
                    }
                }
            }, 162, 52, 136, 58)
        }
    }

    // ---------------------------------------------------------------- 接続

    private fun FrameLayout.linkTile(x: Int, title: String, orb: View, state: String, sub: String, action: View) = tile(x, 24, 316, 432, title) {
        place(orb, 82, 66, 150, 150)
        place(context.text(state, 30, bold = true, gravity = Gravity.CENTER).fit(288), 12, 230, 292, 40)
        place(context.text(sub, 17, Tone.text2, gravity = Gravity.CENTER_HORIZONTAL or Gravity.TOP, lines = 2, lineHeight = 24), 12, 276, 292, 50)
        place(action, 16, 352, 282, 62)
    }

    private fun FrameLayout.buildLink(st: EchoMuseUiState) {
        val linked = st.canTalkWithMuse
        val noWifi = st.linkStatusText == str(R.string.status_wifi_disconnected)
        linkTile(
            288, "Muse", faceOrb(linked), if (linked) str(R.string.settings_linked) else st.linkStatusText,
            if (linked) st.bleName else str(R.string.settings_link_returns),
            if (noWifi) {
                context.pill(str(R.string.settings_wifi), 20, 282, PillStyle.GO, lead = R.drawable.ic_wifi, leadSize = 26) {
                    context.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS))
                }
            } else {
                context.pill(str(R.string.settings_action_repair), 20, 282, tail = R.drawable.ic_next) { go(Page.PAIR) }
            },
        )
        linkTile(
            620, str(R.string.settings_row_token), symbolOrb(R.drawable.ic_key, 60),
            str(if (st.hasSdkToken) R.string.settings_token_registered else R.string.settings_token_unregistered),
            str(R.string.settings_token_from),
            context.pill(str(R.string.settings_token_change), 20, 282, tail = R.drawable.ic_next) { go(Page.TOKEN) },
        )
    }

    private fun faceOrb(linked: Boolean) = FrameLayout(context).apply {
        background = shape(if (linked) Tone.mint else Turn.WARN.color, 99f)
        addView(FaceView(context, gray = !linked), LayoutParams(MATCH_PARENT, MATCH_PARENT).apply { setMargins(5, 5, 5, 5) })
    }

    private fun symbolOrb(id: Int, size: Int) = FrameLayout(context).apply {
        background = shape(0x1AFFFFFF, 99f, Tone.edge)
        addView(context.icon(id, Tone.text2), LayoutParams(size, size, Gravity.CENTER))
    }

    private fun FrameLayout.buildPairing(st: EchoMuseUiState) {
        header(str(R.string.settings_action_repair))
        tile(288, 94, 300, 362) {
            val waiting = st.pairingWindowOpen
            place(
                if (paired) faceOrb(true) else if (waiting) PairingClock(context, st.pairingRemainingSec) else symbolOrb(R.drawable.ic_link, 64),
                65, 26, 170, 170,
            )
            val state = if (paired) R.string.settings_pair_done else if (waiting) R.string.settings_pair_waiting else R.string.settings_pair_title
            place(context.text(str(state), 30, bold = true, gravity = Gravity.CENTER).fit(276), 10, 208, 280, 40)
            val sub = if (paired || waiting) st.bleName
            else if (pairingStarted && st.pairingStatusText.isNotEmpty()) st.pairingStatusText else str(R.string.settings_pair_note)
            place(context.text(sub, 17, Tone.text2, gravity = Gravity.CENTER, lines = 2), 10, 250, 280, 36)
            val button = when {
                paired -> context.pill(str(R.string.stage_finish), 20, 266, PillStyle.GO) { go(Page.LINK) }
                waiting -> context.pill(str(R.string.settings_pair_stop), 20, 266) { runtime.stopBlePairing() }
                else -> context.pill(str(R.string.settings_pair_start), 20, 266, PillStyle.GO) {
                    pairingStarted = true
                    runtime.startBlePairing(force = true)
                }
            }
            place(button, 16, 290, 266, 58)
        }
        tile(604, 94, 332, 362, str(R.string.settings_pair_how)) {
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            listOf(R.string.settings_pair_how_1, R.string.settings_pair_how_2, R.string.settings_pair_how_3).forEachIndexed { i, step ->
                list.addView(LinearLayout(context).apply {
                    isBaselineAligned = false
                    addView(context.text("${i + 1}", 18, gravity = Gravity.CENTER).apply { background = shape(0, 18f, Tone.mint, 2) }, LinearLayout.LayoutParams(36, 36))
                    addView(context.text(str(step), 20, lines = 3, lineHeight = 29), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginStart = 14 })
                }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { bottomMargin = 14 })
            }
            place(list, 20, 66, 292, 280)
        }
    }

    private fun FrameLayout.buildToken() {
        header(str(R.string.settings_row_token))
        fun note(value: String) = context.text(value, 19, Tone.text2, lines = 4, lineHeight = 30)
        tile(288, 94, 316, 362, str(R.string.settings_token_pc)) {
            val list = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
            list.addView(note(str(R.string.settings_token_pc_how)))
            list.addView(context.text("pwsh scripts/set-sdk-token.ps1 mgst_…", 19, lines = 3, lineHeight = 28).apply {
                background = shape(0x57000000, 16f)
                setPadding(16, 14, 16, 14)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { setMargins(0, 14, 0, 14) })
            list.addView(note(str(R.string.settings_token_pc_done)))
            place(list, 20, 62, 276, 280)
        }
        tile(620, 94, 316, 362, str(R.string.settings_token_here)) {
            place(note(str(R.string.settings_token_here_how)).apply { gravity = Gravity.TOP }, 20, 62, 276, 130)
            place(context.pill(str(R.string.settings_token_enter), 20, 282) { enterToken() }, 16, 288, 282, 58)
        }
    }

    // ---------------------------------------------------------------- 確認

    private fun confirm(title: String, body: String, label: String, style: PillStyle, action: () -> Unit) {
        dialogs.removeAllViews()
        dialogs.setBackgroundColor(0xB8050B1C.toInt())
        dialogs.isClickable = true
        dialogs.visibility = View.VISIBLE
        dialogs.addView(FrameLayout(context).apply {
            background = shape(0xFF1A2547.toInt(), 36f, 0x33FFFFFF)
            place(context.text(hanging(title), 29, bold = true, lines = 2).fit(510, 22), 34, 32, 512, 44)
            place(context.text(body, 20, Tone.text2, lines = 3, lineHeight = 32, gravity = Gravity.TOP), 34, 90, 512, 100)
            place(context.pill(str(R.string.settings_dialog_no), 22, 248) { dismissDialog() }, 34, 202, 248, 64)
            place(context.pill(label, 22, 248, style) {
                dismissDialog()
                action()
            }, 298, 202, 248, 64)
        }, LayoutParams(580, 296, Gravity.CENTER))
    }

    private fun confirmReset() =
        confirm(str(R.string.settings_reset_title), str(R.string.settings_clear_body), str(R.string.cw_reset), PillStyle.DANGER_GO) {
            runtime.cancelTraining()
            change {
                engine.resetUnreadableLibrary()
                runtime.clearCustomTrainedSignature()
                runtime.clearWakeCaptures()
            }
        }

    private fun dismissDialog() {
        dialogs.visibility = View.GONE
        dialogs.removeAllViews()
    }

    private companion object {
        const val TOUCH_MS = 220L
        const val HIT_MS = 1_200L
    }
}

/** A number in the middle with its unit to the right. */
private class NumberView(
    context: Context, private val size: Float, private val unit: String = "", private val unitSize: Float = 0f,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var value = ""
        set(next) {
            field = next
            contentDescription = next + unit
            invalidate()
        }

    override fun onDraw(canvas: Canvas) = drawNumber(canvas, paint, width / 2f, height / 2f, value, size, unit, unitSize)
}

private class MinuteSlider(
    context: Context, private var value: Int, private val moved: (Int) -> Unit, private val chosen: (Int) -> Unit,
) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        contentDescription = context.getString(R.string.settings_row_call_limit)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        value = (1 + ((event.x - KNOB) / (width - 2 * KNOB) * 59)).let(Math::round).coerceIn(1, 60)
        moved(value)
        invalidate()
        if (event.action == MotionEvent.ACTION_UP || event.action == MotionEvent.ACTION_CANCEL) chosen(value)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val y = height / 2f
        val x = KNOB + (value - 1) / 59f * (width - 2 * KNOB)
        paint.color = 0x33FFFFFF
        canvas.drawRoundRect(0f, y - 3, width.toFloat(), y + 3, 3f, 3f, paint)
        paint.color = Tone.mint
        canvas.drawRoundRect(0f, y - 3, x, y + 3, 3f, 3f, paint)
        paint.color = Color.WHITE
        canvas.drawCircle(x, y, KNOB, paint)
    }

    private companion object {
        const val KNOB = 13f
    }
}

/** The circle of the voice screens in small. */
private class SmallOrb(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val mark = MarkPainter(context)
    private val light = RadialGradient(
        100f, 100f, 100f, intArrayOf(0x8C00D4FF.toInt(), 0x8C00D4FF.toInt(), 0x0000D4FF), floatArrayOf(0f, .7f, 1f), Shader.TileMode.CLAMP,
    )
    var turn = Turn.GO
        set(value) {
            field = value
            invalidate()
        }

    override fun onDraw(canvas: Canvas) {
        if (turn.speakNow) {
            paint.shader = light
            canvas.drawCircle(100f, 100f, 100f, paint)
            paint.shader = null
        }
        paint.color = turn.color
        canvas.drawCircle(100f, 100f, 72f, paint)
        if (turn == Turn.WARN) {
            canvas.translate(64f, 64f)
            context.tinted(R.drawable.ic_muted, Tone.markInk, 72).draw(canvas)
        } else {
            mark.draw(canvas, 100f, 100f, turn, small = true)
        }
        if (turn.speakNow) postInvalidateDelayed(33L)
    }
}

/** How long this device can still be found. */
private class PairingClock(context: Context, private val seconds: Int) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val c = width / 2f
        paint.style = Paint.Style.FILL
        paint.color = 0x9909152D.toInt()
        canvas.drawCircle(c, c, c, paint)
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 8f
        paint.color = 0x2EFFFFFF
        canvas.drawCircle(c, c, c - 4, paint)
        paint.color = Tone.mint
        val sweep = 360f * seconds / 600f
        canvas.drawArc(4f, 4f, width - 4f, width - 4f, 270f - sweep, sweep, false, paint)
        paint.style = Paint.Style.FILL
        drawNumber(canvas, paint, c, c, String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60), 58f)
    }
}
