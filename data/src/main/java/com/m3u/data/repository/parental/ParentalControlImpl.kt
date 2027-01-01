package com.m3u.data.repository.parental

import android.content.Context
import android.os.SystemClock
import android.provider.Settings
import android.util.Base64
import androidx.core.content.edit
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

/** What is kept between one time the app is open and the next. */
internal data class StoredPin(
    val salt: ByteArray,
    val hash: ByteArray,
    /** Wrong ones in a row. */
    val tries: Int = 0,
    /** When the last wait began, and how long it is. */
    val waitFrom: Moment? = null,
    val waitMillis: Long = 0L,
)

/** The time since the phone started: unlike the clock, nobody can put it forward. */
internal data class Moment(val boot: Int, val elapsed: Long)

internal interface PinStore {
    fun read(): StoredPin?

    /** On the disk when it returns, so closing the app does not give the tries back. */
    fun write(pin: StoredPin?)
}

@Singleton
internal class ParentalControlImpl(
    private val store: PinStore,
    private val now: () -> Moment,
) : ParentalControl {
    @Inject
    constructor(@ApplicationContext context: Context) : this(
        store = PreferencesPinStore(context),
        now = {
            Moment(
                boot = Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, 0),
                elapsed = SystemClock.elapsedRealtime(),
            )
        },
    )

    private val mutex = Mutex()
    private var hiddenAt: Moment? = null
    private val _state = MutableStateFlow(
        if (store.read() == null) ParentalState.OFF else ParentalState.LOCKED
    )
    override val state: StateFlow<ParentalState> = _state.asStateFlow()

    override suspend fun create(pin: String) = exclusively {
        if (store.read() == null) {
            store.write(newPin(pin))
            _state.value = ParentalState.LOCKED
        }
    }

    override suspend fun check(pin: String): PinAnswer = exclusively { answerTo(pin) }

    override suspend fun unlock(pin: String): PinAnswer = exclusively {
        answerTo(pin).also { if (it == PinAnswer.Right) _state.value = ParentalState.UNLOCKED }
    }

    override suspend fun change(current: String, new: String): PinAnswer = exclusively {
        answerTo(current).also { if (it == PinAnswer.Right) store.write(newPin(new)) }
    }

    override suspend fun remove(pin: String): PinAnswer = exclusively {
        answerTo(pin).also {
            if (it == PinAnswer.Right) {
                store.write(null)
                _state.value = ParentalState.OFF
            }
        }
    }

    override fun lock() {
        _state.compareAndSet(ParentalState.UNLOCKED, ParentalState.LOCKED)
    }

    override fun onAppHidden() {
        hiddenAt = now()
    }

    override fun onAppShown() {
        val since = hiddenAt ?: return
        hiddenAt = null
        if (now().elapsed - since.elapsed >= RELOCK_AFTER) lock()
    }

    private suspend fun <T> exclusively(block: () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock { block() }
    }

    private fun answerTo(pin: String): PinAnswer {
        val stored = store.read() ?: return PinAnswer.Right
        val moment = now()
        stored.waitFrom?.let { from ->
            // Restarting the phone starts the wait again, instead of ending it.
            val since = if (from.boot == moment.boot) from else moment.also {
                store.write(stored.copy(waitFrom = it))
            }
            val left = since.elapsed + stored.waitMillis - moment.elapsed
            if (left > 0) return PinAnswer.Wait(left)
        }
        // Counted before it is checked: closing the app in between must not be a way around.
        val tries = stored.tries + 1
        store.write(stored.copy(tries = tries, waitFrom = null, waitMillis = 0L))
        if (MessageDigest.isEqual(hash(pin, stored.salt), stored.hash)) {
            store.write(stored.copy(tries = 0, waitFrom = null, waitMillis = 0L))
            return PinAnswer.Right
        }
        if (tries < FREE_TRIES) return PinAnswer.Wrong(FREE_TRIES - tries)
        val wait = WAITS[(tries - FREE_TRIES).coerceAtMost(WAITS.lastIndex)]
        store.write(stored.copy(tries = tries, waitFrom = moment, waitMillis = wait))
        return PinAnswer.Wait(wait)
    }

    private fun newPin(pin: String): StoredPin {
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        return StoredPin(salt = salt, hash = hash(pin, salt))
    }

    private fun hash(pin: String, salt: ByteArray): ByteArray = SecretKeyFactory
        .getInstance("PBKDF2WithHmacSHA256")
        .generateSecret(PBEKeySpec(pin.toCharArray(), salt, 120_000, 256))
        .encoded

    private companion object {
        const val FREE_TRIES = 5
        val WAITS = listOf(1.minutes, 5.minutes, 15.minutes, 1.hours).map { it.inWholeMilliseconds }
        val RELOCK_AFTER = 5.minutes.inWholeMilliseconds
    }
}

private class PreferencesPinStore(context: Context) : PinStore {
    private val preferences = context.getSharedPreferences("parental-control", Context.MODE_PRIVATE)

    override fun read(): StoredPin? {
        val salt = preferences.getString("salt", null) ?: return null
        val hash = preferences.getString("hash", null) ?: return null
        return StoredPin(
            salt = Base64.decode(salt, Base64.NO_WRAP),
            hash = Base64.decode(hash, Base64.NO_WRAP),
            tries = preferences.getInt("tries", 0),
            waitFrom = if ("wait-from" !in preferences) null else Moment(
                boot = preferences.getInt("wait-boot", 0),
                elapsed = preferences.getLong("wait-from", 0L),
            ),
            waitMillis = preferences.getLong("wait", 0L),
        )
    }

    override fun write(pin: StoredPin?) = preferences.edit(commit = true) {
        clear()
        if (pin == null) return@edit
        putString("salt", Base64.encodeToString(pin.salt, Base64.NO_WRAP))
        putString("hash", Base64.encodeToString(pin.hash, Base64.NO_WRAP))
        putInt("tries", pin.tries)
        pin.waitFrom?.let { from ->
            putInt("wait-boot", from.boot)
            putLong("wait-from", from.elapsed)
            putLong("wait", pin.waitMillis)
        }
    }
}
