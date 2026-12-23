package com.claudex.hymony

import com.claudex.hymony.p2p.Membership
import org.junit.Assert.assertEquals
import org.junit.Test

class MembershipTest {
    private val group = Membership("DIRECT-f20b-9281", "secret12", 5745, "02:11:22:33:44:2a")

    /** The value an AITO M9 advertised for a group whose name has the same sum. */
    @Test fun marksGroupsLikeHuaweiShare() = assertEquals(1043, group.mark)

    @Test fun survivesStorage() = assertEquals(group, Membership.decode(group.encode()))
}
