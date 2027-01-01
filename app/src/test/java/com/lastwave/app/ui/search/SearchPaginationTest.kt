package com.lastwave.app.ui.search

import androidx.lifecycle.SavedStateHandle
import com.google.common.truth.Truth.assertThat
import com.lastwave.app.data.search.SearchHistoryRepository
import com.lastwave.app.data.search.SearchRepository
import com.lastwave.app.data.search.SearchResultItem
import com.lastwave.app.data.search.SearchResultPage
import com.lastwave.app.data.search.SearchTab
import com.lastwave.app.playback.MusicPlayer
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class SearchPaginationTest {

    private val testDispatcher = StandardTestDispatcher()
    private lateinit var repository: SearchRepository
    private lateinit var historyRepository: SearchHistoryRepository
    private lateinit var musicPlayer: MusicPlayer

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        repository = mockk(relaxed = true)
        historyRepository = mockk(relaxed = true)
        musicPlayer = mockk(relaxed = true)
        every { historyRepository.history } returns MutableStateFlow(emptyList())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun `executeSearch populates continuationToken and loadMore appends deduplicated results`() = runTest(testDispatcher) {
        val page1 = SearchResultPage(
            items = listOf(
                SearchResultItem(name = "Song 1", artist = "Artist 1", videoId = "vid1", entityId = "vid1"),
                SearchResultItem(name = "Song 2", artist = "Artist 2", videoId = "vid2", entityId = "vid2"),
            ),
            continuationToken = "token_page_2",
        )
        val page2 = SearchResultPage(
            items = listOf(
                // Duplicate of Song 2 should be filtered out when appending
                SearchResultItem(name = "Song 2", artist = "Artist 2", videoId = "vid2", entityId = "vid2"),
                SearchResultItem(name = "Song 3", artist = "Artist 3", videoId = "vid3", entityId = "vid3"),
            ),
            continuationToken = null,
        )
        coEvery { repository.searchPage(SearchTab.TRACKS, "phonk", null) } returns page1
        coEvery { repository.searchPage(SearchTab.TRACKS, "phonk", "token_page_2") } returns page2

        val vm = SearchViewModel(SavedStateHandle(), repository, historyRepository, musicPlayer)
        vm.executeSearch("phonk")
        advanceUntilIdle()

        assertThat(vm.uiState.value.results.map { it.videoId }).containsExactly("vid1", "vid2").inOrder()
        assertThat(vm.uiState.value.continuationToken).isEqualTo("token_page_2")
        assertThat(vm.uiState.value.isLoadingMore).isFalse()

        vm.loadMore()
        advanceUntilIdle()

        assertThat(vm.uiState.value.results.map { it.videoId }).containsExactly("vid1", "vid2", "vid3").inOrder()
        assertThat(vm.uiState.value.continuationToken).isNull()
        assertThat(vm.uiState.value.isLoadingMore).isFalse()
        coVerify(exactly = 1) { repository.searchPage(SearchTab.TRACKS, "phonk", "token_page_2") }
    }

    @Test
    fun `clearQuery resets continuationToken and isLoadingMore`() = runTest(testDispatcher) {
        coEvery { repository.searchPage(SearchTab.TRACKS, "beats", null) } returns SearchResultPage(
            items = listOf(SearchResultItem(name = "Beat 1", videoId = "b1", entityId = "b1")),
            continuationToken = "next_token",
        )

        val vm = SearchViewModel(SavedStateHandle(), repository, historyRepository, musicPlayer)
        vm.executeSearch("beats")
        advanceUntilIdle()
        assertThat(vm.uiState.value.continuationToken).isEqualTo("next_token")

        vm.clearQuery()
        assertThat(vm.uiState.value.continuationToken).isNull()
        assertThat(vm.uiState.value.isLoadingMore).isFalse()
        assertThat(vm.uiState.value.results).isEmpty()
    }
}
