package com.example.offlineplayer.ui.edit

import com.example.offlineplayer.testing.FakeMediaRepository
import com.example.offlineplayer.testing.MainDispatcherRule
import com.example.offlineplayer.testing.media
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

@OptIn(ExperimentalCoroutinesApi::class)
class MediaEditViewModelTest {

    @get:Rule
    val mainRule = MainDispatcherRule()

    private val a = media("a")

    @Test
    fun `new record opens the empty form at once`() = runTest {
        val vm = MediaEditViewModel(mediaId = null, repository = FakeMediaRepository())

        assertEquals(MediaEditState.Editing(initial = null), vm.state.value)
    }

    @Test
    fun `existing record is loaded by id`() = runTest {
        val vm = MediaEditViewModel(mediaId = a.id, repository = FakeMediaRepository(listOf(a)))
        assertEquals(MediaEditState.Loading, vm.state.value)

        advanceUntilIdle()

        assertEquals(MediaEditState.Editing(initial = a), vm.state.value)
    }

    @Test
    fun `missing record leads to NotFound`() = runTest {
        val vm = MediaEditViewModel(mediaId = UUID.randomUUID(), repository = FakeMediaRepository(listOf(a)))

        advanceUntilIdle()

        assertEquals(MediaEditState.NotFound, vm.state.value)
    }

    @Test
    fun `save shows progress, stores the record and reports Saved`() = runTest {
        val repository = FakeMediaRepository()
        val vm = MediaEditViewModel(mediaId = null, repository = repository)

        vm.save(a)
        assertEquals(MediaEditState.Editing(initial = null, isSaving = true), vm.state.value)

        assertEquals(MediaEditEvent.Saved, vm.events.first())
        assertEquals(listOf(a), repository.items.value)
    }

    @Test
    fun `double tap on save stores the record once`() = runTest {
        val repository = FakeMediaRepository()
        val vm = MediaEditViewModel(mediaId = null, repository = repository)

        vm.save(a)
        vm.save(a)
        advanceUntilIdle()

        assertEquals(1, repository.saveCalls)
    }

    @Test
    fun `failed save keeps the form open and reports the error`() = runTest {
        val repository = FakeMediaRepository().apply { failSave = true }
        val vm = MediaEditViewModel(mediaId = null, repository = repository)

        vm.save(a)

        assertTrue(vm.events.first() is MediaEditEvent.ShowError)
        assertEquals(MediaEditState.Editing(initial = null, isSaving = false), vm.state.value)
    }
}
