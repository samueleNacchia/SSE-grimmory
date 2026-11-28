package org.booklore.mapper.v2;

import org.booklore.mapper.ComicMetadataMapper;
import org.booklore.mapper.ShelfMapper;
import org.booklore.model.dto.Book;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.BookMetadataEntity;
import org.booklore.model.entity.LibraryEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.enums.BookFileType;
import org.junit.jupiter.api.Test;
import org.mapstruct.factory.Mappers;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class BookMapperV2Test {

    private final BookMapperV2 mapper = createMapper();

    private static BookMapperV2 createMapper() {
        BookMapperV2 mapper = Mappers.getMapper(BookMapperV2.class);
        ReflectionTestUtils.setField(mapper, "comicMetadataMapper", Mappers.getMapper(ComicMetadataMapper.class));
        ReflectionTestUtils.setField(mapper, "shelfMapper", Mappers.getMapper(ShelfMapper.class));
        return mapper;
    }

    @Test
    void shouldMapFilepathFieldsCorrectly() {
        LibraryEntity library = new LibraryEntity();
        library.setId(123L);
        library.setName("Test Library");

        LibraryPathEntity libraryPath = new LibraryPathEntity();
        libraryPath.setId(1L);
        libraryPath.setPath("/tmp/test-library");

        BookEntity entity = new BookEntity();
        entity.setId(1L);

        BookFileEntity primaryFile = new BookFileEntity();
        primaryFile.setId(1L);
        primaryFile.setBook(entity);
        primaryFile.setFileName("test-book.epub");
        primaryFile.setFileSubPath("fiction/science-fiction");
        primaryFile.setBookFormat(true);
        primaryFile.setBookType(BookFileType.EPUB);
        primaryFile.setFileSizeKb(1024L);

        BookFileEntity supplementaryFile = new BookFileEntity();
        supplementaryFile.setId(2L);
        supplementaryFile.setBook(entity);
        supplementaryFile.setFileName("test-book-cover.jpg");
        supplementaryFile.setFileSubPath("fiction/science-fiction");
        supplementaryFile.setBookFormat(false);
        supplementaryFile.setBookType(BookFileType.EPUB);
        supplementaryFile.setFileSizeKb(256L);

        entity.setBookFiles(Set.of(primaryFile, supplementaryFile));
        entity.setLibrary(library);
        entity.setLibraryPath(libraryPath);

        Book dto = mapper.toDTO(entity);

        assertThat(dto).isNotNull();
        assertThat(dto.getId()).isEqualTo(1L);
        assertThat(dto.getLibraryId()).isEqualTo(123L);
        assertThat(dto.getLibraryName()).isEqualTo("Test Library");
        assertThat(dto.getLibraryPath()).isNotNull();
        assertThat(dto.getLibraryPath().getId()).isEqualTo(1L);

        assertThat(dto.getPrimaryFile()).isNotNull();
        assertThat(dto.getPrimaryFile().getBookType()).isEqualTo(BookFileType.EPUB);
        assertThat(dto.getPrimaryFile().getFileName()).isEqualTo("test-book.epub");
        assertThat(dto.getPrimaryFile().getFileSubPath()).isEqualTo("fiction/science-fiction");
        assertThat(dto.getPrimaryFile().getFileSizeKb()).isEqualTo(1024L);
        assertThat(dto.getPrimaryFile().getFilePath()).isNotNull();
        assertThat(dto.getAlternativeFormats()).isEmpty();

        assertThat(dto.getSupplementaryFiles()).hasSize(1);
        assertThat(dto.getSupplementaryFiles().get(0).getFileName()).isEqualTo("test-book-cover.jpg");
        assertThat(dto.getSupplementaryFiles().get(0).isBook()).isFalse();
    }

    @Test
    void shouldMapFullBookFilesAndAudiobookMetadataInOnePass() {
        LibraryEntity library = new LibraryEntity();
        library.setFormatPriority(List.of(BookFileType.PDF, BookFileType.EPUB));

        LibraryPathEntity libraryPath = new LibraryPathEntity();
        libraryPath.setPath("/books");

        BookEntity entity = new BookEntity();
        entity.setId(1L);
        entity.setLibrary(library);
        entity.setLibraryPath(libraryPath);

        BookMetadataEntity metadata = new BookMetadataEntity();
        metadata.setBookId(1L);
        metadata.setNarrator("Narrator");
        metadata.setAbridged(true);
        entity.setMetadata(metadata);

        BookFileEntity epub = bookFile(entity, 1L, BookFileType.EPUB, true, "book.epub");
        BookFileEntity pdf = bookFile(entity, 2L, BookFileType.PDF, true, "book.pdf");
        BookFileEntity audiobook = bookFile(entity, 3L, BookFileType.AUDIOBOOK, true, "book.m4b");
        audiobook.setDurationSeconds(3600L);
        BookFileEntity cover = bookFile(entity, 4L, BookFileType.EPUB, false, "cover.jpg");
        entity.setBookFiles(Set.of(epub, pdf, audiobook, cover));

        Book dto = mapper.toDTO(entity);

        assertThat(dto.getPrimaryFile().getId()).isEqualTo(2L);
        assertThat(dto.getAlternativeFormats()).extracting("id").containsExactly(1L, 3L);
        assertThat(dto.getSupplementaryFiles()).extracting("id").containsExactly(4L);
        assertThat(dto.getMetadata().getNarrator()).isEqualTo("Narrator");
        assertThat(dto.getMetadata().getAbridged()).isTrue();
        assertThat(dto.getMetadata().getAudiobookMetadata().getDurationSeconds()).isEqualTo(3600L);
    }

    @Test
    void shouldPreserveListViewFileMappingAndAvoidChapterMapping() {
        BookEntity entity = new BookEntity();
        entity.setId(1L);
        LibraryPathEntity libraryPath = new LibraryPathEntity();
        libraryPath.setPath("/books");
        entity.setLibraryPath(libraryPath);

        BookMetadataEntity metadata = new BookMetadataEntity();
        metadata.setBookId(1L);
        entity.setMetadata(metadata);

        BookFileEntity epub = bookFile(entity, 1L, BookFileType.EPUB, true, "book.epub");
        BookFileEntity audiobook = bookFile(entity, 2L, BookFileType.AUDIOBOOK, true, "book.m4b");
        audiobook.setDurationSeconds(3600L);
        entity.setBookFiles(Set.of(epub, audiobook));

        Book dto = mapper.toListViewDTO(entity, true);

        assertThat(dto.getPrimaryFile().getId()).isEqualTo(1L);
        assertThat(dto.getAlternativeFormats()).hasSize(1);
        assertThat(dto.getAlternativeFormats().getFirst().getId()).isEqualTo(2L);
        assertThat(dto.getMetadata().getAudiobookMetadata().getDurationSeconds()).isEqualTo(3600L);
        assertThat(dto.getMetadata().getAudiobookMetadata().getChapters()).isNull();
    }

    @Test
    void shouldMapNarratorEvenWhenBookHasNoFileCollection() {
        BookEntity entity = new BookEntity();
        entity.setId(1L);

        BookMetadataEntity metadata = new BookMetadataEntity();
        metadata.setBookId(1L);
        metadata.setNarrator("Narrator");
        entity.setMetadata(metadata);
        entity.setBookFiles(null);

        Book dto = mapper.toDTO(entity);

        assertThat(dto.getMetadata().getNarrator()).isEqualTo("Narrator");
        assertThat(dto.getPrimaryFile()).isNull();
        assertThat(dto.getAlternativeFormats()).isNull();
        assertThat(dto.getSupplementaryFiles()).isNull();
    }

    private BookFileEntity bookFile(BookEntity book, long id, BookFileType type, boolean bookFormat, String name) {
        BookFileEntity file = new BookFileEntity();
        file.setId(id);
        file.setBook(book);
        file.setFileName(name);
        file.setFileSubPath("author");
        file.setBookFormat(bookFormat);
        file.setBookType(type);
        file.setFileSizeKb(1024L);
        return file;
    }
}
