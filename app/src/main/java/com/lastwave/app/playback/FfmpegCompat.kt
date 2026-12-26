package com.lastwave.app.playback

/**
 * Whether the bundled FFmpeg decoder may be loaded on this device.
 *
 * Verified via readelf -l that all 4 ABIs in
 * org.jellyfin.media3:media3-ffmpeg-decoder:1.9.0+1 align ELF LOAD segments
 * to 0x4000 (16 KB), so Android 15+ 16 KB-page kernels can load libffmpegJNI.so
 * safely without compatibility mode or SIGSEGV.
 */
object FfmpegCompat {
    const val isUsable: Boolean = true
}
