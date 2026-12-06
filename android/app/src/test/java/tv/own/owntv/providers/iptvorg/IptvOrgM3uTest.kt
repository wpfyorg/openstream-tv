package tv.own.owntv.providers.iptvorg

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import tv.own.owntv.providers.playback.PlaybackProtocol

/**
 * Offline coverage for the official feed parser: identity, alternates, categories/logos and the
 * reject rules that keep public-feed entries from becoming private or credential-bearing requests.
 */
class IptvOrgM3uTest {

    private fun parse(vararg lines: String, limits: IptvOrgLimits = IptvOrgLimits()) =
        IptvOrgM3u.parse(lines.asSequence(), limits)

    private fun entry(
        attributes: String,
        name: String,
        url: String,
    ): List<IptvOrgCatalogEntry> = parse(
        "#EXTM3U",
        "#EXTINF:-1 $attributes,$name",
        url,
    )

    @Test
    fun `a feed ending inside a channel block is rejected instead of deleting its URL-less channel`() {
        assertThrows(IllegalArgumentException::class.java) {
            parse(
                "#EXTM3U",
                "#EXTINF:-1 tvg-id=\"One.uk\",One",
                "https://cdn.example.com/one.m3u8",
                "#EXTINF:-1 tvg-id=\"Two.uk\",Two",
            )
        }
    }

    @Test
    fun `parses HLS and DASH entries with categories and public logos`() {
        val entries = parse(
            "#EXTM3U x-tvg-url=\"https://epg.example.com/guide.xml\"",
            "#EXTINF:-1 tvg-id=\"NewsOne.uk\" tvg-logo=\"https://cdn.example.com/news.png\" group-title=\"News;Public\",News One",
            "https://cdn.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"MovieOne.us\" tvg-logo=\"http://cdn.example.com/movie.png\" group-title=\"Movies\",Movie One, The",
            "https://cdn.example.com/live/movie.mpd",
        )

        assertEquals(2, entries.size)
        val news = entries[0]
        assertTrue(news.channel.id.startsWith("iptvorg_"))
        assertEquals("News One", news.channel.name)
        assertEquals("News", news.channel.category)
        assertEquals("https://cdn.example.com/news.png", news.channel.logoUrl)
        assertNull(news.channel.guideId)
        assertEquals(PlaybackProtocol.HLS, news.protocol)
        assertEquals("https://cdn.example.com/live/news.m3u8", news.manifestUrl.toString())

        val movie = entries[1]
        assertEquals("Movie One, The", movie.channel.name)
        assertEquals("Movies", movie.channel.category)
        assertNull(movie.channel.logoUrl)
        assertEquals(PlaybackProtocol.DASH, movie.protocol)
    }

    @Test
    fun `real durations do not hide group logo or stable identity attributes`() {
        val entries = parse(
            "#EXTM3U",
            "#EXTINF:0 tvg-id=\"Zero.uk\" tvg-logo=\"https://cdn.example.com/zero.png\" group-title=\"News;English\",Zero HD",
            "https://cdn.example.com/live/zero.m3u8",
            "#EXTINF:12.5 tvg-id=\"Decimal.uk\" group-title=\"Movies\",Decimal",
            "https://cdn.example.com/live/decimal.m3u8",
            "#EXTINF:-1 tvg-id=\"Fallback.uk\" tvg-name=\"Fallback TV\" group-title=\"Kids\",",
            "https://cdn.example.com/live/fallback.m3u8",
        )

        assertEquals(3, entries.size)
        val zero = entries[0]
        assertEquals("Zero HD", zero.channel.name)
        assertEquals("News", zero.channel.category)
        assertEquals("https://cdn.example.com/zero.png", zero.channel.logoUrl)
        assertTrue(zero.channel.id.startsWith("iptvorg_"))
        assertEquals("Movies", entries[1].channel.category)
        assertEquals("Fallback TV", entries[2].channel.name)
        assertEquals("Kids", entries[2].channel.category)
    }

    @Test
    fun `channel identity is stable across refreshes`() {
        val first = parse(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"NewsOne.uk\" group-title=\"News\",News One",
            "https://cdn.example.com/live/news.m3u8",
        )
        val second = parse(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"NewsOne.uk\" group-title=\"News\",News One",
            "https://cdn.example.com/live/news.m3u8",
        )

        assertEquals(first.single().channel.id, second.single().channel.id)
    }

    @Test
    fun `alternate URLs collapse to the first supported entry for one logical channel`() {
        val entries = parse(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"NewsOne.uk\" group-title=\"News\",News One",
            "https://cdn.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"NewsOne.uk\" group-title=\"News\",News One Backup",
            "https://backup.example.com/live/news.m3u8",
        )

        assertEquals(1, entries.size)
        assertEquals("News One", entries.single().channel.name)
        assertEquals(
            "https://cdn.example.com/live/news.m3u8",
            entries.single().manifestUrl.toString(),
        )
    }

    @Test
    fun `unrelated same-name channels with different ids are both retained`() {
        val entries = parse(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"NewsOne.us\" group-title=\"News\",News One",
            "https://us.example.com/live/news.m3u8",
            "#EXTINF:-1 tvg-id=\"NewsOne.uk\" group-title=\"News\",News One",
            "https://uk.example.com/live/news.m3u8",
        )

        assertEquals(2, entries.size)
        assertEquals(2, entries.map { it.channel.id }.toSet().size)
    }

    @Test
    fun `same-name channels without ids stay separate when their groups differ`() {
        val entries = parse(
            "#EXTM3U",
            "#EXTINF:-1 group-title=\"News\",News One",
            "https://news.example.com/live/one.m3u8",
            "#EXTINF:-1 group-title=\"Entertainment\",News One",
            "https://entertainment.example.com/live/one.m3u8",
        )

        assertEquals(2, entries.size)
        assertEquals(setOf("News", "Entertainment"), entries.map { it.channel.category }.toSet())
    }

    @Test
    fun `unsafe or unsupported URLs are skipped`() {
        val rejected = listOf(
            "http://cdn.example.com/live.m3u8",
            "rtmp://cdn.example.com/live.m3u8",
            "https://user:password@cdn.example.com/live.m3u8",
            "https://localhost/live.m3u8",
            "https://metadata/live.m3u8",
            "https://127.0.0.1/live.m3u8",
            "https://127.0x0.0.1/live.m3u8",
            "https://169.254.0xa9.0xfe/live.m3u8",
            "https://10.0.0.1/live.m3u8",
            "https://169.254.169.254/live.m3u8",
            "https://192.168.1.10/live.m3u8",
            "https://192.0.2.10/live.m3u8",
            "https://[::1]/live.m3u8",
            "https://[2001:db8::1]/live.m3u8",
            "https://[2001:0:4136:e378:8000:63bf:3fff:fdd2]/live.m3u8",
            "https://[2002:7f00:1::1]/live.m3u8",
            "https://cdn.example.com/live",
            "not a url",
        )

        rejected.forEach { url ->
            val entries = entry("tvg-id=\"Unsafe.uk\"", "Unsafe", url)
            assertTrue("expected $url to be rejected", entries.isEmpty())
        }
    }

    @Test
    fun `documentation-adjacent public addresses are still accepted`() {
        val accepted = listOf(
            "https://192.0.1.10/live.m3u8",
            "https://[2001:db80::1]/live.m3u8",
            "https://[2a00:1450:4009:81f::200e]/live.m3u8",
        )

        accepted.forEach { url ->
            val entries = entry("tvg-id=\"Public.uk\"", "Public", url)
            assertEquals("expected $url to be accepted", 1, entries.size)
        }
    }

    @Test
    fun `a public HTTPS manifest with a query string is accepted unchanged`() {
        val entries = entry(
            "tvg-id=\"Public.uk\"",
            "Public",
            "https://cdn.example.com/live/public.m3u8?token=public-feed-value",
        )

        assertEquals(
            "https://cdn.example.com/live/public.m3u8?token=public-feed-value",
            entries.single().manifestUrl.toString(),
        )
    }

    @Test
    fun `malformed extended lines are skipped without dropping the next valid entry`() {
        val entries = parse(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"Broken.uk\"",
            "https://broken.example.com/live/broken.m3u8",
            "#EXTINF:-1 tvg-id=\"Good.uk\" group-title=\"News\",Good",
            "https://good.example.com/live/good.m3u8",
        )

        assertEquals(1, entries.size)
        assertEquals("Good", entries.single().channel.name)
    }

    @Test
    fun `an EXTGRP line supplies the category when group-title is absent`() {
        val entries = parse(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"Kids.uk\",Kids One",
            "#EXTGRP:Kids",
            "#EXTVLCOPT:http-user-agent=player",
            "https://cdn.example.com/live/kids.m3u8",
        )

        assertEquals("Kids", entries.single().channel.category)
    }

    @Test
    fun `a document without the M3U header is rejected`() {
        try {
            parse(
                "#EXTINF:-1 tvg-id=\"News.uk\",News",
                "https://cdn.example.com/live/news.m3u8",
            )
            org.junit.Assert.fail("expected a malformed feed to be rejected")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `the line and channel ceilings reject oversized feeds`() {
        val lines = arrayOf(
            "#EXTM3U",
            "#EXTINF:-1 tvg-id=\"One.uk\",One",
            "https://cdn.example.com/live/one.m3u8",
            "#EXTINF:-1 tvg-id=\"Two.uk\",Two",
            "https://cdn.example.com/live/two.m3u8",
        )
        assertEquals(2, IptvOrgM3u.parse(lines.asSequence(), IptvOrgLimits(maxChannels = 2)).size)

        try {
            IptvOrgM3u.parse(lines.asSequence(), IptvOrgLimits(maxChannels = 1))
            org.junit.Assert.fail("expected the channel ceiling to reject the feed")
        } catch (_: IllegalArgumentException) {
        }

        try {
            IptvOrgM3u.parse(lines.asSequence(), IptvOrgLimits(maxLines = 1))
            org.junit.Assert.fail("expected the line ceiling to reject the feed")
        } catch (_: IllegalArgumentException) {
        }
    }

    @Test
    fun `a catalog entry never renders its manifest URL`() {
        val rendered = entry(
            "tvg-id=\"News.uk\"",
            "News",
            "https://private-looking.example.com/live/news.m3u8?token=secret",
        ).single().toString()

        assertFalse(rendered.contains("private-looking.example.com"))
        assertFalse(rendered.contains("secret"))
    }
}
