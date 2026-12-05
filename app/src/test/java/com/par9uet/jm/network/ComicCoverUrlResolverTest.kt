package com.par9uet.jm.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ComicCoverUrlResolverTest {
    @Test
    fun imageHostCandidatesPrioritizesOriginalAndIncludesConfiguredAndFallbackHosts() {
        val candidates = ComicCoverUrlResolver.imageHostCandidates(
            source = "https://cdn-msp.jmapiproxy1.cc/media/photos/12345/00001.webp?t=1",
            configuredImageHost = "custom-cdn.example.com",
        )

        assertEquals(
            "https://cdn-msp.jmapiproxy1.cc/media/photos/12345/00001.webp?t=1",
            candidates.first(),
        )
        assertTrue(candidates.contains("https://custom-cdn.example.com/media/photos/12345/00001.webp?t=1"))
        assertTrue(candidates.contains("https://cdn-msp.jmapiproxy2.cc/media/photos/12345/00001.webp?t=1"))
        assertEquals(candidates.size, candidates.distinct().size)
    }

    @Test
    fun imageHostCandidatesReturnsEmptyForBlankOrRelativeUrl() {
        assertTrue(ComicCoverUrlResolver.imageHostCandidates("   ", "cdn.example.com").isEmpty())
        assertTrue(ComicCoverUrlResolver.imageHostCandidates("/media/photos/1/00001.webp", "cdn.example.com").isEmpty())
    }
}
