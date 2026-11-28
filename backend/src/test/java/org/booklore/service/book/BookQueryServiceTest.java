package org.booklore.service.book;

import org.booklore.mapper.v2.BookMapperV2;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.Shelf;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookMetadataEntity;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BookQueryServiceTest {

    @Test
    void computeAllMetadataLockedFromEntityRequiresEveryLockFlag() {
        BookMetadataEntity metadata = new BookMetadataEntity();
        metadata.applyLockToAllFields(true);
        assertThat(BookQueryService.computeAllMetadataLockedFromEntity(metadata)).isTrue();

        List<Consumer<BookMetadataEntity>> missingLocks = List.of(
                entity -> entity.setTitleLocked(false),
                entity -> entity.setHardcoverBookIdLocked(false)
        );

        for (Consumer<BookMetadataEntity> missingLock : missingLocks) {
            BookMetadataEntity withMissingLock = new BookMetadataEntity();
            withMissingLock.applyLockToAllFields(true);
            missingLock.accept(withMissingLock);
            assertThat(BookQueryService.computeAllMetadataLockedFromEntity(withMissingLock)).isFalse();
        }
    }

    @Test
    void mapEntitiesToDto_keepsPublicShelvesForUser() {
        BookMapperV2 bookMapperV2 = mock(BookMapperV2.class);
        BookQueryService bookQueryService = new BookQueryService(null, bookMapperV2, null, null);
        BookEntity bookEntity = BookEntity.builder().id(1L).build();
        Shelf ownShelf = Shelf.builder().id(1L).userId(1L).publicShelf(false).build();
        Shelf otherPrivateShelf = Shelf.builder().id(2L).userId(2L).publicShelf(false).build();
        Shelf otherPublicShelf = Shelf.builder().id(3L).userId(2L).publicShelf(true).build();
        when(bookMapperV2.toDTO(bookEntity, false)).thenReturn(Book.builder()
                .shelves(Set.of(ownShelf, otherPrivateShelf, otherPublicShelf))
                .build());

        List<Book> result = bookQueryService.mapEntitiesToDto(List.of(bookEntity), true, 1L);

        assertThat(result.getFirst().getShelves())
                .containsExactlyInAnyOrder(ownShelf, otherPublicShelf);
    }
}
