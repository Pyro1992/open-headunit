package com.andrerinas.openheadunit.fork

import android.app.Application
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [28])
class ForkUpdaterTest {

    private fun rel(tag: String, apk: String? = "openheadunit-$tag.apk", state: String = "uploaded",
                    draft: Boolean = false, pre: Boolean = false) = """
        {"tag_name":"$tag","draft":$draft,"prerelease":$pre,"body":"notes $tag","assets":[
          ${if (apk == null) "" else """{"name":"$apk","state":"$state","size":123,"browser_download_url":"https://x/$apk"}"""}
        ]}"""

    @Test fun picksHighestBuildNumberNotListOrder() {
        val r = ForkUpdater.newestRelease("[${rel("zxw-9")},${rel("zxw-12")},${rel("zxw-10")}]")!!
        assertEquals(12, r.build)
        assertEquals("https://x/openheadunit-zxw-12.apk", r.apkUrl)
        assertEquals(123L, r.apkSize)
    }

    @Test fun skipsDraftsPrereleasesForeignTagsAndMissingOrUploadingApks() {
        val json = "[" + listOf(
            rel("zxw-20", draft = true), rel("zxw-19", pre = true), rel("v.5.0.0"),
            rel("zxw-18", apk = null), rel("zxw-17", state = "starter"), rel("zxw-3")
        ).joinToString(",") + "]"
        assertEquals(3, ForkUpdater.newestRelease(json)!!.build)
    }

    @Test fun nothingUsable() {
        assertNull(ForkUpdater.newestRelease("[]"))
        assertNull(ForkUpdater.newestRelease("[${rel("v.4.2.0")}]"))
    }
}
