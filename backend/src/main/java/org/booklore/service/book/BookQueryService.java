package org.booklore.service.book;

import lombok.RequiredArgsConstructor;
import org.booklore.app.specification.AppBookSpecification;
import org.booklore.mapper.v2.BookMapperV2;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.entity.BookMetadataEntity;
import org.booklore.model.dto.BookRecommendationLite;
import org.booklore.model.dto.ComicMetadata;
import org.booklore.model.entity.BookEntity;
import org.booklore.repository.BookRepository;
import org.booklore.repository.UserContentRestrictionRepository;
import org.booklore.security.policy.ContentRestrictionSpecification;
import org.booklore.service.restriction.ContentRestrictionService;
import org.booklore.util.BookUtils;
import org.booklore.config.CacheConfig;
import org.hibernate.Hibernate;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.domain.Specification;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.cache.annotation.Cacheable;

import java.util.*;
import java.util.stream.Collectors;
import java.time.Instant;

@RequiredArgsConstructor
@Service
@Transactional(readOnly = true)
public class BookQueryService {

    private final BookRepository bookRepository;
    private final BookMapperV2 bookMapperV2;
    private final ContentRestrictionService contentRestrictionService;
    private final UserContentRestrictionRepository restrictionRepository;

    @Cacheable(
            cacheNames = CacheConfig.BOOKS_LIST_VIEW_CACHE,
            key = "'ALL_' + #includeDescription + '_' + #stripForListView"
    )
    public List<Book> getAllBooks(final boolean includeDescription, final boolean stripForListView) {
        final List<BookEntity> books;
        if (stripForListView) {
            books = bookRepository.findAllForListViewBase();
            if (!books.isEmpty()) {
                final List<Long> ids = books.stream().map(BookEntity::getId).toList();
                bookRepository.fetchMetadataCollectionsByBookIds(ids);
            }
        } else {
            books = bookRepository.findAllWithMetadata();
        }
        return mapBooksToDto(books, includeDescription, null, stripForListView);
    }

    @Cacheable(
            cacheNames = CacheConfig.BOOKS_LIST_VIEW_CACHE,
            key = "'LIBS_' + #libraryIds.hashCode() + '_' + #userId + '_' + #includeDescription + '_' + #StripForListView"
    )
    public List<Book> getAllBooksByLibraryIds(final Set<Long> libraryIds, final boolean includeDescription, final boolean StripForListView, final Long userId) {
        List<BookEntity> books;
        if (StripForListView) {
            books = bookRepository.findAllForListViewBaseByLibraryIds(libraryIds);
            if (!books.isEmpty()) {
                final List<Long> ids = books.stream().map(BookEntity::getId).toList();
                bookRepository.fetchMetadataCollectionsByBookIds(ids);
            }
        } else {
            books = bookRepository.findAllWithMetadataByLibraryIds(libraryIds);
        }
        books = contentRestrictionService.applyRestrictions(books, userId);
        return mapBooksToDto(books, includeDescription, userId, StripForListView);
    }

    public Page<Book> getAllBooksPaged(final Pageable pageable) {
        final Page<BookEntity> page = bookRepository.findAllWithMetadataPage(pageable);
        return page.map(book -> mapBookToDto(book, false, null, true));
    }

    public Page<Book> getAllBooksByLibraryIdsPaged(final Collection<Long> libraryIds, final Long userId, final Pageable pageable) {
        return findBooksPaged(visibleBooks(libraryIds, userId), pageable, userId);
    }

    private static Specification<BookEntity> distinct(final Specification<BookEntity> filter) {
        return (root, query, cb) -> {
            // We need to query distinct because otherwise the `JOIN` + `LIMIT` cause the page sizes to be wrong.
            //
            // I've tried a few ways to just get only what we need - distinct IDs from the repository.
            // With Projections, we ran into issues with the order by not getting applied.  I'm sure
            // there's a better way but right now this works well enough, even though it over-fetches.

            query.distinct(true);
            return filter.toPredicate(root, query, cb);
        };
    }

    public Page<Book> findBooksPaged(final Specification<BookEntity> spec, final Pageable pageable, final Long userId) {
        final Page<BookEntity> page = bookRepository.findAll(distinct(spec), pageable);
        final Map<Long, BookEntity> booksById = bookRepository
                .findAllWithMetadataByIds(page.getContent().stream().map(BookEntity::getId).collect(Collectors.toSet()))
                .stream()
                .collect(Collectors.toMap(BookEntity::getId, book -> book));
        final List<Book> dtos = page.getContent().stream()
                .map(book -> booksById.get(book.getId()))
                .filter(Objects::nonNull)
                .map(book -> mapBookToDto(book, false, userId, true))
                .toList();
        return new PageImpl<>(dtos, pageable, page.getTotalElements());
    }

    private Specification<BookEntity> visibleBooks(final Collection<Long> libraryIds, final Long userId) {
        final Specification<BookEntity> inLibraries = (root, query, cb) ->
        {
            if (libraryIds == null || libraryIds.isEmpty()) return cb.disjunction();
            return root.get("library").get("id").in(libraryIds);
        };
        return AppBookSpecification.notDeleted()
                .and(inLibraries)
                .and(ContentRestrictionSpecification.from(restrictionRepository.findByUserId(userId)));
    }

    public List<BookEntity> getAllFullBookEntitiesBatch(final Pageable pageable) {
        final List<BookEntity> books = bookRepository.findAllFullBooksBatch(pageable);
        for (final BookEntity book : books) {
            if (book.getMetadata() != null) {
                Hibernate.initialize(book.getMetadata().getAuthors());
                Hibernate.initialize(book.getMetadata().getCategories());
            }
        }
        return books;
    }

    public long countAllNonDeleted() {
        return bookRepository.countNonDeleted();
    }

    public List<BookEntity> findAllWithMetadataByIds(final Set<Long> bookIds) {
        return bookRepository.findAllWithMetadataByIds(bookIds);
    }

    public List<Book> mapEntitiesToDto(final List<BookEntity> entities, final boolean includeDescription, final Long userId) {
        return mapBooksToDto(entities, includeDescription, userId, !includeDescription);
    }

    public List<BookEntity> getAllFullBookEntities() {
        return bookRepository.findAllFullBooks();
    }

    public List<BookEntity> getAllFullBookEntitiesWithFiles() {
        return bookRepository.findAllFullBooksWithFiles();
    }

    @Transactional
    public void saveAll(final List<BookEntity> books) {
        bookRepository.saveAll(books);
    }

    @Transactional
    public void compareAndSaveEmbeddings(final Map<Long, String> embeddingJsonByBookId) {
        final List<BookEntity> books = bookRepository.findAllWithMetadataByIds(new HashSet<>(embeddingJsonByBookId.keySet()));
        for (final BookEntity book : books) {
            final String embeddingJson = embeddingJsonByBookId.get(book.getId());
            if (embeddingJson != null && book.getMetadata() != null && !Objects.equals(book.getMetadata().getEmbeddingVector(), embeddingJson)) {
                book.getMetadata().setEmbeddingVector(embeddingJson);
                book.getMetadata().setEmbeddingUpdatedAt(Instant.now());
            }
        }
    }

    @Transactional
    public void saveRecommendationsInBatches(final Map<Long, Set<BookRecommendationLite>> recommendations, final int batchSize) {
        final List<Long> bookIds = new ArrayList<>(recommendations.keySet());
        final int bookIdsSize = bookIds.size();
        for (int i = 0; i < bookIdsSize; i += batchSize) {
            final List<Long> batchIds = bookIds.subList(i, Math.min(i + batchSize, bookIds.size()));
            final List<BookEntity> batch = bookRepository.findAllById(batchIds);
            for (final BookEntity book : batch) {
                final Set<BookRecommendationLite> recs = recommendations.get(book.getId());
                if (recs != null) {
                    book.setSimilarBooksJson(recs);
                }
            }
            bookRepository.saveAll(batch);
        }
    }

    private List<Book> mapBooksToDto(final List<BookEntity> books, final boolean includeDescription, final Long userId, final boolean stripForListView) {
        final int size = books.size();
        final List<Book> result = new ArrayList<>(size);
        for (int i = 0; i < size; i++) {
            result.add(mapBookToDto(books.get(i), includeDescription, userId, stripForListView));
        }
        return result;
    }

    private Book mapBookToDto(final BookEntity bookEntity, final boolean includeDescription, final Long userId, final boolean stripForListView) {
        if (stripForListView) {
            final Book dto = bookMapperV2.toListViewDTO(bookEntity, true);
            final BookMetadataEntity me = bookEntity.getMetadata();
            if (dto.getMetadata() != null && me != null) {
                if (includeDescription) {
                    dto.getMetadata().setDescription(me.getDescription());
                }
                dto.getMetadata().setAllMetadataLocked(computeAllMetadataLockedFromEntity(me));
            }
            return dto;
        }

        final Book dto = bookMapperV2.toDTO(bookEntity, false);

        if (includeDescription && dto.getMetadata() != null && bookEntity.getMetadata() != null) {
            dto.getMetadata().setDescription(bookEntity.getMetadata().getDescription());
        }

        if (dto.getShelves() != null && userId != null) {
            dto.setShelves(BookUtils.filterShelvesByUserId(dto.getShelves(), userId));
        }

        return dto;
    }

    static boolean computeAllMetadataLockedFromEntity(final BookMetadataEntity m) {
        return Boolean.TRUE.equals(m.getTitleLocked())
                && Boolean.TRUE.equals(m.getSubtitleLocked())
                && Boolean.TRUE.equals(m.getPublisherLocked())
                && Boolean.TRUE.equals(m.getPublishedDateLocked())
                && Boolean.TRUE.equals(m.getDescriptionLocked())
                && Boolean.TRUE.equals(m.getSeriesNameLocked())
                && Boolean.TRUE.equals(m.getSeriesNumberLocked())
                && Boolean.TRUE.equals(m.getSeriesTotalLocked())
                && Boolean.TRUE.equals(m.getIsbn13Locked())
                && Boolean.TRUE.equals(m.getIsbn10Locked())
                && Boolean.TRUE.equals(m.getOpenlibraryIdLocked())
                && Boolean.TRUE.equals(m.getAsinLocked())
                && Boolean.TRUE.equals(m.getGoodreadsIdLocked())
                && Boolean.TRUE.equals(m.getComicvineIdLocked())
                && Boolean.TRUE.equals(m.getHardcoverIdLocked())
                && Boolean.TRUE.equals(m.getHardcoverBookIdLocked())
                && Boolean.TRUE.equals(m.getGoogleIdLocked())
                && Boolean.TRUE.equals(m.getPageCountLocked())
                && Boolean.TRUE.equals(m.getLanguageLocked())
                && Boolean.TRUE.equals(m.getAmazonRatingLocked())
                && Boolean.TRUE.equals(m.getAmazonReviewCountLocked())
                && Boolean.TRUE.equals(m.getGoodreadsRatingLocked())
                && Boolean.TRUE.equals(m.getGoodreadsReviewCountLocked())
                && Boolean.TRUE.equals(m.getHardcoverRatingLocked())
                && Boolean.TRUE.equals(m.getHardcoverReviewCountLocked())
                && Boolean.TRUE.equals(m.getLubimyczytacIdLocked())
                && Boolean.TRUE.equals(m.getLubimyczytacRatingLocked())
                && Boolean.TRUE.equals(m.getRanobedbIdLocked())
                && Boolean.TRUE.equals(m.getRanobedbRatingLocked())
                && Boolean.TRUE.equals(m.getAudibleIdLocked())
                && Boolean.TRUE.equals(m.getAudibleRatingLocked())
                && Boolean.TRUE.equals(m.getAudibleReviewCountLocked())
                && Boolean.TRUE.equals(m.getApplebooksIdLocked())
                && Boolean.TRUE.equals(m.getApplebooksRatingLocked())
                && Boolean.TRUE.equals(m.getApplebooksReviewCountLocked())
                && Boolean.TRUE.equals(m.getCoverLocked())
                && Boolean.TRUE.equals(m.getAudiobookCoverLocked())
                && Boolean.TRUE.equals(m.getAuthorsLocked())
                && Boolean.TRUE.equals(m.getCategoriesLocked())
                && Boolean.TRUE.equals(m.getMoodsLocked())
                && Boolean.TRUE.equals(m.getTagsLocked())
                && Boolean.TRUE.equals(m.getReviewsLocked())
                && Boolean.TRUE.equals(m.getNarratorLocked())
                && Boolean.TRUE.equals(m.getAbridgedLocked())
                && Boolean.TRUE.equals(m.getAgeRatingLocked())
                && Boolean.TRUE.equals(m.getContentRatingLocked());
    }

    private static void stripFieldsForListView(final Book dto) {
        dto.setLibraryPath(null);

        final BookMetadata m = dto.getMetadata();
        if (m != null) {
            // Compute allMetadataLocked before stripping lock flags
            m.setAllMetadataLocked(computeAllMetadataLocked(m));

            // Strip lock flags
            m.setTitleLocked(null);
            m.setSubtitleLocked(null);
            m.setPublisherLocked(null);
            m.setPublishedDateLocked(null);
            m.setDescriptionLocked(null);
            m.setSeriesNameLocked(null);
            m.setSeriesNumberLocked(null);
            m.setSeriesTotalLocked(null);
            m.setIsbn13Locked(null);
            m.setIsbn10Locked(null);
            m.setOpenlibraryIdLocked(null);
            m.setAsinLocked(null);
            m.setGoodreadsIdLocked(null);
            m.setComicvineIdLocked(null);
            m.setHardcoverIdLocked(null);
            m.setHardcoverBookIdLocked(null);
            m.setDoubanIdLocked(null);
            m.setGoogleIdLocked(null);
            m.setPageCountLocked(null);
            m.setLanguageLocked(null);
            m.setAmazonRatingLocked(null);
            m.setAmazonReviewCountLocked(null);
            m.setGoodreadsRatingLocked(null);
            m.setGoodreadsReviewCountLocked(null);
            m.setHardcoverRatingLocked(null);
            m.setHardcoverReviewCountLocked(null);
            m.setDoubanRatingLocked(null);
            m.setDoubanReviewCountLocked(null);
            m.setLubimyczytacIdLocked(null);
            m.setLubimyczytacRatingLocked(null);
            m.setRanobedbIdLocked(null);
            m.setRanobedbRatingLocked(null);
            m.setAudibleIdLocked(null);
            m.setAudibleRatingLocked(null);
            m.setAudibleReviewCountLocked(null);
            m.setApplebooksIdLocked(null);
            m.setApplebooksRatingLocked(null);
            m.setApplebooksReviewCountLocked(null);
            m.setExternalUrlLocked(null);
            m.setCoverLocked(null);
            m.setAudiobookCoverLocked(null);
            m.setAuthorsLocked(null);
            m.setCategoriesLocked(null);
            m.setMoodsLocked(null);
            m.setTagsLocked(null);
            m.setReviewsLocked(null);
            m.setNarratorLocked(null);
            m.setAbridgedLocked(null);
            m.setAgeRatingLocked(null);
            m.setContentRatingLocked(null);

            // Strip external IDs
            m.setOpenlibraryId(null);
            m.setAsin(null);
            m.setGoodreadsId(null);
            m.setComicvineId(null);
            m.setHardcoverId(null);
            m.setHardcoverBookId(null);
            m.setGoogleId(null);
            m.setLubimyczytacId(null);
            m.setRanobedbId(null);
            m.setAudibleId(null);
            m.setDoubanId(null);
            m.setApplebooksId(null);

            // Strip unused detail fields
            m.setSubtitle(null);
            m.setSeriesTotal(null);
            m.setAbridged(null);
            m.setExternalUrl(null);
            m.setThumbnailUrl(null);
            m.setProvider(null);
            if (m.getAudiobookMetadata() != null) {
                m.getAudiobookMetadata().setChapters(null);
            }
            m.setBookReviews(null);

            // Strip unused ratings
            m.setDoubanRating(null);
            m.setDoubanReviewCount(null);
            m.setAudibleRating(null);
            m.setAudibleReviewCount(null);
            m.setLubimyczytacRating(null);
            m.setApplebooksRating(null);
            m.setApplebooksReviewCount(null);

            // Strip empty metadata collections
            if (m.getMoods() != null && m.getMoods().isEmpty()) m.setMoods(null);
            if (m.getTags() != null && m.getTags().isEmpty()) m.setTags(null);
            if (m.getAuthors() != null && m.getAuthors().isEmpty()) m.setAuthors(null);
            if (m.getCategories() != null && m.getCategories().isEmpty()) m.setCategories(null);

            // Strip ComicMetadata fields
            final ComicMetadata cm = m.getComicMetadata();
            if (cm != null) {
                // Strip comic lock flags
                cm.setIssueNumberLocked(null);
                cm.setVolumeNameLocked(null);
                cm.setVolumeNumberLocked(null);
                cm.setStoryArcLocked(null);
                cm.setStoryArcNumberLocked(null);
                cm.setAlternateSeriesLocked(null);
                cm.setAlternateIssueLocked(null);
                cm.setImprintLocked(null);
                cm.setFormatLocked(null);
                cm.setBlackAndWhiteLocked(null);
                cm.setMangaLocked(null);
                cm.setReadingDirectionLocked(null);
                cm.setWebLinkLocked(null);
                cm.setNotesLocked(null);
                cm.setCreatorsLocked(null);
                cm.setPencillersLocked(null);
                cm.setInkersLocked(null);
                cm.setColoristsLocked(null);
                cm.setLetterersLocked(null);
                cm.setCoverArtistsLocked(null);
                cm.setEditorsLocked(null);
                cm.setCharactersLocked(null);
                cm.setTeamsLocked(null);
                cm.setLocationsLocked(null);

                // Strip non-filter detail fields
                cm.setIssueNumber(null);
                cm.setVolumeName(null);
                cm.setVolumeNumber(null);
                cm.setStoryArc(null);
                cm.setStoryArcNumber(null);
                cm.setAlternateSeries(null);
                cm.setAlternateIssue(null);
                cm.setImprint(null);
                cm.setFormat(null);
                cm.setBlackAndWhite(null);
                cm.setManga(null);
                cm.setReadingDirection(null);
                cm.setWebLink(null);
                cm.setNotes(null);
            }
        }

        // Strip empty book-level collections
        if (dto.getAlternativeFormats() != null && dto.getAlternativeFormats().isEmpty()) dto.setAlternativeFormats(null);
        if (dto.getSupplementaryFiles() != null && dto.getSupplementaryFiles().isEmpty()) dto.setSupplementaryFiles(null);
    }

    private static boolean computeAllMetadataLocked(final BookMetadata m) {
        final Boolean[] bookLocks = {
                m.getTitleLocked(), m.getSubtitleLocked(), m.getPublisherLocked(),
                m.getPublishedDateLocked(), m.getDescriptionLocked(), m.getSeriesNameLocked(),
                m.getSeriesNumberLocked(), m.getSeriesTotalLocked(), m.getIsbn13Locked(),
                m.getIsbn10Locked(), m.getOpenlibraryIdLocked(), m.getAsinLocked(), m.getGoodreadsIdLocked(),
                m.getComicvineIdLocked(), m.getHardcoverIdLocked(), m.getHardcoverBookIdLocked(),
                m.getDoubanIdLocked(), m.getGoogleIdLocked(), m.getPageCountLocked(),
                m.getLanguageLocked(), m.getAmazonRatingLocked(), m.getAmazonReviewCountLocked(),
                m.getGoodreadsRatingLocked(), m.getGoodreadsReviewCountLocked(),
                m.getHardcoverRatingLocked(), m.getHardcoverReviewCountLocked(),
                m.getDoubanRatingLocked(), m.getDoubanReviewCountLocked(),
                m.getLubimyczytacIdLocked(), m.getLubimyczytacRatingLocked(),
                m.getRanobedbIdLocked(), m.getRanobedbRatingLocked(),
                m.getAudibleIdLocked(), m.getAudibleRatingLocked(), m.getAudibleReviewCountLocked(),
                m.getApplebooksIdLocked(), m.getApplebooksRatingLocked(), m.getApplebooksReviewCountLocked(),
                m.getExternalUrlLocked(), m.getCoverLocked(), m.getAudiobookCoverLocked(),
                m.getAuthorsLocked(), m.getCategoriesLocked(), m.getMoodsLocked(),
                m.getTagsLocked(), m.getReviewsLocked(), m.getNarratorLocked(),
                m.getAbridgedLocked(), m.getAgeRatingLocked(), m.getContentRatingLocked()
        };

        boolean hasAnyLock = false;
        for (final Boolean lock : bookLocks) {
            if (Boolean.TRUE.equals(lock)) {
                hasAnyLock = true;
            } else {
                return false;
            }
        }
        return hasAnyLock;
    }
}