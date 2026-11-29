package org.booklore.service.book;

import jakarta.persistence.EntityManager;
import lombok.AllArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.booklore.config.security.service.AuthenticationService;
import org.booklore.config.BookCacheEvictionListener;
import org.booklore.exception.ApiError;
import org.booklore.mapper.BookMapper;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookLoreUser;
import org.booklore.model.dto.BookViewerSettings;
import org.booklore.model.dto.CbxViewerPreferences;
import org.booklore.model.dto.EbookViewerPreferences;
import org.booklore.model.dto.Library;
import org.booklore.model.dto.NewPdfViewerPreferences;
import org.booklore.model.dto.PdfViewerPreferences;
import org.booklore.model.dto.Shelf;
import org.booklore.model.dto.request.ReadProgressRequest;
import org.booklore.model.dto.response.BookDeletionResponse;
import org.booklore.model.dto.response.BookStatusUpdateResponse;
import org.booklore.model.entity.BookEntity;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.LibraryPathEntity;
import org.booklore.model.entity.UserBookFileProgressEntity;
import org.booklore.model.entity.UserBookProgressEntity;
import org.booklore.model.enums.AuditAction;
import org.booklore.model.enums.BookFileType;
import org.booklore.repository.BookFileRepository;
import org.booklore.repository.BookRepository;
import org.booklore.repository.CbxViewerPreferencesRepository;
import org.booklore.repository.EbookViewerPreferenceRepository;
import org.booklore.repository.NewPdfViewerPreferencesRepository;
import org.booklore.repository.PdfViewerPreferencesRepository;
import org.booklore.repository.UserBookProgressRepository;
import org.booklore.service.FileStreamingService;
import org.booklore.service.audit.AuditService;
import org.booklore.service.metadata.sidecar.SidecarMetadataWriter;
import org.booklore.service.monitoring.MonitoringRegistrationService;
import org.booklore.service.progress.ReadingProgressService;
import org.booklore.util.BookUtils;
import org.booklore.util.FileService;
import org.booklore.util.FileUtils;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.core.io.UrlResource;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

@Slf4j
@AllArgsConstructor
@Service
@Transactional(readOnly = true)
public class BookService {

    private final BookRepository bookRepository;
    private final BookFileRepository bookFileRepository;
    private final EntityManager entityManager;
    private final PdfViewerPreferencesRepository pdfViewerPreferencesRepository;
    private final CbxViewerPreferencesRepository cbxViewerPreferencesRepository;
    private final NewPdfViewerPreferencesRepository newPdfViewerPreferencesRepository;
    private final FileService fileService;
    private final BookMapper bookMapper;
    private final UserBookProgressRepository userBookProgressRepository;
    private final AuthenticationService authenticationService;
    private final BookQueryService bookQueryService;
    private final ReadingProgressService readingProgressService;
    private final BookDownloadService bookDownloadService;
    private final MonitoringRegistrationService monitoringRegistrationService;
    private final BookUpdateService bookUpdateService;
    private final EbookViewerPreferenceRepository ebookViewerPreferencesRepository;
    private final SidecarMetadataWriter sidecarMetadataWriter;
    private final FileStreamingService fileStreamingService;
    private final AuditService auditService;

    public List<Book> getBookDTOs(final boolean includeDescription, final boolean stripForListView) {
        final BookLoreUser user = authenticationService.getAuthenticatedUser();
        final boolean isAdmin = user.getPermissions().isAdmin();

        final List<Book> books = isAdmin
                ? bookQueryService.getAllBooks(includeDescription, stripForListView)
                : bookQueryService.getAllBooksByLibraryIds(
                getUserLibraryIds(user),
                includeDescription,
                stripForListView,
                user.getId()
        );

        final Set<Long> bookIds = collectBookIds(books);

        final Map<Long, UserBookProgressEntity> progressMap =
                readingProgressService.fetchUserProgress(user.getId(), bookIds);
        final Map<Long, UserBookFileProgressEntity> fileProgressMap =
                readingProgressService.fetchUserFileProgress(user.getId(), bookIds);

        return postProcessBookDTOs(
                books,
                user.getId(),
                includeDescription,
                progressMap,
                fileProgressMap,
                readingProgressService
        );
    }

    static Set<Long> collectBookIds(final List<Book> books) {
        final int size = books.size();
        final Set<Long> bookIds = HashSet.newHashSet(size);
        for (int i = 0; i < size; i++) {
            bookIds.add(books.get(i).getId());
        }
        return bookIds;
    }

    static List<Book> postProcessBookDTOs(
            final List<Book> books,
            final Long userId,
            final boolean includeDescription,
            final Map<Long, UserBookProgressEntity> progressMap,
            final Map<Long, UserBookFileProgressEntity> fileProgressMap,
            final ReadingProgressService readingProgressService) {
        final int size = books.size();
        final List<Book> result = new ArrayList<>(size);

        for (int i = 0; i < size; i++) {
            final Book cachedBook = books.get(i);
            final Book book = cachedBook.toBuilder().build();
            final Long id = book.getId();
            readingProgressService.enrichBookWithProgress(
                    book,
                    progressMap.get(id),
                    fileProgressMap.get(id)
            );

            final Set<Shelf> rawShelves = cachedBook.getShelves();
            if (rawShelves == null || rawShelves.isEmpty()) {
                book.setShelves(includeDescription ? Collections.emptySet() : null);
            } else {
                Set<Shelf> filtered = null;
                for (final Shelf shelf : rawShelves) {
                    if (userId.equals(shelf.getUserId())) {
                        if (filtered == null) {
                            filtered = HashSet.newHashSet(rawShelves.size());
                        }
                        filtered.add(shelf);
                    }
                }
                book.setShelves(!includeDescription && filtered == null ? null : filtered);
            }
            result.add(book);
        }

        return result;
    }

    public Page<Book> getBookDTOsPaged(final Pageable pageable) {
        final BookLoreUser user = authenticationService.getAuthenticatedUser();
        final boolean isAdmin = user.getPermissions().isAdmin();

        final Page<Book> bookPage = isAdmin
                ? bookQueryService.getAllBooksPaged(pageable)
                : bookQueryService.getAllBooksByLibraryIdsPaged(
                getUserLibraryIds(user),
                user.getId(),
                pageable
        );

        final Set<Long> bookIds = bookPage.getContent().stream().map(Book::getId).collect(Collectors.toSet());
        final Map<Long, UserBookProgressEntity> progressMap =
                readingProgressService.fetchUserProgress(user.getId(), bookIds);
        final Map<Long, UserBookFileProgressEntity> fileProgressMap =
                readingProgressService.fetchUserFileProgress(user.getId(), bookIds);

        bookPage.getContent().forEach(book -> {
            readingProgressService.enrichBookWithProgress(
                    book,
                    progressMap.get(book.getId()),
                    fileProgressMap.get(book.getId())
            );
            final Set<Shelf> filtered = filterShelvesByUserId(book.getShelves(), user.getId());
            book.setShelves(filtered != null && filtered.isEmpty() ? null : filtered);
        });

        return bookPage;
    }

    private static Set<Long> getUserLibraryIds(final BookLoreUser user) {
        return user.getAssignedLibraries().stream()
                .map(Library::getId)
                .collect(Collectors.toSet());
    }

    public List<Book> getBooksByIds(final Set<Long> bookIds, final boolean withDescription) {
        final BookLoreUser user = authenticationService.getAuthenticatedUser();
        final boolean isAdmin = user.getPermissions().isAdmin();

        List<BookEntity> bookEntities = bookQueryService.findAllWithMetadataByIds(bookIds);

        if (!isAdmin) {
            final Set<Long> userLibraryIds = getUserLibraryIds(user);
            bookEntities = bookEntities.stream()
                    .filter(book -> userLibraryIds.contains(book.getLibrary().getId()))
                    .toList();
        }

        final Set<Long> entityIds = bookEntities.stream().map(BookEntity::getId).collect(Collectors.toSet());

        final Map<Long, UserBookProgressEntity> progressMap =
                readingProgressService.fetchUserProgress(user.getId(), entityIds);
        final Map<Long, UserBookFileProgressEntity> fileProgressMap =
                readingProgressService.fetchUserFileProgress(user.getId(), entityIds);

        return bookEntities.stream().map(bookEntity -> {
            final Book book = bookMapper.toBook(bookEntity);
            if (!withDescription) {book.getMetadata().setDescription(null);}
            readingProgressService.enrichBookWithProgress(
                    book,
                    progressMap.get(bookEntity.getId()),
                    fileProgressMap.get(bookEntity.getId())
            );
            return book;
        }).toList();
    }

    public Book getBook(final long bookId, final boolean withDescription) {
        final BookLoreUser user = authenticationService.getAuthenticatedUser();
        final BookEntity bookEntity = bookRepository.findByIdWithBookFiles(bookId).orElseThrow(() -> ApiError.BOOK_NOT_FOUND.createException(bookId));

        final UserBookProgressEntity userProgress = userBookProgressRepository
                .findByUserIdAndBookId(user.getId(), bookId)
                .orElseGet(UserBookProgressEntity::new);

        final UserBookFileProgressEntity fileProgress = readingProgressService
                .fetchUserFileProgress(user.getId(), Set.of(bookId))
                .get(bookId);

        final Book book = bookMapper.toBook(bookEntity);
        book.setShelves(filterShelvesByUserId(book.getShelves(), user.getId()));
        readingProgressService.enrichBookWithProgress(book, userProgress, fileProgress);

        if (!withDescription) {
            book.getMetadata().setDescription(null);
        }

        return book;
    }

    public BookViewerSettings getBookViewerSetting(final long bookId, final long bookFileId) {
        final BookEntity bookEntity = bookRepository.findByIdWithBookFiles(bookId)
                .orElseThrow(() -> ApiError.BOOK_NOT_FOUND.createException(bookId));
        final BookLoreUser user = authenticationService.getAuthenticatedUser();

        final BookViewerSettings.BookViewerSettingsBuilder settingsBuilder = BookViewerSettings.builder();

        final BookFileEntity bookFile = bookEntity.getBookFiles().stream()
                .filter(bf -> bf.getId().equals(bookFileId))
                .findFirst()
                .orElseThrow(() -> ApiError.FILE_NOT_FOUND.createException("Book file not found: " + bookFileId));

        final BookFileType bookType = bookFile.getBookType();
        switch (bookType) {
            case EPUB, FB2, MOBI, AZW3 ->
                    ebookViewerPreferencesRepository.findByBookIdAndUserId(bookId, user.getId())
                            .ifPresent(epubPref -> settingsBuilder.ebookSettings(EbookViewerPreferences.builder()
                                    .bookId(bookId)
                                    .userId(user.getId())
                                    .fontFamily(epubPref.getFontFamily())
                                    .fontSize(epubPref.getFontSize())
                                    .gap(epubPref.getGap())
                                    .hyphenate(epubPref.getHyphenate())
                                    .isDark(epubPref.getIsDark())
                                    .justify(epubPref.getJustify())
                                    .lineHeight(epubPref.getLineHeight())
                                    .maxBlockSize(epubPref.getMaxBlockSize())
                                    .maxColumnCount(epubPref.getMaxColumnCount())
                                    .maxInlineSize(epubPref.getMaxInlineSize())
                                    .theme(epubPref.getTheme())
                                    .flow(epubPref.getFlow())
                                    .build()));

            case PDF -> {
                pdfViewerPreferencesRepository.findByBookIdAndUserId(bookId, user.getId())
                        .ifPresent(pdfPref -> settingsBuilder.pdfSettings(PdfViewerPreferences.builder()
                                .bookId(bookId)
                                .zoom(pdfPref.getZoom())
                                .spread(pdfPref.getSpread())
                                .isDarkTheme(pdfPref.getIsDarkTheme())
                                .build()));
                newPdfViewerPreferencesRepository.findByBookIdAndUserId(bookId, user.getId())
                        .ifPresent(pdfPref -> settingsBuilder.newPdfSettings(NewPdfViewerPreferences.builder()
                                .bookId(bookId)
                                .pageViewMode(pdfPref.getPageViewMode())
                                .pageSpread(pdfPref.getPageSpread())
                                .fitMode(pdfPref.getFitMode())
                                .scrollMode(pdfPref.getScrollMode())
                                .backgroundColor(pdfPref.getBackgroundColor())
                                .build()));
            }

            case CBX ->
                    cbxViewerPreferencesRepository.findByBookIdAndUserId(bookId, user.getId())
                            .ifPresent(cbxPref -> settingsBuilder.cbxSettings(CbxViewerPreferences.builder()
                                    .bookId(bookId)
                                    .pageViewMode(cbxPref.getPageViewMode())
                                    .pageSpread(cbxPref.getPageSpread())
                                    .fitMode(cbxPref.getFitMode())
                                    .scrollMode(cbxPref.getScrollMode())
                                    .backgroundColor(cbxPref.getBackgroundColor())
                                    .build()));

            case null, default -> throw ApiError.UNSUPPORTED_BOOK_TYPE.createException();
        }

        return settingsBuilder.build();
    }

    @Transactional
    public void updateBookViewerSetting(final long bookId, final BookViewerSettings bookViewerSettings) {
        bookUpdateService.updateBookViewerSetting(bookId, bookViewerSettings);
    }

    @Transactional
    public void updateReadProgress(final ReadProgressRequest request) {
        readingProgressService.updateReadProgress(request);
    }

    @Transactional
    public List<BookStatusUpdateResponse> updateReadStatus(final List<Long> bookIds, final String status) {
        return bookUpdateService.updateReadStatus(bookIds, status);
    }

    @Transactional
    public List<Book> assignShelvesToBooks(final Set<Long> bookIds, final Set<Long> shelfIdsToAssign, final Set<Long> shelfIdsToUnassign) {
        return bookUpdateService.assignShelvesToBooks(bookIds, shelfIdsToAssign, shelfIdsToUnassign);
    }

    public Optional<Resource> getBookThumbnailIfPresent(final long bookId) {
        return resolveImageResource(fileService.getThumbnailFile(bookId), bookId);
    }

    public Resource getBookThumbnail(final long bookId) {
        return getBookThumbnailIfPresent(bookId).orElse(null);
    }

    public Optional<Resource> getBookCoverIfPresent(final long bookId) {
        return resolveImageResource(fileService.getCoverFile(bookId), bookId);
    }

    public Resource getBookCover(final long bookId) {
        return getBookCoverIfPresent(bookId).orElse(null);
    }

    public Resource getBookCover(final String coverHash) {
        final BookEntity bookEntity = bookRepository.findByBookCoverHash(coverHash).orElseThrow(() -> ApiError.BOOK_NOT_FOUND.createException(coverHash));
        return getBookCover(bookEntity.getId());
    }

    public Optional<Resource> getAudiobookThumbnailIfPresent(final long bookId) {
        return resolveImageResource(fileService.getAudiobookThumbnailFile(bookId), bookId);
    }

    public Optional<Resource> getAudiobookCoverIfPresent(final long bookId) {
        return resolveImageResource(fileService.getAudiobookCoverFile(bookId), bookId);
    }

    public Resource getAudiobookCover(final long bookId) {
        return getAudiobookCoverIfPresent(bookId).orElse(null);
    }

    private Optional<Resource> resolveImageResource(final String filePath, final long bookId) {
        final Path path = Paths.get(filePath);
        if (!Files.exists(path)) {
            return Optional.empty();
        }
        try {
            return Optional.of(new UrlResource(path.toUri()));
        } catch (final MalformedURLException e) {
            log.error("Failed to load image for bookId={} from path={}", bookId, filePath, e);
            throw ApiError.INTERNAL_SERVER_ERROR.createException("Failed to load image for bookId=" + bookId);
        }
    }

    public ResponseEntity<StreamingResponseBody> downloadBook(final Long bookId) {
        return bookDownloadService.downloadBook(bookId);
    }

    public ResponseEntity<StreamingResponseBody> downloadAllBookFiles(final Long bookId) {
        return bookDownloadService.downloadAllBookFiles(bookId);
    }

    public ResponseEntity<Resource> getBookContent(final long bookId) {
        return getBookContent(bookId, null);
    }

    public ResponseEntity<Resource> getBookContent(final long bookId, final String bookType) {
        final BookEntity bookEntity = bookRepository.findByIdWithBookFiles(bookId).orElseThrow(() -> ApiError.BOOK_NOT_FOUND.createException(bookId));
        final String filePath;
        if (bookType != null) {
            final BookFileType requestedType = BookFileType.valueOf(bookType.toUpperCase());
            final BookFileEntity bookFile = bookEntity.getBookFiles().stream()
                    .filter(bf -> bf.getBookType() == requestedType)
                    .findFirst()
                    .orElseThrow(() -> ApiError.FILE_NOT_FOUND.createException("No file of type " + bookType + " found for book"));
            filePath = bookFile.getFullFilePath().toString();
        } else {
            filePath = FileUtils.getBookFullPath(bookEntity).toString();
        }
        final File file = new File(filePath);
        if (!file.exists()) {
            throw ApiError.FILE_NOT_FOUND.createException(filePath);
        }
        final Long lastModified = FileUtils.getFileLastModified(Path.of(filePath));
        final ResponseEntity.BodyBuilder builder = ResponseEntity.ok();

        if (lastModified != null) {
            builder.lastModified(lastModified);
        }

        return builder
                .cacheControl(CacheControl.noCache().cachePrivate())
                .contentType(MediaTypeFactory.getMediaType(filePath).orElse(MediaType.APPLICATION_OCTET_STREAM))
                .body(new FileSystemResource(file));
    }

    public void replaceBookContent(final long bookId, final String bookType, final InputStream content) throws IOException {
        final BookEntity bookEntity = bookRepository.findByIdWithBookFiles(bookId)
                .orElseThrow(() -> ApiError.BOOK_NOT_FOUND.createException(bookId));

        final Path filePath;
        if (bookType != null) {
            final BookFileType requestedType = BookFileType.valueOf(bookType.toUpperCase());
            final BookFileEntity bookFile = bookEntity.getBookFiles().stream()
                    .filter(bf -> bf.getBookType() == requestedType)
                    .findFirst()
                    .orElseThrow(() -> ApiError.FILE_NOT_FOUND.createException("No file of type " + bookType + " found for book"));
            filePath = bookFile.getFullFilePath();
        } else {
            filePath = FileUtils.getBookFullPath(bookEntity);
        }

        Files.copy(content, filePath, StandardCopyOption.REPLACE_EXISTING);
    }

    @Transactional
    public ResponseEntity<BookDeletionResponse> deleteBooks(final Set<Long> ids) {
        final BookLoreUser user = authenticationService.getAuthenticatedUser();
        List<BookEntity> books = bookQueryService.findAllWithMetadataByIds(ids);

        if (!user.getPermissions().isAdmin()) {
            final Set<Long> userLibraryIds = getUserLibraryIds(user);
            books = books.stream()
                    .filter(book -> userLibraryIds.contains(book.getLibrary().getId()))
                    .toList();
        }
        final List<Long> failedFileDeletions = new ArrayList<>();
        for (final BookEntity book : books) {
            for (final BookFileEntity bookFile : book.getBookFiles()) {
                final Path fullFilePath = bookFile.getFullFilePath();
                try {
                    if (Files.exists(fullFilePath)) {
                        try {
                            monitoringRegistrationService.unregisterSpecificPath(fullFilePath.getParent());
                        } catch (final Exception ex) {
                            log.warn("Failed to unregister monitoring for path: {}", fullFilePath.getParent(), ex);
                        }

                        if (bookFile.isFolderBased() && Files.isDirectory(fullFilePath)) {
                            deleteDirectoryRecursively(fullFilePath);
                            log.info("Deleted folder-based audiobook: {}", fullFilePath);
                        } else {
                            Files.delete(fullFilePath);
                            log.info("Deleted book file: {}", fullFilePath);
                        }

                        final Set<Path> libraryRoots = book.getLibrary().getLibraryPaths().stream()
                                .map(LibraryPathEntity::getPath)
                                .map(Paths::get)
                                .map(Path::normalize)
                                .collect(Collectors.toSet());

                        deleteEmptyParentDirsUpToLibraryFolders(fullFilePath.getParent(), libraryRoots);

                        try {
                            sidecarMetadataWriter.deleteSidecarFiles(fullFilePath);
                        } catch (final Exception e) {
                            log.warn("Failed to delete sidecar files for: {}", fullFilePath, e);
                        }
                    }
                } catch (final IOException e) {
                    log.warn("Failed to delete book file: {}", fullFilePath, e);
                    failedFileDeletions.add(book.getId());
                } finally {
                    monitoringRegistrationService.registerSpecificPath(fullFilePath.getParent(), book.getLibrary().getId());
                }
            }
        }

        entityManager.flush();
        entityManager.clear();

        bookRepository.deleteAllInBatch(books);
        BookCacheEvictionListener.evictBooksListView();

        auditService.log(AuditAction.BOOK_DELETED, "Deleted " + ids.size() + " book(s)");
        final BookDeletionResponse response = new BookDeletionResponse(ids, failedFileDeletions);
        return failedFileDeletions.isEmpty()
                ? ResponseEntity.ok(response)
                : ResponseEntity.status(HttpStatus.MULTI_STATUS).body(response);
    }

    private static void deleteDirectoryRecursively(final Path path) throws IOException {
        if (!Files.exists(path)) return;

        try (var walk = Files.walk(path)) {
            walk.sorted(Comparator.reverseOrder())
                    .map(Path::toFile)
                    .forEach(File::delete);
        }
    }

    public void deleteEmptyParentDirsUpToLibraryFolders(final Path currentDir, final Set<Path> libraryRoots) {
        Path dir = currentDir;
        final Set<String> ignoredFilenames = Set.of(".DS_Store", "Thumbs.db");
        dir = dir.toAbsolutePath().normalize();

        final Set<Path> normalizedRoots = new HashSet<>();
        for (final Path root : libraryRoots) {
            normalizedRoots.add(root.toAbsolutePath().normalize());
        }

        while (dir != null) {
            boolean isLibraryRoot = false;
            for (final Path root : normalizedRoots) {
                try {
                    if (Files.isSameFile(root, dir)) {
                        isLibraryRoot = true;
                        break;
                    }
                } catch (final IOException _) {
                    log.warn("Failed to compare paths: {} and {}", root, dir);
                }
            }

            if (isLibraryRoot) {
                log.debug("Reached library root: {}. Stopping cleanup.", dir);
                break;
            }

            final File[] files = dir.toFile().listFiles();
            if (files == null) {
                log.warn("Cannot read directory: {}. Stopping cleanup.", dir);
                break;
            }

            boolean hasImportantFiles = false;
            for (final File file : files) {
                if (!ignoredFilenames.contains(file.getName())) {
                    hasImportantFiles = true;
                    break;
                }
            }

            if (!hasImportantFiles) {
                for (final File file : files) {
                    try {
                        Files.delete(file.toPath());
                        log.info("Deleted ignored file: {}", file.getAbsolutePath());
                    } catch (final IOException _) {
                        log.warn("Failed to delete ignored file: {}", file.getAbsolutePath());
                    }
                }
                try {
                    Files.delete(dir);
                    log.info("Deleted empty directory: {}", dir);
                } catch (final IOException e) {
                    log.warn("Failed to delete directory: {}", dir, e);
                    break;
                }
                dir = dir.getParent();
            } else {
                log.debug("Directory {} contains important files. Stopping cleanup.", dir);
                break;
            }
        }
    }

    public Set<Shelf> filterShelvesByUserId(final Set<Shelf> shelves, final Long userId) {
        return BookUtils.filterShelvesByUserId(shelves, userId);
    }
}