package com.lastwave.app.data

import android.app.Application
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.discover.DiscoverRepository
import com.lastwave.app.data.generate.GenerateRepository
import com.lastwave.app.data.generate.GenresRepository
import com.lastwave.app.data.generate.TasteProfileProvider
import com.lastwave.app.data.local.SessionData
import com.lastwave.app.data.local.SessionPreferences
import com.lastwave.app.data.music.InnerTubeMusicApi
import com.lastwave.app.data.network.LastFmApiService
import com.lastwave.app.data.recommend.RecommendationRepository
import com.lastwave.app.data.repository.AuthRepository
import com.lastwave.app.data.repository.HomeRepository
import com.lastwave.app.data.repository.ViewingProfileState
import com.lastwave.app.data.spotify.SpotifyAuthRepository
import com.lastwave.app.data.spotify.SpotifyPreferences
import com.lastwave.app.data.ytmusic.YtMusicAuthManager
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.ResponseBody
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import retrofit2.Response

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [29], manifest = Config.NONE, application = Application::class)
class CoroutineCancellationSweepTest {

    private fun fakeSessionPrefs(): SessionPreferences {
        val sessionFlow = MutableStateFlow(
            SessionData(
                apiKey = "0123456789abcdef0123456789abcdef",
                apiSecret = "0123456789abcdef0123456789abcdef",
                sessionKey = "sk",
                username = "alice",
                isLoaded = true,
            ),
        )
        return mockk<SessionPreferences>(relaxed = true) {
            every { session } returns sessionFlow
            every { currentSession } returns sessionFlow.value
        }
    }

    @Test
    fun `AuthRepository propagates CancellationException`() = runBlocking {
        assertCancelsAndRethrows { job ->
            val api = cancellingLastFmApi(job)
            val authRepo = AuthRepository(api, fakeSessionPrefs(), CoroutineScope(SupervisorJob()))
            authRepo.completeWebAuth("tok123")
        }
    }

    @Test
    fun `HomeRepository propagates CancellationException`() = runBlocking {
        assertCancelsAndRethrows { job ->
            val api = cancellingLastFmApi(job)
            val homeRepo = HomeRepository(api, fakeSessionPrefs(), mockk(relaxed = true))
            homeRepo.fetchRecentTracks(username = "alice", forceRefresh = true)
        }
        assertCancelsAndRethrows { job ->
            val api = cancellingLastFmApi(job)
            val homeRepo = HomeRepository(api, fakeSessionPrefs(), mockk(relaxed = true))
            homeRepo.fetchTopTracksForPeriod(period = "7day", username = "alice")
        }
    }

    @Test
    fun `GenresRepository propagates CancellationException`() = runBlocking {
        assertCancelsAndRethrows { job ->
            val genRepo = mockk<GenerateRepository> {
                coEvery { call(any()) } coAnswers {
                    job.cancel()
                    throw CancellationException("cancelled")
                }
            }
            val taste = mockk<TasteProfileProvider> { coEvery { get() } returns mockk(relaxed = true) }
            val genresRepo = GenresRepository(
                api = mockk(relaxed = true),
                sessionPreferences = fakeSessionPrefs(),
                generateRepository = genRepo,
                tasteProfileProvider = taste,
                viewingProfileState = ViewingProfileState(),
            )
            genresRepo.fetchGenreStats("7day")
        }
    }

    @Test
    fun `DiscoverRepository propagates CancellationException`() = runBlocking {
        assertCancelsAndRethrows { job ->
            val genRepo = mockk<GenerateRepository>(relaxed = true) {
                coEvery { filterRecommendationExclusions(any()) } answers { firstArg() }
            }
            val taste = mockk<TasteProfileProvider> {
                coEvery { get() } coAnswers {
                    job.cancel()
                    throw CancellationException("cancelled")
                }
            }
            val discoverRepo = DiscoverRepository(
                generateRepository = genRepo,
                tasteProfileProvider = taste,
                innerTube = mockk<InnerTubeMusicApi>(relaxed = true),
                ytAuth = mockk<YtMusicAuthManager>(relaxed = true),
                recommendationRepository = mockk<RecommendationRepository>(relaxed = true),
            )
            discoverRepo.nextBatch(5)
        }
    }

    @Test
    fun `SpotifyAuthRepository propagates CancellationException`() = runBlocking {
        assertCancelsAndRethrows { job ->
            val spotifyPrefs = mockk<SpotifyPreferences>(relaxed = true) {
                coEvery { getClientToken() } returns null
                coEvery { getClientTokenExpires() } returns 0L
                coEvery { getOrCreateDeviceId() } coAnswers {
                    job.cancel()
                    throw CancellationException("cancelled")
                }
            }
            val spotifyRepo = SpotifyAuthRepository(OkHttpClient(), spotifyPrefs)
            spotifyRepo.getClientToken()
        }
    }

    private fun cancellingLastFmApi(job: Job): LastFmApiService = object : LastFmApiService {
        override suspend fun get(params: Map<String, String>): Response<ResponseBody> {
            job.cancel()
            throw CancellationException("cancelled")
        }

        override suspend fun post(params: Map<String, String>): Response<ResponseBody> {
            job.cancel()
            throw CancellationException("cancelled")
        }
    }

    private suspend fun assertCancelsAndRethrows(invokeWithJob: suspend (Job) -> Any?) {
        var caught = false
        coroutineScope {
            lateinit var job: Job
            job = launch(start = CoroutineStart.LAZY) {
                try {
                    invokeWithJob(job)
                } catch (_: CancellationException) {
                    caught = true
                }
            }
            job.start()
            job.join()
        }
        assertThat(caught).isTrue()
    }
}
