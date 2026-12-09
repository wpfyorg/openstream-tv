package tv.own.owntv.providers.jiotv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JioTvPlanParserTest {
    @Test
    fun grantsOnlyListedIdsFromCurrentActiveWindowsIncludingZero() {
        val body = """
            {
              "PackageInfo": [
                {"isactive":true,"subscriptionstart":100,"subscriptionend":200,
                 "packageDetail":{"channels":[{"id":0},{"id":"42"},{"id":42}] }},
                {"isactive":false,"subscriptionstart":100,"subscriptionend":300,
                 "packageDetail":{"channels":[{"id":"inactive"}]}},
                {"isactive":true,"subscriptionstart":201,"subscriptionend":300,
                 "packageDetail":{"channels":[{"id":"future"}]}},
                {"isactive":true,"subscriptionstart":1,"subscriptionend":100,
                 "packageDetail":{"channels":[{"id":"expired"}]}}
              ]
            }
        """.trimIndent()

        assertEquals(setOf("0", "42"), JioTvPlanParser.parse(body, 150_000L)?.channelIds)
    }

    @Test
    fun exactEndSecondIsExpiredAndBasePackageCanBeValidWithNoGrants() {
        val body = """
            {"PackageInfo":[
              {"isactive":true,"subscriptionstart":100,"subscriptionend":200,
               "packageDetail":{"channels":[{"id":"edge"}] }},
              {"isactive":true,"subscriptionstart":100,"subscriptionend":300,
               "packageDetail":{"channels":[]}}
            ]}
        """.trimIndent()

        assertEquals(emptySet<String>(), JioTvPlanParser.parse(body, 200_000L)?.channelIds)
    }

    @Test
    fun availableAndAllKeepOtherSourcesAndUseOnlyAccountEvidence() {
        val view = JioTvBrowseView("fixture", 1L, 7L, JioTvChannelView.AVAILABLE, setOf("42"), setOf("52"))
        assertEquals(true, view.includes(7L, "42"))
        assertEquals(false, view.includes(7L, "51"))
        assertEquals(false, view.includes(7L, "52"))
        assertEquals(true, view.includes(8L, "52"))
        assertEquals(true, view.copy(view = JioTvChannelView.ALL).includes(7L, "52"))
        assertEquals(true, view.copy(positive = emptySet()).includes(7L, "51"))
    }

    @Test
    fun missingOrMalformedPackageListIsUnknownRatherThanEmpty() {
        assertNull(JioTvPlanParser.parse("{}", 150_000L))
        assertNull(JioTvPlanParser.parse("not-json", 150_000L))
    }
}
