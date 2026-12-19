package com.github.damontecres.wholphin.util

import org.jellyfin.sdk.model.api.BaseItemKind
import org.junit.Assert.assertEquals
import org.junit.Test

class SearchRelevanceTest {
    @Test
    fun caseSensitivePatternMatchesTheNameAsWritten() {
        // SERIES has no type bonus, so the regex scores are the expected values
        assertEquals(250, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "/Matrix/"))
        assertEquals(400, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "/Matrixx/"))
    }

    @Test
    fun caseInsensitivePatternStillMatches() {
        assertEquals(250, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "/MATRIX/i"))
    }

    @Test
    fun plainQueryStillIgnoresCase() {
        assertEquals(0, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "the matrix"))
        assertEquals(100, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "The Mat"))
        assertEquals(200, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "matrix"))
        assertEquals(300, SearchRelevance.score("The Matrix", BaseItemKind.SERIES, "atrix"))
    }

    @Test
    fun typeBonusStillAppliesToAPattern() {
        assertEquals(251, SearchRelevance.score("The Matrix", BaseItemKind.MOVIE, "/Matrix/"))
    }

    @Test
    fun missingNameIsRankedLast() {
        assertEquals(Int.MAX_VALUE, SearchRelevance.score(null, BaseItemKind.SERIES, "anything"))
    }
}
