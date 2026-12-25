package com.yuybox.core.link

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/** subscription-userinfo 响应头解析测试。 */
class SubscriptionUserInfoTest {
    @Test
    fun standardHeader() {
        val info = SubscriptionUserInfo.parse("upload=100; download=200; total=1000; expire=1700000000")
        assertNotNull(info)
        info!!
        assertEquals(100L, info.upload)
        assertEquals(200L, info.download)
        assertEquals(1000L, info.total)
        assertEquals(1700000000L, info.expireEpochSeconds)
        assertEquals(300L, info.used)
        assertEquals(700L, info.remaining)
    }

    @Test
    fun reorderedWithUnknownKeysAndNoSpaces() {
        val info = SubscriptionUserInfo.parse("expire=1700000000;foo=bar;total=1000;download=200;upload=100")
        assertNotNull(info)
        info!!
        assertEquals(100L, info.upload)
        assertEquals(200L, info.download)
        assertEquals(1000L, info.total)
        assertEquals(1700000000L, info.expireEpochSeconds)
    }

    @Test
    fun toleratesSpacesAndTrailingSemicolon() {
        val info = SubscriptionUserInfo.parse(" upload = 10 ; download = 20 ; total = 30 ; expire = 40 ; ")
        assertNotNull(info)
        info!!
        assertEquals(10L, info.upload)
        assertEquals(20L, info.download)
        assertEquals(30L, info.total)
        assertEquals(40L, info.expireEpochSeconds)
    }

    @Test
    fun caseInsensitiveKeys() {
        val info = SubscriptionUserInfo.parse("UPLOAD=1; Download=2; Total=3; EXPIRE=4")
        assertNotNull(info)
        info!!
        assertEquals(1L, info.upload)
        assertEquals(2L, info.download)
        assertEquals(3L, info.total)
        assertEquals(4L, info.expireEpochSeconds)
    }

    @Test
    fun partialHeaderKeepsDefaults() {
        val info = SubscriptionUserInfo.parse("total=1000")
        assertNotNull(info)
        info!!
        assertEquals(0L, info.upload)
        assertEquals(0L, info.download)
        assertEquals(1000L, info.total)
        assertEquals(0L, info.expireEpochSeconds)
    }

    @Test
    fun missingKnownKeysReturnsNull() {
        assertNull(SubscriptionUserInfo.parse(null))
        assertNull(SubscriptionUserInfo.parse(""))
        assertNull(SubscriptionUserInfo.parse("   "))
        assertNull(SubscriptionUserInfo.parse("foo=bar; baz=qux"))
        assertNull(SubscriptionUserInfo.parse("not-a-header"))
    }

    @Test
    fun malformedValueDoesNotCrash() {
        val info = SubscriptionUserInfo.parse("upload=abc; download=20; total=1000; expire=notanumber")
        assertNotNull(info)
        info!!
        assertEquals(0L, info.upload)
        assertEquals(20L, info.download)
        assertEquals(1000L, info.total)
        assertEquals(0L, info.expireEpochSeconds)
    }

    @Test
    fun fullHeaderLineWithNamePrefix() {
        val info = SubscriptionUserInfo.parse("subscription-userinfo: upload=1; download=2; total=3; expire=4")
        assertNotNull(info)
        info!!
        assertEquals(1L, info.upload)
        assertEquals(2L, info.download)
        assertEquals(3L, info.total)
        assertEquals(4L, info.expireEpochSeconds)
    }
}
