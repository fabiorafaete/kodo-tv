package com.m3u.data.repository.parental

import kotlinx.coroutines.flow.StateFlow

/** Keeps adult content, and what the person hid, out of the app until the PIN is typed. */
interface ParentalControl {
    val state: StateFlow<ParentalState>

    /** Turns it on, already locked. Does nothing when there is a PIN. */
    suspend fun create(pin: String)

    /** Checks the PIN without changing anything else. */
    suspend fun check(pin: String): PinAnswer

    suspend fun unlock(pin: String): PinAnswer
    suspend fun change(current: String, new: String): PinAnswer

    /** Turns it off. */
    suspend fun remove(pin: String): PinAnswer
    fun lock()

    /** Leaving the app for a while locks it again. */
    fun onAppHidden()
    fun onAppShown()
}

enum class ParentalState { OFF, LOCKED, UNLOCKED }

sealed interface PinAnswer {
    data object Right : PinAnswer
    data class Wrong(val triesLeft: Int) : PinAnswer

    /** Too many wrong ones. Not even the right one is accepted before this. */
    data class Wait(val millis: Long) : PinAnswer
}

const val PIN_LENGTH = 6

/** The ones anybody tries first: 000000, 123456, 654321. */
fun isEasyPin(pin: String): Boolean = pin.zipWithNext { a, b -> b - a }.distinct()
    .let { steps -> steps.size <= 1 && steps.all { it in -1..1 } }
