package com.lastwave.app.ui.player.lyricsshare

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.core.content.FileProvider
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.util.FileExportHelper
import io.mockk.every
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf

@RunWith(RobolectricTestRunner::class)
class ShareIntentTest {

    private lateinit var context: Context
    private lateinit var fileExportHelper: FileExportHelper
    private lateinit var sampleBitmap: Bitmap

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        fileExportHelper = FileExportHelper(context)
        sampleBitmap = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888).apply {
            eraseColor(0xFFC9FB00.toInt())
        }
    }

    @After
    fun tearDown() {
        unmockkStatic(FileProvider::class)
    }

    @Test
    fun shareImage_constructsValidSendIntentWithFileProviderStreamAndFlags() = runTest {
        mockkStatic(FileProvider::class)
        val expectedUri = Uri.parse("content://${context.packageName}.provider/shared/lyrics_cards/test.png")
        every { FileProvider.getUriForFile(any(), any(), any()) } returns expectedUri

        val result = fileExportHelper.shareImage(
            activityContext = context,
            bitmap = sampleBitmap,
            title = "Test Song",
        )

        assertThat(result.isSuccess).isTrue()

        val nextIntent = shadowOf(context as android.app.Application).nextStartedActivity
        assertThat(nextIntent).isNotNull()
        assertThat(nextIntent.action).isEqualTo(Intent.ACTION_CHOOSER)

        val targetIntent = nextIntent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
        assertThat(targetIntent).isNotNull()
        assertThat(targetIntent!!.action).isEqualTo(Intent.ACTION_SEND)
        assertThat(targetIntent.type).isEqualTo("image/png")

        val streamUri = targetIntent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        assertThat(streamUri).isEqualTo(expectedUri)
        assertThat(streamUri!!.scheme).isEqualTo("content")
        assertThat(streamUri.authority).isEqualTo("${context.packageName}.provider")

        // Read URI permission flag must be present
        val flags = targetIntent.flags
        assertThat(flags and Intent.FLAG_GRANT_READ_URI_PERMISSION).isNotEqualTo(0)
    }

    private class FakeMediaStoreProvider(
        private val outFile: java.io.File,
    ) : android.content.ContentProvider() {
        var lastUpdatedPending: Int? = null
        override fun onCreate() = true
        override fun query(
            uri: android.net.Uri,
            projection: Array<out String>?,
            selection: String?,
            selectionArgs: Array<out String>?,
            sortOrder: String?,
        ): android.database.Cursor? = null
        override fun getType(uri: android.net.Uri) = "image/png"
        override fun insert(uri: android.net.Uri, values: android.content.ContentValues?): android.net.Uri =
            android.net.Uri.parse("content://${android.provider.MediaStore.AUTHORITY}/external/images/media/1")
        override fun delete(uri: android.net.Uri, selection: String?, selectionArgs: Array<out String>?) = 0
        override fun update(
            uri: android.net.Uri,
            values: android.content.ContentValues?,
            selection: String?,
            selectionArgs: Array<out String>?,
        ): Int {
            lastUpdatedPending = values?.getAsInteger(android.provider.MediaStore.Images.Media.IS_PENDING)
            return 1
        }
        override fun openAssetFile(uri: android.net.Uri, mode: String): android.content.res.AssetFileDescriptor =
            android.content.res.AssetFileDescriptor(
                openFile(uri, mode),
                0L,
                android.content.res.AssetFileDescriptor.UNKNOWN_LENGTH,
            )
        override fun openFile(uri: android.net.Uri, mode: String): android.os.ParcelFileDescriptor =
            android.os.ParcelFileDescriptor.open(
                outFile,
                android.os.ParcelFileDescriptor.MODE_CREATE or
                    android.os.ParcelFileDescriptor.MODE_READ_WRITE or
                    android.os.ParcelFileDescriptor.MODE_TRUNCATE,
            )
    }

    @Test
    @org.robolectric.annotation.Config(sdk = [33], manifest = org.robolectric.annotation.Config.NONE)
    fun saveImageToGallery_insertsIntoMediaStoreAndReturnsContentUri() = runTest {
        val tempFile = java.io.File.createTempFile("gallery_probe_", ".png")
        val provider = FakeMediaStoreProvider(tempFile)
        val info = android.content.pm.ProviderInfo().apply {
            authority = android.provider.MediaStore.AUTHORITY
            exported = true
        }
        provider.attachInfo(context, info)
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
            android.provider.MediaStore.AUTHORITY,
            provider,
        )
        try {
            val result = fileExportHelper.saveImageToGallery(
                bitmap = sampleBitmap,
                title = "Saved Lyrics Card",
            )

            com.google.common.truth.Truth.assertWithMessage(result.exceptionOrNull()?.stackTraceToString() ?: "")
                .that(result.isSuccess)
                .isTrue()
            val uri = result.getOrNull()
            assertThat(uri).isNotNull()
            assertThat(uri!!.scheme).isEqualTo("content")
            assertThat(provider.lastUpdatedPending).isEqualTo(0)
            assertThat(tempFile.length()).isGreaterThan(0L)
        } finally {
            tempFile.delete()
        }
    }
}
