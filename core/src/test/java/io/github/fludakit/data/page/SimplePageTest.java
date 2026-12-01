package io.github.fludakit.data.page;

import jakarta.data.page.PageRequest;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SimplePageTest {
    @Test
    void reportsTotals() {
        // requestTotal() defaults to true, so hasNext() is COUNT-derived; the stored hasNext flag below
        // is unused on this path and is passed false only because the constructor requires some value.
        PageRequest req = PageRequest.ofSize(2);
        SimplePage<String> p = new SimplePage<>(req, List.of("a", "b"), false, 5L);
        assertThat(p.content()).hasSize(2);
        assertThat(p.numberOfElements()).isEqualTo(2);
        assertThat(p.hasTotals()).isTrue();
        assertThat(p.totalElements()).isEqualTo(5L);
        assertThat(p.totalPages()).isEqualTo(3L);
        assertThat(p.hasNext()).isTrue();
        assertThat(p.hasPrevious()).isFalse();
    }

    @Test
    void hasNextUsesTheStoredFlagWhenTotalsAreNotRequested() {
        // requestTotal(false): hasNext() cannot consult totalElements(), so it must return exactly the
        // flag the caller computed from an overfetched extra row, never "content.size() ==
        // pageRequest.size()" — that heuristic wrongly reports hasNext() == true whenever the true last
        // page happens to be exactly full, which a full page by itself can never distinguish from a
        // merely full one with more rows behind it.
        PageRequest req = PageRequest.ofPage(1, 2, false);
        SimplePage<String> lastPageExactlyFull = new SimplePage<>(req, List.of("a", "b"), false, 0L);
        assertThat(lastPageExactlyFull.hasTotals()).isFalse();
        assertThat(lastPageExactlyFull.hasNext()).isFalse();

        SimplePage<String> fullPageWithMore = new SimplePage<>(req, List.of("a", "b"), true, 0L);
        assertThat(fullPageWithMore.hasNext()).isTrue();
    }
}
