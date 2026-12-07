package com.github.damontecres.wholphin.test

import com.github.damontecres.wholphin.services.latestFelRelease
import com.github.damontecres.wholphin.util.Version
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class TestUpdateChecker {
    private val cube = listOf("armeabi-v7a")

    private fun release(
        tag: String,
        asset: String = "Wholphin-FEL-$tag-armeabi-v7a.apk",
        draft: Boolean = false,
    ) = buildJsonObject {
        put("tag_name", tag)
        put("name", "Wholphin FEL $tag (experimental)")
        put("draft", draft)
        put("prerelease", true)
        put(
            "assets",
            buildJsonArray {
                add(
                    buildJsonObject {
                        put("name", asset)
                        put("browser_download_url", "https://github.com/signde/Wholphin/releases/download/$tag/$asset")
                    },
                )
            },
        )
    }

    @Test
    fun selectsHighestCompatiblePublishedFelRevision() {
        val releases =
            JsonArray(
                listOf(
                    release("v1.1.2-S928X.1"),
                    release("v1.1.2-fel.11", draft = true),
                    release("v1.1.2-fel.12", "Wholphin.apk"),
                    release("v1.1.2-fel.9"),
                    release("v1.1.2-fel.10"),
                    release("v1.1.2-fel"),
                ),
            )
        val latest = requireNotNull(latestFelRelease(releases, cube))
        assertEquals("v1.1.2-fel.10", latest.version.toString())
        assertTrue(latest.downloadUrl!!.endsWith("/Wholphin-FEL-v1.1.2-fel.10-armeabi-v7a.apk"))
        val installed = requireNotNull(Version.tryFromString("1.1.2-fel.10-0-g1234567", includeFelRevision = true))
        assertFalse(latest.version.isGreaterThan(installed))
        val prior = requireNotNull(Version.tryFromString("1.1.2-fel.9-5-g1234567", includeFelRevision = true))
        assertTrue(latest.version.isGreaterThan(prior))
    }

    @Test
    fun matchesSingleTagAndSupportedAbi() {
        val original = release("v1.1.2-fel")
        assertEquals("v1.1.2-fel", latestFelRelease(original, cube)?.version?.toString())
        assertNull(latestFelRelease(original, listOf("x86")))
        assertNull(latestFelRelease(release("v1.1.2"), cube))
    }
}
