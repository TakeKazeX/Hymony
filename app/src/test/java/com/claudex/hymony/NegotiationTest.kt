package com.claudex.hymony

import com.claudex.hymony.ble.*
import com.claudex.hymony.p2p.Band
import com.claudex.hymony.p2p.Membership
import com.claudex.hymony.protocol.bytes
import com.claudex.hymony.protocol.numbers
import java.util.HexFormat
import org.junit.Assert.*
import org.junit.Test

/** Messages called recorded were sent by an AITO M9, here with other names and addresses. */
class NegotiationTest {
    private val group = Membership("DIRECT-f20b-9281", "secret12", 5745, "06:11:22:33:44:55")
    private fun hex(text: String) = HexFormat.of().parseHex(text)

    @Test fun readsRecordedRequest() {
        val request = Request.parse(hex("e56c158683839681818281838184818681878089818b71ac8a13889181"))
        assertEquals(mapOf(1 to 1, 2 to 1, 3 to 1, 4 to 1, 6 to 1, 7 to 0, 9 to 1, 11 to 5745, 10 to 1043, 17 to 1),
            request.values)
        assertTrue(request.owner)
        assertEquals(group.mark, request.mark)
    }

    @Test fun readsRecordedStationOfTheCar() {
        val request = Request.parse(hex("e56c1586838397818182818381848186818771ac89818b71ac8a13889181"))
        assertEquals(5745, request.band.station)
        assertTrue(request.owner)
    }

    @Test fun requestSurvives() {
        val request = Request.parse(Request.encode(Band(setOf(5180, 5745), 5180), null))
        assertFalse(request.owner)
        assertEquals(0, request.values[9])
        assertEquals(0, request.mark)
        assertEquals(setOf(5180, 5745), request.band.channels)
        assertEquals(5180, request.band.station)
    }

    @Test fun requestLeavesTheGroupToThePeer() {
        assertTrue(Request.parse(Request.encode(Band(), null)).opens)
        assertFalse(Request.parse(Request.encode(Band(), null, opens = false)).opens)
    }

    @Test fun madeUpAddressesAreLocal() {
        assertEquals("ae:bb:cc:dd:ee:ff", stationAddress(hex("afbbccddeeff")))
    }

    @Test fun requestNamesTheGroupToReuse() {
        val values = Request.parse(Request.encode(Band(), group)).values
        assertEquals(listOf(2, 5745, 1043), listOf(values[9], values[11], values[10]))
    }

    @Test fun refusesRequestsForOtherChannels() {
        assertThrows(IllegalArgumentException::class.java) { Request.parse(numbers(5, 3, 0)) }
    }

    /** The car repeats the request after its answer. */
    @Test fun readsRecordedAnswers() {
        assertEquals(Answer.Accepted(OWNER, 0), Answer.parse(
            hex("838183810183839b818182818381848186818c81857083878089808b808a8090819181e56c1586")))
        assertEquals(Answer.Reuse, Answer.parse(
            hex("838383810383839d818182818381848186818c81857083878089828b71ac8a138890819181e56c1586")))
    }

    @Test fun answersSurvive() {
        listOf(Answer.Accepted(OWNER, 5745), Answer.Accepted(CLIENT, 2412), Answer.Busy, Answer.Reuse, Answer.Refused(3, 4))
            .forEach { assertEquals(it, Answer.parse(it.encode())) }
    }

    @Test fun writesAnswersLikeHuaweiShare() {
        assertArrayEquals(hex("8383838103"), Answer.Reuse.encode())
        assertArrayEquals(numbers(3, 2), Answer.Busy.encode())
    }

    @Test fun refusesUnknownRoles() {
        assertThrows(IllegalArgumentException::class.java) { Answer.parse(numbers(3, 1, 3, 1) + bytes(3)) }
    }

    @Test fun readsInvitations() {
        val text = "192.168.86.5##DIRECT-f20b-9281\n02:11:22:33:44:a5\nsecret12\n5745##version:3##38171"
        val invitation = Invitation.parse(text.toByteArray())!!
        assertEquals(Invitation("192.168.86.5", "DIRECT-f20b-9281", "02:11:22:33:44:a5", "secret12", 5745, 38171), invitation)
        assertEquals(text, invitation.encode().decodeToString())
        assertFalse("secret12" in invitation.toString())
    }

    @Test fun ignoresBrokenInvitations() {
        listOf("", "busy", "192.168.86.5##name\nmac\nsecret12##version:3##38171",
            "192.168.86.5##name\nmac\nsecret12\n5745##version:3##0", "192.168.86.5##name\nmac\nsecret12\n5745##version:3")
            .forEach { assertNull(it, Invitation.parse(it.toByteArray())) }
    }

    @Test fun readsRecordedReplyToReuse() = assertEquals(Contact("02:11:22:33:44:7b", "192.168.86.1", 46517),
        Contact.parse(hex("30323a31313a32323a33333a34343a376223233139322e3136382e38362e3123233436353137")))

    /** The one that asks connects by itself, so it names no port. */
    @Test fun readsRecordedRequestToReuse() = assertEquals(Contact("02:11:22:33:44:7b", "192.168.86.1", 0),
        Contact.parse(hex("30323a31313a32323a33333a34343a376223233139322e3136382e38362e31232330")))

    @Test fun contactSurvives() {
        val contact = Contact(group.mac, "192.168.86.202", 34451)
        assertEquals("06:11:22:33:44:55##192.168.86.202##34451", contact.encode().decodeToString())
        assertEquals(contact, Contact.parse(contact.encode()))
    }

    @Test fun ignoresRefusedReuse() {
        listOf("busy", "", "02:11:22:33:44:2a##host##1", "a##192.168.86.1", "a##192.168.86.1##65536")
            .forEach { assertNull(it, Contact.parse(it.toByteArray())) }
    }
}
