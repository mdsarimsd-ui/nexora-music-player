package com.lastwave.app.util

import android.Manifest
import android.app.Application
import android.graphics.Bitmap
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.generate.GeneratedTrack
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class FileExportHelperTest {

    private lateinit var app: Application
    private lateinit var helper: FileExportHelper

    @Before
    fun setUp() {
        app = RuntimeEnvironment.getApplication()
        helper = FileExportHelper(app)
    }

    @After
    fun tearDown() {
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "Nexora")
            .deleteRecursively()
    }

    @Test
    fun `buildGalleryImageValues omits RELATIVE_PATH and IS_PENDING below API 29 and sets them on API 29+`() {
        val preQ = helper.buildGalleryImageValues("card.png", "Pictures/Nexora", sdkInt = 28)
        assertThat(preQ.getAsString(MediaStore.Images.Media.DISPLAY_NAME)).isEqualTo("card.png")
        assertThat(preQ.getAsString(MediaStore.Images.Media.MIME_TYPE)).isEqualTo("image/png")
        assertThat(preQ.containsKey(MediaStore.Images.Media.RELATIVE_PATH)).isFalse()
        assertThat(preQ.containsKey(MediaStore.Images.Media.IS_PENDING)).isFalse()

        val qPlus = helper.buildGalleryImageValues("card.png", "Pictures/Nexora", sdkInt = 29)
        assertThat(qPlus.getAsString(MediaStore.Images.Media.RELATIVE_PATH)).isEqualTo("Pictures/Nexora")
        assertThat(qPlus.getAsInteger(MediaStore.Images.Media.IS_PENDING)).isEqualTo(1)
    }

    @Test
    @Config(sdk = [28])
    fun `saveImageToGallery on API 28 requires storage permission and writes legacy PNG when granted`() = runBlocking {
        val bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)
        val shadowApp = Shadows.shadowOf(app)

        shadowApp.denyPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val denied = helper.saveImageToGallery(bitmap, "Test:Title")
        assertThat(denied.isFailure).isTrue()
        assertThat(denied.exceptionOrNull()).isInstanceOf(SecurityException::class.java)

        shadowApp.grantPermissions(Manifest.permission.WRITE_EXTERNAL_STORAGE)
        val granted = helper.saveImageToGallery(bitmap, "Test:Title")
        assertThat(granted.isSuccess).isTrue()
        val uri = granted.getOrThrow()
        assertThat(uri.scheme).isEqualTo("file")
        val savedFile = File(requireNotNull(uri.path))
        assertThat(savedFile.exists()).isTrue()
        assertThat(savedFile.parentFile?.name).isEqualTo("Nexora")
        assertThat(savedFile.name).startsWith("lyrics_Test_Title_")
    }

    @Test
    fun `sanitizeFilename and PlaylistExportFormat handle special characters and modes`() {
        assertThat(helper.sanitizeFilename("  a/b:c*d?\"e<f>g|h  ")).isEqualTo("a_b_c_d__e_f_g_h")
        assertThat(helper.sanitizeFilename("   ")).isEqualTo("playlist")

        val tracks = listOf(
            GeneratedTrack("Hello, \"World\"", "Artist, 1", null, "https://music.youtube.com/watch?v=1"),
            GeneratedTrack("Line\nBreak", "Artist 2", null, ""),
        )
        val csv = PlaylistExportFormat.toCsv(tracks)
        assertThat(csv).contains("\"Hello, \"\"World\"\"\",\"Artist, 1\"")
        assertThat(csv).contains("\"Line\nBreak\",Artist 2")

        val m3u = PlaylistExportFormat.toM3u("Road Trip", tracks)
        assertThat(m3u).startsWith("#EXTM3U\n#PLAYLIST:Road Trip\n")
        assertThat(m3u).contains("#EXTINF:-1,Artist, 1 - Hello, \"World\"\nhttps://music.youtube.com/watch?v=1\n")

        assertThat(PlaylistExportFormat.templateLabelFor("recommendations")).isEqualTo("MyRecommendation")
        assertThat(PlaylistExportFormat.templateLabelFor("tag")).isEqualTo("ByGenre")
        assertThat(PlaylistExportFormat.templateLabelFor("similar-tracks")).isEqualTo("SimilarTracks")
        assertThat(PlaylistExportFormat.templateLabelFor("mix")).isEqualTo("MyMix")
        assertThat(PlaylistExportFormat.templateLabelFor("unknown")).isEqualTo("AiMix")
    }

    @Test
    fun `readTextFromUri propagates CancellationException instead of returning null when cancelled mid-read`() = runBlocking {
        val uri = Uri.parse("content://test.provider/doc.json")
        val mockContext = io.mockk.mockk<android.content.Context>(relaxed = true)
        lateinit var job: kotlinx.coroutines.Job
        val resolver = io.mockk.mockk<android.content.ContentResolver>(relaxed = true) {
            io.mockk.every { openInputStream(uri) } answers {
                job.cancel()
                throw IllegalStateException("stream aborted on cancel")
            }
        }
        io.mockk.every { mockContext.contentResolver } returns resolver
        val cancellingHelper = FileExportHelper(mockContext)

        var threw = false
        job = launch(Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                cancellingHelper.readTextFromUri(uri)
            } catch (_: CancellationException) {
                threw = true
            }
        }
        job.start()
        job.join()
        assertThat(threw).isTrue()
    }
}
