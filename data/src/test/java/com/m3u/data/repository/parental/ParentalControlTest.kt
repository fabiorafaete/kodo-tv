package com.m3u.data.repository.parental

import com.m3u.data.database.dao.PlaylistCategory
import com.m3u.data.database.model.Channel
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class ParentalControlTest {
    private val store = object : PinStore {
        var pin: StoredPin? = null
        override fun read() = pin
        override fun write(pin: StoredPin?) {
            this.pin = pin
        }
    }
    private var moment = Moment(boot = 1, elapsed = 1_000L)

    /** As when the app is opened again. */
    private fun open() = ParentalControlImpl(store) { moment }
    private fun pass(minutes: Int) {
        moment = moment.copy(elapsed = moment.elapsed + minutes * 60_000L)
    }

    @Test
    fun `it is locked from the start and only the right pin opens it`() = runBlocking {
        val control = open()
        assertEquals(ParentalState.OFF, control.state.value)
        control.create("271828")
        assertEquals(ParentalState.LOCKED, control.state.value)
        assertEquals(PinAnswer.Wrong(4), control.unlock("000000"))
        assertEquals(ParentalState.LOCKED, control.state.value)
        assertEquals(PinAnswer.Right, control.unlock("271828"))
        assertEquals(ParentalState.UNLOCKED, control.state.value)
        assertEquals(ParentalState.LOCKED, open().state.value)
        control.create("111112")
        assertEquals(PinAnswer.Right, control.check("271828"))
    }

    @Test
    fun `the pin itself is not stored`() = runBlocking {
        open().create("271828")
        assertFalse("271828" in store.pin!!.hash.decodeToString())
    }

    @Test
    fun `too many wrong ones make it wait, longer each time`() = runBlocking {
        open().create("271828")
        repeat(4) { assertIs<PinAnswer.Wrong>(open().unlock("000000")) }
        assertEquals(PinAnswer.Wait(60_000L), open().unlock("000000"))
        assertIs<PinAnswer.Wait>(open().unlock("271828"))
        pass(minutes = 1)
        assertEquals(PinAnswer.Wait(5 * 60_000L), open().unlock("000000"))
        moment = Moment(boot = 2, elapsed = 10L)
        assertEquals(PinAnswer.Wait(5 * 60_000L), open().unlock("271828"))
        pass(minutes = 5)
        assertEquals(PinAnswer.Right, open().unlock("271828"))
        assertEquals(PinAnswer.Wrong(4), open().unlock("000000"))
    }

    @Test
    fun `changing and removing ask for the pin`() = runBlocking {
        val control = open()
        control.create("271828")
        assertIs<PinAnswer.Wrong>(control.change("000000", "314159"))
        assertEquals(PinAnswer.Right, control.change("271828", "314159"))
        assertIs<PinAnswer.Wrong>(control.remove("271828"))
        assertEquals(PinAnswer.Right, control.remove("314159"))
        assertEquals(ParentalState.OFF, control.state.value)
    }

    @Test
    fun `leaving the app for a while locks it`() = runBlocking {
        val control = open()
        control.create("271828")
        control.unlock("271828")
        control.onAppHidden()
        pass(minutes = 4)
        control.onAppShown()
        assertEquals(ParentalState.UNLOCKED, control.state.value)
        control.onAppHidden()
        pass(minutes = 5)
        control.onAppShown()
        assertEquals(ParentalState.LOCKED, control.state.value)
    }

    @Test
    fun `easy pins are known`() {
        listOf("000000", "123456", "654321", "999999").forEach { assertTrue(isEasyPin(it), it) }
        listOf("271828", "112233", "135790", "010101").forEach { assertFalse(isEasyPin(it), it) }
    }

    @Test
    fun `adult categories are known by the name`() {
        listOf("+18 ADULTOS", "[XXX] ADULTOS", "ONLYFANS/PRIVACY - 24H", "+18 LGBT - 24H", "Filmes 18+", "Erótico")
            .forEach { assertTrue(isAdultCategory(it), it) }
        listOf("Adult Swim", "DORAMAS 24H", "Canal 18", "LANCAMENTOS 2018").forEach { assertFalse(isAdultCategory(it), it) }
    }

    @Test
    fun `what each state lets through`() {
        val adult = channel("+18 ADULTOS")
        val hidden = channel("AGRO")
        val common = channel("BAND")
        fun rule(state: ParentalState) = ContentRule(state, mapOf("list" to setOf("AGRO")))
        fun ContentRule.lets(channel: Channel) =
            allows(channel) to allowsInSearch(channel.playlistUrl, channel.category)

        assertEquals(true to false, rule(ParentalState.OFF).lets(adult))
        assertEquals(true to false, rule(ParentalState.OFF).lets(hidden))
        assertEquals(false to false, rule(ParentalState.LOCKED).lets(adult))
        assertEquals(false to false, rule(ParentalState.LOCKED).lets(hidden))
        assertEquals(true to true, rule(ParentalState.UNLOCKED).lets(adult))
        assertEquals(true to false, rule(ParentalState.UNLOCKED).lets(hidden))
        ParentalState.entries.forEach { assertEquals(true to true, rule(it).lets(common)) }
    }

    @Test
    fun `nothing adult on the home, not even after the pin`() {
        ParentalState.entries.forEach { state ->
            assertFalse(ContentRule(state).allowsOnHome(channel("[XXX] ADULTOS")), state.name)
            assertTrue(ContentRule(state).allowsOnHome(channel("BAND")), state.name)
        }
    }

    @Test
    fun `the categories to leave out are one text`() {
        assertEquals("", leftOut(emptyList()).text)
        val text = leftOut(listOf(PlaylistCategory("a", "X"), PlaylistCategory("b", "Y"))).text
        assertEquals("\na\tX\nb\tY\n", text)
    }

    private fun channel(category: String) =
        Channel(url = category, category = category, title = category, playlistUrl = "list")
}
