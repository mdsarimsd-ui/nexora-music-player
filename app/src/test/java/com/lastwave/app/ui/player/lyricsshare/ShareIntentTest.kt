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
@org.robolectric.annotation.Config(sdk = [33])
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

    @Test
    fun saveImageToGallery_insertsIntoMediaStoreAndReturnsContentUri() = runTest {
        val mediaFile = java.io.File(context.cacheDir, "mediastore_test.png")
        val authority = android.provider.MediaStore.AUTHORITY
        val insertedUri = Uri.parse("content://$authority/external/images/media/1")
        var updatedIsPending: Int? = null
        val provider = object : android.content.ContentProvider() {
            override fun onCreate() = true
            override fun insert(uri: Uri, values: android.content.ContentValues?): Uri = insertedUri
            override fun openFile(uri: Uri, mode: String): android.os.ParcelFileDescriptor =
                android.os.ParcelFileDescriptor.open(
                    mediaFile,
                    android.os.ParcelFileDescriptor.MODE_CREATE or
                        android.os.ParcelFileDescriptor.MODE_TRUNCATE or
                        android.os.ParcelFileDescriptor.MODE_READ_WRITE,
                )
            override fun update(
                uri: Uri,
                values: android.content.ContentValues?,
                selection: String?,
                selectionArgs: Array<out String>?,
            ): Int {
                updatedIsPending = values?.getAsInteger(android.provider.MediaStore.Images.Media.IS_PENDING)
                return 1
            }
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?) = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?) = 0
            override fun getType(uri: Uri) = "image/png"
        }
        provider.attachInfo(context, android.content.pm.ProviderInfo().apply { this.authority = authority })
        org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(authority, provider)

        val result = fileExportHelper.saveImageToGallery(
            bitmap = sampleBitmap,
            title = "Saved Lyrics Card",
        )

        assertThat(result.isSuccess).isTrue()
        val uri = result.getOrNull()
        assertThat(uri).isEqualTo(insertedUri)
        assertThat(uri!!.scheme).isEqualTo("content")
        assertThat(mediaFile.exists()).isTrue()
        assertThat(mediaFile.length()).isGreaterThan(0L)
        assertThat(updatedIsPending).isEqualTo(0)
    }
}
