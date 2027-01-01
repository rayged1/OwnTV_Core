package tv.own.owntv.core.database

import androidx.room.migration.Migration
import androidx.sqlite.SQLiteConnection
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Whether the database is being upgraded to this version's format right now — what both apps' "Performing
 * database migration" screen follows. On a large catalogue an upgrade rewrites every row and rebuilds the
 * search indexes, a minute or more on a TV, and until it ends the app has nothing to show.
 *
 * Every migration is wrapped by [watch], so a future version needs nothing here: its migration turns this on
 * when it starts, and the open that follows (or a failure) turns it off.
 */
object DatabaseUpgrade {

    private val _running = MutableStateFlow(false)
    val running: StateFlow<Boolean> = _running.asStateFlow()

    /** [migration], reporting while it runs. */
    fun watch(migration: Migration): Migration = object : Migration(migration.startVersion, migration.endVersion) {
        override fun migrate(connection: SQLiteConnection) {
            _running.value = true
            try {
                migration.migrate(connection)
            } catch (e: Throwable) {
                _running.value = false
                throw e
            }
        }
    }

    /** Something else that takes long runs before the database opens: the copy for going back. */
    internal fun working() {
        _running.value = true
    }

    /** The database is open: whatever ran before it has finished. */
    internal fun opened() {
        everOpened = true
        _running.value = held
    }

    /** Whether the database has been opened in this process. */
    @Volatile
    internal var everOpened = false
        private set

    @Volatile
    private var held = false

    /** Keeps the screen up beyond the open, until [release]: the data the app would show is not complete yet. */
    internal fun hold() {
        held = true
        _running.value = true
    }

    internal fun release() {
        held = false
        _running.value = false
    }
}
