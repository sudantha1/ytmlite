package com.sonicpulse.music.ui

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import com.sonicpulse.music.R

/**
 * Shared dialogs for the app's expressive dark style. The stock AlertDialog chrome (grey panel,
 * radio list, plain text buttons) clashed with the rest of the UI — see the account sheet, which
 * uses the same recipe: custom layout + transparent window background.
 */
object AppDialogs {

    data class Choice(
        val id: String,
        val label: String,
        val desc: String? = null,
        val iconRes: Int? = null
    )

    /**
     * A labelled picker. [selectedId] gets the highlighted row, and when [orderDesc] is non-null
     * an "A → Z / Z → A" segment is appended so the direction control lives next to the sort key
     * instead of only on the toolbar icon.
     */
    fun showChoice(
        activity: Activity,
        title: String,
        subtitle: String? = null,
        headerIconRes: Int? = null,
        choices: List<Choice>,
        selectedId: String?,
        footnote: String? = null,
        orderDesc: Boolean? = null,
        orderLabels: Pair<String, String> = "A → Z" to "Z → A",
        onSelected: (Choice) -> Unit,
        onOrderSelected: ((Boolean) -> Unit)? = null
    ) {
        val sheet = LayoutInflater.from(activity).inflate(R.layout.dialog_choice, null, false)
        val dialog = AlertDialog.Builder(activity).setView(sheet).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        if (!com.sonicpulse.music.ui.motion.Motion.enabled) dialog.window?.setWindowAnimations(0)

        sheet.findViewById<TextView>(R.id.tvChoiceTitle).text = title
        val subtitleView = sheet.findViewById<TextView>(R.id.tvChoiceSubtitle)
        subtitleView.text = subtitle.orEmpty()
        subtitleView.visibility = if (subtitle.isNullOrBlank()) View.GONE else View.VISIBLE

        val headerIcon = sheet.findViewById<ImageView>(R.id.ivChoiceHeaderIcon)
        if (headerIconRes != null) headerIcon.setImageResource(headerIconRes)

        val footnoteView = sheet.findViewById<TextView>(R.id.tvChoiceFootnote)
        footnoteView.text = footnote.orEmpty()
        footnoteView.visibility = if (footnote.isNullOrBlank()) View.GONE else View.VISIBLE

        val container = sheet.findViewById<LinearLayout>(R.id.lpChoiceOptions)
        val rows = ArrayList<Pair<Choice, View>>(choices.size)
        choices.forEach { choice ->
            val row = LayoutInflater.from(activity)
                .inflate(R.layout.item_dialog_choice, container, false)
            row.findViewById<TextView>(R.id.tvChoiceLabel).text = choice.label
            val desc = row.findViewById<TextView>(R.id.tvChoiceDesc)
            desc.text = choice.desc.orEmpty()
            desc.visibility = if (choice.desc.isNullOrBlank()) View.GONE else View.VISIBLE

            val iconBox = row.findViewById<View>(R.id.flChoiceIcon)
            if (choice.iconRes != null) {
                iconBox.visibility = View.VISIBLE
                row.findViewById<ImageView>(R.id.ivChoiceIcon).setImageResource(choice.iconRes)
            }
            row.setOnClickListener {
                dialog.dismiss()
                onSelected(choice)
            }
            rows.add(choice to row)
            container.addView(row)
        }
        fun repaintSelection(id: String?) {
            rows.forEach { (choice, row) -> paintChoiceRow(activity, row, choice.id == id) }
        }
        repaintSelection(selectedId)

        val orderRow = sheet.findViewById<LinearLayout>(R.id.lpChoiceOrder)
        if (orderDesc == null || onOrderSelected == null) {
            orderRow.visibility = View.GONE
        } else {
            orderRow.visibility = View.VISIBLE
            val asc = sheet.findViewById<TextView>(R.id.btnChoiceAsc)
            val desc2 = sheet.findViewById<TextView>(R.id.btnChoiceDesc)
            asc.text = orderLabels.first
            desc2.text = orderLabels.second
            fun paint(descending: Boolean) {
                paintPill(activity, asc, !descending)
                paintPill(activity, desc2, descending)
            }
            paint(orderDesc)
            asc.setOnClickListener {
                paint(false)
                onOrderSelected(false)
            }
            desc2.setOnClickListener {
                paint(true)
                onOrderSelected(true)
            }
        }

        sheet.findViewById<View>(R.id.btnChoiceClose).setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    /** Name prompt for a new playlist; [onAccount] decides the wording about where it is stored. */
    fun showNewPlaylist(
        activity: Activity,
        onAccount: Boolean,
        presetName: String = "",
        onCreate: (String) -> Unit
    ) {
        val sheet = LayoutInflater.from(activity).inflate(R.layout.dialog_new_playlist, null, false)
        val dialog = AlertDialog.Builder(activity).setView(sheet).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        if (!com.sonicpulse.music.ui.motion.Motion.enabled) dialog.window?.setWindowAnimations(0)
        dialog.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)

        val input = sheet.findViewById<EditText>(R.id.etPlaylistName)
        input.setText(presetName)
        input.setSelection(input.text.length)

        sheet.findViewById<TextView>(R.id.tvPlaylistDialogTitle).text =
            if (onAccount) "Added to your YouTube Music library" else "Saved on this device"

        sheet.findViewById<ImageView>(R.id.ivPlaylistScopeIcon)
            .setImageResource(if (onAccount) R.drawable.ic_account else R.drawable.ic_cached)
        sheet.findViewById<TextView>(R.id.tvPlaylistScopeTitle).text =
            if (onAccount) "Syncs to your YouTube account" else "Local playlist"
        sheet.findViewById<TextView>(R.id.tvPlaylistScopeDesc).text = if (onAccount) {
            "It shows up on every device signed in, and in YouTube Music itself."
        } else {
            "Only this phone can see it — sign in to sync playlists to the cloud."
        }
        sheet.findViewById<TextView>(R.id.tvPlaylistFootnote).text = if (onAccount) {
            "Tip: adding a song here writes straight to YouTube Music — no re-upload needed."
        } else {
            "You can add the playing song to this playlist from Now Playing → Add to playlist."
        }

        val footnote = sheet.findViewById<TextView>(R.id.tvPlaylistFootnote)
        val footnoteDefaultColor = ContextCompat.getColor(activity, R.color.text_muted)

        fun submit() {
            val title = input.text.toString().trim()
            if (title.isEmpty()) {
                footnote.text = "Give the playlist a name first"
                footnote.setTextColor(ContextCompat.getColor(activity, R.color.text_primary))
                input.requestFocus()
                return
            }
            hideKeyboard(activity, input)
            dialog.dismiss()
            onCreate(title)
        }

        sheet.findViewById<View>(R.id.btnPlaylistCreate).setOnClickListener { submit() }
        sheet.findViewById<View>(R.id.btnPlaylistCancel).setOnClickListener { dialog.dismiss() }
        sheet.findViewById<View>(R.id.btnPlaylistClose).setOnClickListener { dialog.dismiss() }
        input.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_DONE) {
                submit()
                true
            } else {
                false
            }
        }
        input.post {
            input.requestFocus()
            footnote.setTextColor(footnoteDefaultColor)
        }
        dialog.show()
    }

    private fun paintChoiceRow(activity: Activity, row: View, selected: Boolean) {
        row.setBackgroundResource(
            if (selected) R.drawable.bg_settings_option_selected else R.drawable.bg_settings_option
        )
        val check = row.findViewById<ImageView>(R.id.ivChoiceCheck)
        check.visibility = if (selected) View.VISIBLE else View.GONE
        val icon = row.findViewById<ImageView>(R.id.ivChoiceIcon)
        icon.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(
                activity,
                if (selected) R.color.text_primary else R.color.text_secondary
            )
        )
        row.findViewById<TextView>(R.id.tvChoiceLabel).setTextColor(
            ContextCompat.getColor(activity, if (selected) R.color.text_primary else R.color.text_secondary)
        )
    }

    private fun paintPill(activity: Activity, pill: TextView, active: Boolean) {
        pill.setBackgroundResource(if (active) R.drawable.bg_btn_solid else R.drawable.bg_btn_ghost)
        pill.setTextColor(
            ContextCompat.getColor(activity, if (active) R.color.accent_on_pill else R.color.text_secondary)
        )
    }

    private fun hideKeyboard(activity: Activity, view: View) {
        val imm = activity.getSystemService(InputMethodManager::class.java)
        imm?.hideSoftInputFromWindow(view.windowToken, 0)
    }
}
