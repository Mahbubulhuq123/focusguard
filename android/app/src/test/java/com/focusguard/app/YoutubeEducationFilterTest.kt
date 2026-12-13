package com.focusguard.app

import com.focusguard.app.core.YoutubeEducationFilter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class YoutubeEducationFilterTest {

    @Test
    fun classifyChannelDistinguishesEducationalAndDistractingChannels() {
        assertTrue(YoutubeEducationFilter.classifyChannel("UC1", "@3blue1brown", "3Blue1Brown", "Animated math lessons").isEducational)
        assertTrue(YoutubeEducationFilter.classifyChannel("UC2", "@10msmain", "10 Minute School", "HSC & SSC classes").isEducational)
        assertTrue(YoutubeEducationFilter.classifyChannel("UC3", "@apnacollege", "Apna College", "Coding tutorials & DSA").isEducational)
        assertTrue(YoutubeEducationFilter.classifyChannel("UC4", "@sheikh", "Sheikh Ahmadullah", "Islamic Tafsir & Quran lectures").isEducational)

        assertFalse(YoutubeEducationFilter.classifyChannel("UC5", "@gaming", "Pro Gamer Esports", "Daily PUBG & Valorant gameplay").isEducational)
        assertFalse(YoutubeEducationFilter.classifyChannel("UC6", "@pranks", "Funny Pranks & Comedy Vlogs", "Roast and reaction videos").isEducational)
        assertFalse(YoutubeEducationFilter.classifyChannel("UC7", "@natok", "BD Bangla Natok Drama", "Full entertainment movies & songs").isEducational)
    }

    @Test
    fun parseScannedChannelsJsonDeduplicatesAndOrdersEducationalFirst() {
        val raw = """
            [
              {"id":"UC_g","handle":"@gamer","name":"Epic Gaming Vlogs","description":"Daily gaming"},
              {"id":"UC_m","handle":"@3blue1brown","name":"3Blue1Brown","description":"Math explained"},
              {"id":"UC_m","handle":"@3blue1brown","name":"3Blue1Brown Duplicate","description":"Math"}
            ]
        """.trimIndent()
        val parsed = YoutubeEducationFilter.parseScannedChannelsJson(raw)
        assertEquals(2, parsed.size)
        assertEquals("3Blue1Brown", parsed[0].name)
        assertTrue(parsed[0].isEducational)
        assertEquals("Epic Gaming Vlogs", parsed[1].name)
        assertFalse(parsed[1].isEducational)
    }

    @Test
    fun parseImportFileHandlesPcBackupJsonAndTakeoutCsv() {
        val backupJson = """
            {
              "format": "focusguard-backup",
              "youtube": {
                "whitelistedChannels": [
                  {"id":"UC1","handle":"@10msmain","name":"10 Minute School"},
                  {"id":"UC2","handle":"@3blue1brown","name":"3Blue1Brown"}
                ]
              }
            }
        """.trimIndent()
        val jsonRes = YoutubeEducationFilter.parseImportFile(backupJson)
        assertEquals(2, jsonRes.channels.size)
        assertTrue(jsonRes.channels.all { it.isEducational })

        val csv = """
            Channel Id,Channel Url,Channel Title
            UC111,http://www.youtube.com/channel/UC111,"Khan Academy, Math & Science"
            UC222,http://www.youtube.com/channel/UC222,Random Comedy Pranks
        """.trimIndent()
        val csvRes = YoutubeEducationFilter.parseImportFile(csv)
        assertEquals(2, csvRes.channels.size)
        assertEquals("Khan Academy, Math & Science", csvRes.channels[0].name)
        assertTrue(csvRes.channels[0].isEducational)
        assertFalse(csvRes.channels[1].isEducational)
    }
}
