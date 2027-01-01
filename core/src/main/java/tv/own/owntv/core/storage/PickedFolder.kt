package tv.own.owntv.core.storage

import androidx.annotation.StringRes
import tv.own.owntv.core.R

/** What became of the folder the user picked for downloads and recordings, and what to tell them. */
enum class PickedFolder(@param:StringRes val message: Int?) {
    USED(null),

    /** A drive this Android only lets the app write to inside the app's own folder, so that one is used. */
    APP_FOLDER(R.string.content_storage_app_folder_used),

    /** Nothing can be written there; the previous choice stays. */
    REFUSED(R.string.content_storage_folder_not_writable),
}
