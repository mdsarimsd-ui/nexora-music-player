package com.lastwave.app.data.feed

import com.lastwave.app.data.music.YouTubeMusicTrack

/** A reel audio currently trending on Instagram, with its public reel count. */
data class InstagramTrendingAudio(
    val audio: String,
    val artist: String,
    val reels: String,
)

/** An [InstagramTrendingAudio] resolved to a playable YouTube Music track. */
data class TrendingInstagramEntry(
    val audio: String,
    val artist: String,
    val reels: String,
    val track: YouTubeMusicTrack?,
)

/**
 * Trending Instagram reel audios, compiled from public reels-trend trackers
 * (CreatorDB reels heat rankings, weeks of Nov 18-29 2026: reel counts and
 * rising flags). The feed shows a window of eight that rotates every day, so
 * the section always looks fresh even between tracker updates. Each entry is
 * resolved to a playable track when the home feed loads, so tapping a card
 * starts the song.
 */
object InstagramTrending {
    /** The full tracked pool. The feed picks eight of these per day. */
    val POOL: List<InstagramTrendingAudio> = listOf(
        InstagramTrendingAudio("Housewife", "Tate McRae", "273K reels"),
        InstagramTrendingAudio("I Knew It, I Knew You", "Taylor Swift", "275K reels"),
        InstagramTrendingAudio("Last Christmas", "Wham!", "944K reels"),
        InstagramTrendingAudio("Coming Up Roses", "Harry Styles", "116K reels"),
        InstagramTrendingAudio("Mr. Brightside", "The Killers", "102K reels"),
        InstagramTrendingAudio("Stop the Wedding!", "Ashe", "82K reels"),
        InstagramTrendingAudio("Time", "Pink Floyd", "467K reels"),
        InstagramTrendingAudio("My Moon My Man", "FINNEAS", "Rising"),
        InstagramTrendingAudio("Another Love", "Tom Odell", "6.2M reels"),
        InstagramTrendingAudio("Pasoori", "Ali Sethi, Shae Gill", "5.4M reels"),
        InstagramTrendingAudio("Kahani Suno 2.0", "Kaifi Khalil", "4.8M reels"),
        InstagramTrendingAudio("Apt.", "ROSE, Bruno Mars", "4.2M reels"),
        InstagramTrendingAudio("Die With A Smile", "Lady Gaga, Bruno Mars", "3.6M reels"),
        InstagramTrendingAudio("Jhol", "Maanu, Annural Khushee", "3.3M reels"),
        InstagramTrendingAudio("Iraaday", "Abdul Hannan, Rovalio", "3.1M reels"),
        InstagramTrendingAudio("Until I Found You", "Stephen Sanchez", "2.9M reels"),
        InstagramTrendingAudio("Millionaire", "Yo Yo Honey Singh", "2.8M reels"),
        InstagramTrendingAudio("Tauba Tauba", "Karan Aujla", "2.6M reels"),
        InstagramTrendingAudio("Sahiba", "Aditya Rikhari", "2.4M reels"),
        InstagramTrendingAudio("Ishq", "Faheem Abdullah", "2.2M reels"),
        InstagramTrendingAudio("Finding Her", "Kushagra", "2.1M reels"),
        InstagramTrendingAudio("Sajni", "Arijit Singh", "1.9M reels"),
        InstagramTrendingAudio("Sunroof", "Nicky Youre, dazy", "1.7M reels"),
        InstagramTrendingAudio("Aaj Ki Raat", "Madhubanti Bagchi", "1.4M reels"),
        InstagramTrendingAudio("O Sanam", "Lucky Ali", "1.2M reels"),
        InstagramTrendingAudio("Tu Hai Toh Main Hoon", "Arijit Singh", "1.1M reels"),
        InstagramTrendingAudio("Ilahi", "Arijit Singh", "962K reels"),
        InstagramTrendingAudio("Tera Hone Laga Hoon", "Atif Aslam", "990K reels"),
        InstagramTrendingAudio("Tere Bina", "A.R. Rahman", "805K reels"),
        InstagramTrendingAudio("Saiyaan", "Sachet-Parampara", "412K reels"),
        InstagramTrendingAudio("Kahani", "JalRaj", "236K reels"),
        InstagramTrendingAudio("Khudi", "The Local Train", "158K reels"),
    )

    private const val WINDOW = 8

    /** A deterministic daily window over [POOL]: same day, same list. */
    fun forDate(dayIndex: Long): List<InstagramTrendingAudio> {
        if (POOL.isEmpty()) return emptyList()
        val start = (dayIndex % POOL.size).toInt()
        return List(WINDOW.coerceAtMost(POOL.size)) { index -> POOL[(start + index) % POOL.size] }
    }

    /** Today's trending-eight, stable through the whole day. */
    val CURRENT: List<InstagramTrendingAudio>
        get() = forDate(java.time.LocalDate.now().toEpochDay())
}

/** One home screen song row: a query that fills it with tracks. */
data class SongRowDef(
    val id: String,
    val title: String,
    val subtitle: String,
    val query: String,
)

/**
 * The song-only rows of the rebuilt home screen. Every row is a plain list of
 * songs pulled from YouTube Music search at load time: no playlists, no album
 * cards, no artist cards. Hindi and English both covered, plus mood rows so
 * the home is full of songs to scroll.
 */
object SongRows {
    val DEFS: List<SongRowDef> = listOf(
        SongRowDef("trending", "Trending Songs", "Rising fastest on the charts", "top trending songs"),
        SongRowDef("global", "Global Hits", "What the world is playing", "top hits worldwide"),
        SongRowDef("hindi", "Hindi Hits", "Bollywood and beyond, in Hindi", "hindi top songs"),
        SongRowDef("english", "English Hits", "The English songs everyone plays", "top english songs"),
        SongRowDef("punjabi", "Punjabi Hits", "Loud, straight from Punjab", "punjabi top songs"),
        SongRowDef("party", "Party Hits", "Turn it up", "party songs hits"),
        SongRowDef("romantic", "Romantic Hits", "For the slow evenings", "romantic love songs hindi english"),
        SongRowDef("90s", "90s and 2000s Hits", "The golden throwbacks", "90s 2000s hit songs"),
        SongRowDef("sad", "Sad Songs", "For the feelings", "sad songs hindi english"),
        SongRowDef("new", "New Songs", "Fresh out this week", "new songs this week"),
        SongRowDef("lofi", "Lofi and Chill", "Slow beats for study and sleep", "lofi chill songs"),
        SongRowDef("retro", "Retro Bollywood", "The old Hindi classics", "old hindi songs kishore kumar lata"),
        SongRowDef("workout", "Workout Hits", "High energy for the gym", "workout songs hits"),
    )
}
