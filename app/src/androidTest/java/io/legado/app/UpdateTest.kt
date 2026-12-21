package io.legado.app

import com.google.gson.Gson
import io.legado.app.help.update.GithubRelease
import io.legado.app.help.update.SyncUpdatePolicy
import io.legado.app.utils.fromJsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateTest {

    @Test
    fun parseSyncReleaseJson_matchesExpectedContract() {
        val sampleJson = """
            {
              "tag_name": "sync-3.25.3",
              "name": "3.25-Sync.3",
              "draft": false,
              "prerelease": false,
              "html_url": "https://github.com/lius-2573/legado-sync/releases/tag/sync-3.25.3",
              "body": "Release notes",
              "assets": [
                {
                  "id": 101,
                  "name": "Legado-Sync-3.25.3.apk",
                  "state": "uploaded",
                  "content_type": "application/vnd.android.package-archive",
                  "size": 12345678,
                  "download_count": 0,
                  "created_at": "2026-12-21T00:00:00Z",
                  "url": "https://api.github.com/repos/lius-2573/legado-sync/releases/assets/101",
                  "browser_download_url": "https://github.com/lius-2573/legado-sync/releases/download/sync-3.25.3/Legado-Sync-3.25.3.apk"
                },
                {
                  "id": 102,
                  "name": "Legado-Sync-3.25.3.apk.sha256",
                  "state": "uploaded",
                  "content_type": "text/plain",
                  "size": 90,
                  "download_count": 0,
                  "created_at": "2026-12-21T00:00:00Z",
                  "url": "https://api.github.com/repos/lius-2573/legado-sync/releases/assets/102",
                  "browser_download_url": "https://github.com/lius-2573/legado-sync/releases/download/sync-3.25.3/Legado-Sync-3.25.3.apk.sha256"
                }
              ]
            }
        """.trimIndent()

        val release = Gson().fromJsonObject<GithubRelease>(sampleJson).getOrThrow()
        val result = SyncUpdatePolicy.selectReleaseUpdate(release, currentVersionCode = 20002L)
        assertTrue(result is SyncUpdatePolicy.PolicyResult.Success)
        val parsed = (result as SyncUpdatePolicy.PolicyResult.Success).value
        assertEquals(20003L, parsed.tag.versionCode)
        assertEquals("3.25-Sync.3", parsed.tag.versionName)
    }

}
