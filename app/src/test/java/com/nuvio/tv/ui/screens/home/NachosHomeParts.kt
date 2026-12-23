package com.nuvio.tv.ui.screens.home

import com.nuvio.tv.nachos.NachosKidsEntryPoint
import dagger.hilt.android.EntryPointAccessors
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.flow.MutableStateFlow

/** Home reaches Nachos's own parts through the application, which these tests don't have: quiet ones instead. */
internal object NachosHomeParts {
    fun install() {
        val parts = mockk<NachosKidsEntryPoint>(relaxed = true) {
            every { nachosKids().active } returns MutableStateFlow(false)
            every { nachosHomeCatalog().addon } returns MutableStateFlow(null)
            every { serverMatcher().libraryChanges } returns MutableStateFlow(0)
        }
        mockkStatic(EntryPointAccessors::class)
        every { EntryPointAccessors.fromApplication(any(), NachosKidsEntryPoint::class.java) } returns parts
    }

    fun remove() = unmockkStatic(EntryPointAccessors::class)
}
