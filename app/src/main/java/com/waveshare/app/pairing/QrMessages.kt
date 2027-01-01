package com.waveshare.app.pairing

import androidx.annotation.StringRes
import com.waveshare.app.R

/**
 * One place that turns a [QrReject] into the friendly Korean explanation shown to the user,
 * shared by the scanner's banner ([QrScannerActivity]) and the main screen's toast
 * ([com.waveshare.app.ui.MainActivity]), so the same refused code always says the same thing.
 */
object QrMessages {

    @StringRes
    fun errorRes(reason: QrReject): Int = when (reason) {
        QrReject.UNSUPPORTED_VERSION -> R.string.qr_error_version
        QrReject.INVALID_PORT -> R.string.qr_error_port
        QrReject.TOO_LONG -> R.string.qr_error_too_long
        QrReject.INVALID_HOST, QrReject.MISSING_IP -> R.string.qr_error_host
        QrReject.BAD_SCHEME, QrReject.MALFORMED, QrReject.INVALID_ENCODING,
        QrReject.INVALID_NAME, QrReject.INVALID_TOKEN -> R.string.qr_error_not_pair
        QrReject.EMPTY, QrReject.CONTROL_CHARS -> R.string.qr_error_generic
    }
}
