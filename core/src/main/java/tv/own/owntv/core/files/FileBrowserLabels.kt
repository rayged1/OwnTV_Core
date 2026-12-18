package tv.own.owntv.core.files

import androidx.annotation.StringRes
import tv.own.owntv.core.R

@get:StringRes
val FileSort.labelRes: Int
    get() = when (this) {
        FileSort.NAME -> R.string.common_name
        FileSort.DATE -> R.string.files_modified
        FileSort.SIZE -> R.string.settings_size
        FileSort.TYPE -> R.string.settings_source_type
    }

