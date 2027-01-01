package com.waveshare.app.ui

import androidx.appcompat.app.AlertDialog
import com.google.android.material.color.MaterialColors

/**
 * Small finishing touches for the themed MaterialAlertDialogBuilder dialogs (v0.29.0).
 *
 * The WaveShare dialog theme already supplies the 22dp card, bold 18sp title, calm body and
 * text buttons, so only the destructive confirmations need one extra step: the positive answer
 * turns danger red instead of the calm ocean blue, so "영구 삭제" / "지우기" never reads like
 * the safe default answer.
 */
object WaveDialogs {

    private const val FALLBACK_DANGER = 0xFFDC2626.toInt()

    /**
     * Paints the positive button of [dialog] danger red (the theme's colorError: #DC2626 day,
     * #FF8A8A night, #FF8A8A on the music sheet). Call it after `show()`, because AlertDialog
     * creates its buttons when it is shown.
     */
    fun markPositiveDanger(dialog: AlertDialog) {
        val button = dialog.getButton(AlertDialog.BUTTON_POSITIVE) ?: return
        val color = MaterialColors.getColor(
            button,
            com.google.android.material.R.attr.colorError,
            FALLBACK_DANGER,
        )
        button.setTextColor(color)
    }
}
