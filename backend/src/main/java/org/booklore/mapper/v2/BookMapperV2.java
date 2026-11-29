package org.booklore.mapper.v2;

import org.booklore.mapper.ComicMetadataMapper;
import org.booklore.mapper.ShelfMapper;
import org.booklore.model.dto.AudiobookMetadata;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookFile;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.LibraryPath;
import org.booklore.model.entity.AuthorEntity;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.BookMetadataEntity;
import org.booklore.model.entity.CategoryEntity;
import org.booklore.model.entity.LibraryEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.entity.MoodEntity;
import org.booklore.model.entity.TagEntity;
import org.booklore.model.enums.BookFileType;
import org.mapstruct.AfterMapping;
import org.mapstruct.Mapper;
import org.mapstruct.Mapping;
import org.mapstruct.MappingTarget;
import org.mapstruct.Named;
import org.mapstruct.ReportingPolicy;
import org.mapstruct.BeanMapping;
import org.mapstruct.Context;

import java.util.Comparator;
import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.ArrayList;
import java.util.Collections;

@Mapper(componentModel = "spring", uses = {ShelfMapper.class, ComicMetadataMapper.class}, unmappedTargetPolicy = ReportingPolicy.IGNORE)
public interface BookMapperV2 {

    @Mapping(source = "library.id", target = "libraryId")
    @Mapping(source = "library.name", target = "libraryName")
    @Mapping(source = "libraryPath", target = "libraryPath", qualifiedByName = "mapLibraryPathIdOnly")
    @Mapping(target = "primaryFile", ignore = true)
    @Mapping(target = "alternativeFormats", ignore = true)
    @Mapping(target = "supplementaryFiles", ignore = true)
    @Mapping(target = "metadata", qualifiedByName = "mapMetadata")
    Book toDTO(final BookEntity bookEntity, @Context final boolean isListView);
    default Book toDTO(final BookEntity bookEntity) { return toDTO(bookEntity, false); }

    @Mapping(source = "library.id", target = "libraryId")
    @Mapping(source = "library.name", target = "libraryName")
    @Mapping(target = "libraryPath", ignore = true)
    @Mapping(target = "primaryFile", ignore = true)
    @Mapping(target = "alternativeFormats", ignore = true)
    @Mapping(target = "supplementaryFiles", ignore = true)
    @Mapping(target = "metadata", qualifiedByName = "mapMetadataForListView")
    Book toListViewDTO(final BookEntity bookEntity, @Context final boolean isListView);

    @Named("mapMetadata")
    @Mapping(target = "description", ignore = true)
    @Mapping(target = "authors", source = "authors", qualifiedByName = "mapAuthors")
    @Mapping(target = "categories", source = "categories", qualifiedByName = "mapCategories")
    @Mapping(target = "moods", source = "moods", qualifiedByName = "mapMoods")
    @Mapping(target = "tags", source = "tags", qualifiedByName = "mapTags")
    BookMetadata mapMetadata(final BookMetadataEntity metadataEntity);

    @Named("mapAuthors")
    default List<String> mapAuthors(final List<AuthorEntity> authors) {
        return authors == null ? List.of() :
                authors.stream().map(AuthorEntity::getName).toList();
    }

    @Named("mapCategories")
    default Set<String> mapCategories(final Set<CategoryEntity> categories) {
        return categories == null ? Set.of() :
                categories.stream().map(CategoryEntity::getName).collect(Collectors.toSet());
    }

    @Named("mapMoods")
    default Set<String> mapMoods(final Set<MoodEntity> moods) {
        return moods == null ? Set.of() :
                moods.stream().map(MoodEntity::getName).collect(Collectors.toSet());
    }

    @Named("mapTags")
    default Set<String> mapTags(final Set<TagEntity> tags) {
        return tags == null ? Set.of() :
                tags.stream().map(TagEntity::getName).collect(Collectors.toSet());
    }

    @Named("mapPrimaryFile")
    default BookFile mapPrimaryFile(final Set<BookFileEntity> bookFiles) {
        final BookFileEntity primary = getPrimaryBookFile(bookFiles);
        return toBookFile(primary);
    }

    @Named("mapAlternativeFormats")
    default List<BookFile> mapAlternativeFormats(final Set<BookFileEntity> bookFiles) {
        if (bookFiles == null) return Collections.emptyList();
        final BookFileEntity primary = getPrimaryBookFile(bookFiles);
        return bookFiles.stream()
                .filter(BookFileEntity::isBook)
                .filter(bf -> !bf.equals(primary))
                .map(this::toBookFile)
                .sorted(Comparator.comparingLong(BookFile::getId))
                .toList();
    }

    @Named("mapSupplementaryFiles")
    default List<BookFile> mapSupplementaryFiles(final Set<BookFileEntity> bookFiles) {
        if (bookFiles == null) return Collections.emptyList();
        return bookFiles.stream()
                .filter(bf -> !bf.isBook())
                .map(this::toBookFile)
                .toList();
    }

    default BookFileEntity getPrimaryBookFile(final Set<BookFileEntity> bookFiles) {
        if (bookFiles == null || bookFiles.isEmpty()) return null;

        final List<BookFileEntity> bookFormats = bookFiles.stream()
                .filter(BookFileEntity::isBook)
                .sorted(Comparator.comparingLong(BookFileEntity::getId))
                .toList();

        return selectPrimaryBookFile(bookFormats);
    }

    default BookFileEntity selectPrimaryBookFile(final List<BookFileEntity> bookFormats) {
        if (bookFormats == null || bookFormats.isEmpty()) return null;

        final BookFileEntity firstBook = bookFormats.getFirst();
        final LibraryEntity library = firstBook.getBook() != null ? firstBook.getBook().getLibrary() : null;

        if (library != null && library.getFormatPriority() != null && !library.getFormatPriority().isEmpty()) {
            for (final BookFileType format : library.getFormatPriority()) {
                final var match = bookFormats.stream()
                        .filter(bf -> bf.getBookType() == format)
                        .findFirst();
                if (match.isPresent()) {
                    return match.get();
                }
            }
        }
        return firstBook;
    }

    default BookFile toBookFile(final BookFileEntity entity) {
        if (entity == null) return null;
        return BookFile.builder()
                .id(entity.getId())
                .bookId(entity.getBook().getId())
                .fileName(entity.getFileName())
                .filePath(entity.getFullFilePath().toString())
                .fileSubPath(entity.getFileSubPath())
                .isBook(entity.isBook())
                .bookType(entity.getBookType())
                .archiveType(entity.getArchiveType())
                .fileSizeKb(entity.getFileSizeKb())
                .extension(extractExtension(entity))
                .description(entity.getDescription())
                .addedOn(entity.getAddedOn())
                .build();
    }

    default String extractExtension(final BookFileEntity entity) {
        if (entity == null) return null;
        final String fileName;
        if (entity.isFolderBased()) {
            final var firstFile = entity.getFirstAudioFile();
            fileName = firstFile != null ? firstFile.getFileName().toString() : null;
        } else {
            fileName = entity.getFileName();
        }
        if (fileName == null) return null;
        final int lastDot = fileName.lastIndexOf('.');
        return lastDot > 0 ? fileName.substring(lastDot + 1).toLowerCase() : null;
    }

    @Named("mapLibraryPathIdOnly")
    default LibraryPath mapLibraryPathIdOnly(final LibraryPathEntity entity) {
        if (entity == null) return null;
        return LibraryPath.builder()
                .id(entity.getId())
                .build();
    }

    @Named("mapMetadataForListView")
    @BeanMapping(ignoreByDefault = true)
    @Mapping(target = "bookId", source = "bookId")
    @Mapping(target = "title", source = "title")
    @Mapping(target = "publisher", source = "publisher")
    @Mapping(target = "publishedDate", source = "publishedDate")
    @Mapping(target = "seriesName", source = "seriesName")
    @Mapping(target = "seriesNumber", source = "seriesNumber")
    @Mapping(target = "isbn13", source = "isbn13")
    @Mapping(target = "isbn10", source = "isbn10")
    @Mapping(target = "pageCount", source = "pageCount")
    @Mapping(target = "language", source = "language")
    @Mapping(target = "amazonRating", source = "amazonRating")
    @Mapping(target = "amazonReviewCount", source = "amazonReviewCount")
    @Mapping(target = "goodreadsRating", source = "goodreadsRating")
    @Mapping(target = "goodreadsReviewCount", source = "goodreadsReviewCount")
    @Mapping(target = "hardcoverRating", source = "hardcoverRating")
    @Mapping(target = "hardcoverReviewCount", source = "hardcoverReviewCount")
    @Mapping(target = "ranobedbRating", source = "ranobedbRating")
    @Mapping(target = "ageRating", source = "ageRating")
    @Mapping(target = "contentRating", source = "contentRating")
    @Mapping(target = "coverUpdatedOn", source = "coverUpdatedOn")
    @Mapping(target = "narrator", source = "narrator")
    @Mapping(target = "authors", source = "authors", qualifiedByName = "mapAuthorsNullable")
    @Mapping(target = "categories", source = "categories", qualifiedByName = "mapCategoriesNullable")
    @Mapping(target = "moods", source = "moods", qualifiedByName = "mapMoodsNullable")
    @Mapping(target = "tags", source = "tags", qualifiedByName = "mapTagsNullable")
    @Mapping(target = "comicMetadata", source = "comicMetadata", qualifiedByName = "toListViewComicMetadata")
    BookMetadata mapMetadataForListView(final BookMetadataEntity metadataEntity);

    @Named("mapAuthorsNullable")
    default List<String> mapAuthorsNullable(final List<AuthorEntity> authors) {
        if (authors == null || authors.isEmpty()) return Collections.emptyList();
        return authors.stream().map(AuthorEntity::getName).toList();
    }

    @Named("mapCategoriesNullable")
    default Set<String> mapCategoriesNullable(final Set<CategoryEntity> categories) {
        if (categories == null || categories.isEmpty()) return Collections.emptySet();
        return categories.stream().map(CategoryEntity::getName).collect(Collectors.toSet());
    }

    @Named("mapMoodsNullable")
    default Set<String> mapMoodsNullable(final Set<MoodEntity> moods) {
        if (moods == null || moods.isEmpty()) return Collections.emptySet();
        return moods.stream().map(MoodEntity::getName).collect(Collectors.toSet());
    }

    @Named("mapTagsNullable")
    default Set<String> mapTagsNullable(final Set<TagEntity> tags) {
        if (tags == null || tags.isEmpty()) return Collections.emptySet();
        return tags.stream().map(TagEntity::getName).collect(Collectors.toSet());
    }

    @AfterMapping
    default void mapFilesAndAudiobookSinglePass(final BookEntity bookEntity, @MappingTarget final Book book, @Context final boolean isListView) {
        final Set<BookFileEntity> bookFiles = bookEntity.getBookFiles();
        if (bookFiles == null) {
            if (!isListView) {
                book.setPrimaryFile(null);
                book.setAlternativeFormats(null);
                book.setSupplementaryFiles(null);
                mapFullAudiobookMetadata(bookEntity, book, null);
            }
            return;
        }

        final List<BookFileEntity> bookFormats = new ArrayList<>();
        List<BookFile> supplementary = isListView ? null : new ArrayList<>();
        BookFileEntity firstAudiobook = null;

        for (final BookFileEntity bf : bookFiles) {
            if (bf.isBook()) {
                bookFormats.add(bf);
                if (bf.getBookType() == BookFileType.AUDIOBOOK &&
                        (firstAudiobook == null || bf.getId() < firstAudiobook.getId())) {
                    firstAudiobook = bf;
                }
            } else {
                if (supplementary == null) {supplementary = new ArrayList<>();}
                supplementary.add(toBookFile(bf));
            }
        }

        if (!bookFormats.isEmpty()) {
            bookFormats.sort(Comparator.comparingLong(BookFileEntity::getId));
            final BookFileEntity primary = selectPrimaryBookFile(bookFormats);
            book.setPrimaryFile(toBookFile(primary));

            if (!isListView || bookFormats.size() > 1) {
                final List<BookFile> alternatives = new ArrayList<>(bookFormats.size() - 1);
                for (final BookFileEntity bf : bookFormats) {
                    if (isListView ? bf != primary : !bf.equals(primary)) {
                        alternatives.add(toBookFile(bf));
                    }
                }
                book.setAlternativeFormats(isListView ? alternatives : List.copyOf(alternatives));
            }
        } else if (!isListView) {
            book.setAlternativeFormats(List.of());
        }

        if (!isListView || supplementary != null && !supplementary.isEmpty()) {
            book.setSupplementaryFiles(isListView ? supplementary : List.copyOf(supplementary));
        }

        if (!isListView) {
            mapFullAudiobookMetadata(bookEntity, book, firstAudiobook);
        } else if (book.getMetadata() != null && firstAudiobook != null && firstAudiobook.getDurationSeconds() != null) {
            book.getMetadata().setAudiobookMetadata(
                    AudiobookMetadata.builder()
                            .durationSeconds(firstAudiobook.getDurationSeconds())
                            .bitrate(firstAudiobook.getBitrate())
                            .sampleRate(firstAudiobook.getSampleRate())
                            .channels(firstAudiobook.getChannels())
                            .codec(firstAudiobook.getCodec())
                            .chapterCount(firstAudiobook.getChapterCount())
                            .build()
            );
        }
    }

    default void mapFullAudiobookMetadata(final BookEntity bookEntity, final Book book, final BookFileEntity audiobookFile) {
        if (book.getMetadata() == null) {
            return;
        }

        final BookMetadataEntity metadataEntity = bookEntity.getMetadata();
        final BookMetadata metadata = book.getMetadata();
        if (metadataEntity != null) {
            metadata.setNarrator(metadataEntity.getNarrator());
            metadata.setAbridged(metadataEntity.getAbridged());
            metadata.setNarratorLocked(metadataEntity.getNarratorLocked());
            metadata.setAbridgedLocked(metadataEntity.getAbridgedLocked());
        }

        if (audiobookFile == null || audiobookFile.getDurationSeconds() == null) {
            return;
        }

        final List<AudiobookMetadata.ChapterInfo> chapters = audiobookFile.getChapters() == null
                ? null
                : audiobookFile.getChapters().stream()
                .map(ch -> AudiobookMetadata.ChapterInfo.builder()
                        .index(ch.getIndex())
                        .title(ch.getTitle())
                        .startTimeMs(ch.getStartTimeMs())
                        .endTimeMs(ch.getEndTimeMs())
                        .durationMs(ch.getDurationMs())
                        .build())
                .toList();

        metadata.setAudiobookMetadata(
                AudiobookMetadata.builder()
                        .durationSeconds(audiobookFile.getDurationSeconds())
                        .bitrate(audiobookFile.getBitrate())
                        .sampleRate(audiobookFile.getSampleRate())
                        .channels(audiobookFile.getChannels())
                        .codec(audiobookFile.getCodec())
                        .chapterCount(audiobookFile.getChapterCount())
                        .chapters(chapters)
                        .build()
        );
    }
}