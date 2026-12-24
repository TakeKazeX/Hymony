package com.claudex.hymony

import org.junit.Assert.assertEquals
import org.junit.Test

class UpdatesTest {
    @Test fun packageIsNextToItsManifest() {
        val manifest = """{"versionCode":12,"versionName":"0.1.1-snapshot.12","apk":"Hymony-0.1.1-snapshot.12.apk","size":345}"""
        assertEquals(Release(12, "0.1.1-snapshot.12",
            "https://github.com/TakeKazeX/Hymony/releases/download/snapshot/Hymony-0.1.1-snapshot.12.apk", 345),
            parseRelease(Channel.SNAPSHOT, manifest))
    }
}
