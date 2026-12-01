package io.github.fludakit.data.page;

import jakarta.data.page.PageRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SimpleCursoredPageTest {
    @Test
    void hasNextReturnsTheStoredFlagNotTheFullPageHeuristic() {
        // Cursor paging has no COUNT-based alternative (the count is of the WHOLE result, not of what
        // lies beyond this page), so hasNext() must always return exactly the flag the caller computed
        // from an overfetched extra row, never recompute "content.size() == pageRequest.size()" — that
        // heuristic wrongly reports hasNext() == true whenever the true last page happens to be exactly
        // full, which looks identical to a full page with more rows behind it.
        PageRequest req = PageRequest.ofSize(2);

        SimpleCursoredPage<String> lastPageExactlyFull =
                new SimpleCursoredPage<>(req, List.of("a", "b"), List.of(), false, 0L);
        assertThat(lastPageExactlyFull.content()).hasSize(2);
        assertThat(lastPageExactlyFull.hasNext()).isFalse();

        SimpleCursoredPage<String> middlePageExactlyFull =
                new SimpleCursoredPage<>(req, List.of("a", "b"), List.of(), true, 0L);
        assertThat(middlePageExactlyFull.content()).hasSize(2);
        assertThat(middlePageExactlyFull.hasNext()).isTrue();
    }
}
