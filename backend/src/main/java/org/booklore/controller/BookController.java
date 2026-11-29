package org.booklore.controller;

import org.booklore.browse.BrowsePage;
import org.booklore.config.BookCacheEvictionListener;
import org.booklore.config.CacheConfig;
import org.booklore.config.security.annotation.CheckBookAccess;
import org.booklore.config.security.service.AuthenticationService;
import org.booklore.exception.ApiError;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookRecommendation;
import org.booklore.model.dto.BookViewerSettings;
import org.booklore.model.dto.browse.FacetGroupsResponse;
import org.booklore.model.dto.request.AttachBookFileRequest;
import org.booklore.model.dto.request.CreatePhysicalBookRequest;
import org.booklore.model.dto.request.DuplicateDetectionRequest;
import org.booklore.model.dto.request.PersonalRatingUpdateRequest;
import org.booklore.model.dto.request.ReadProgressRequest;
import org.booklore.model.dto.request.ReadStatusUpdateRequest;
import org.booklore.model.dto.request.ShelvesAssignmentRequest;
import org.booklore.model.dto.response.AttachBookFileResponse;
import org.booklore.model.dto.response.BookDeletionResponse;
import org.booklore.model.dto.response.BookStatusUpdateResponse;
import org.booklore.model.dto.response.DuplicateGroup;
import org.booklore.model.dto.response.PersonalRatingUpdateResponse;
import org.booklore.model.enums.ResetProgressType;
import org.booklore.service.book.BookFileAttachmentService;
import org.booklore.service.book.BookService;
import org.booklore.service.book.BookUpdateService;
import org.booklore.service.book.DuplicateDetectionService;
import org.booklore.service.book.PhysicalBookService;
import org.booklore.service.browse.BookBrowseService;
import org.booklore.service.browse.BookFacetService;
import org.booklore.service.metadata.BookMetadataService;
import org.booklore.service.progress.ReadingProgressService;
import org.booklore.service.recommender.BookRecommendationService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.Parameter;
import io.swagger.v3.oas.annotations.responses.ApiResponse;
import io.swagger.v3.oas.annotations.responses.ApiResponses;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.Size;
import lombok.AllArgsConstructor;
import org.springframework.cache.Cache;
import org.springframework.cache.CacheManager;
import org.springframework.core.io.Resource;
import org.springframework.data.domain.Pageable;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.ByteArrayOutputStream;
import java.util.zip.GZIPOutputStream;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

@Tag(name = "Books", description = "Endpoints for managing books, their metadata, progress, and recommendations")
@RequestMapping("/api/v1/books")
@Validated
@RestController
@AllArgsConstructor
public class BookController {

    private final BookService bookService;
    private final BookBrowseService bookBrowseService;
    private final BookFacetService bookFacetService;
    private final BookUpdateService bookUpdateService;
    private final BookRecommendationService bookRecommendationService;
    private final BookFileAttachmentService bookFileAttachmentService;
    private final BookMetadataService bookMetadataService;
    private final ReadingProgressService readingProgressService;
    private final PhysicalBookService physicalBookService;
    private final DuplicateDetectionService duplicateDetectionService;
    private final ObjectMapper objectMapper;
    private final CacheManager cacheManager;
    private final AuthenticationService authenticationService;

    record CachedJsonResponse(byte[] plainBody, byte[] gzipBody, String eTag) {}

    static String booksJsonCacheKey(final Long userId, final boolean withDescription, final boolean stripForListView) {
        return "USER_" + userId + "_" + withDescription + "_" + stripForListView;
    }

    private static byte[] compressGzip(final byte[] data) throws IOException {
        try (final ByteArrayOutputStream baos = new ByteArrayOutputStream(Math.max(256, data.length / 6));
             final GZIPOutputStream gzipOut = new GZIPOutputStream(baos) {
                 { def.setLevel(java.util.zip.Deflater.BEST_SPEED); }
             }) {
            gzipOut.write(data);
            gzipOut.finish();
            return baos.toByteArray();
        }
    }

    static CachedJsonResponse createCachedJsonResponse(final ObjectMapper objectMapper, final List<Book> books) throws IOException {
        final byte[] jsonBytes = objectMapper.writeValueAsBytes(books);
        final byte[] gzipBytes = compressGzip(jsonBytes);
        final String eTag = "\"books-" + Integer.toHexString(Arrays.hashCode(jsonBytes)) + "\"";
        return new CachedJsonResponse(jsonBytes, gzipBytes, eTag);
    }

    @Operation(summary = "Get all books",
            description = "Retrieve a list of all books. Optionally include descriptions.")
    @ApiResponse(responseCode = "200", description = "List of books returned successfully")
    @GetMapping(produces = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<byte[]> getBooks(
            @Parameter(description = "Include book descriptions in the response")
            @RequestParam(required = false, defaultValue = "false") final boolean withDescription,
            @Parameter(description = "Remove other metadata fields from the response")
            @RequestParam(required = false, defaultValue = "true") final boolean stripForListView,
            @RequestHeader(value = HttpHeaders.IF_NONE_MATCH, required = false) final String ifNoneMatch,
            @RequestHeader(value = HttpHeaders.ACCEPT_ENCODING, required = false) final String acceptEncoding)
            throws Exception {

        final Long userId = authenticationService.getAuthenticatedUser().getId();
        final String cacheKey = booksJsonCacheKey(userId, withDescription, stripForListView);

        final Cache jsonCache = cacheManager.getCache(CacheConfig.BOOKS_LIST_VIEW_JSON_CACHE);
        CachedJsonResponse cached;
        if (jsonCache != null) {
            cached = jsonCache.get(cacheKey, CachedJsonResponse.class);
        } else {cached = null;}

        if (cached == null) {
            final List<Book> books = bookService.getBookDTOs(withDescription, stripForListView);
            cached = createCachedJsonResponse(objectMapper, books);
            if (jsonCache != null) {
                jsonCache.put(cacheKey, cached);
            }
        }

        if (ifNoneMatch != null && ifNoneMatch.equals(cached.eTag())) {
            return ResponseEntity.status(HttpStatus.NOT_MODIFIED)
                    .eTag(cached.eTag())
                    .cacheControl(CacheControl.noCache().mustRevalidate())
                    .build();
        }

        final boolean supportsGzip = acceptEncoding != null && acceptEncoding.toLowerCase().contains("gzip");
        if (supportsGzip) {
            return ResponseEntity.ok()
                    .contentType(MediaType.APPLICATION_JSON)
                    .header(HttpHeaders.CONTENT_ENCODING, "gzip")
                    .header(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING)
                    .contentLength(cached.gzipBody().length)
                    .eTag(cached.eTag())
                    .cacheControl(CacheControl.noCache().mustRevalidate())
                    .body(cached.gzipBody());
        }

        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON)
                .header(HttpHeaders.VARY, HttpHeaders.ACCEPT_ENCODING)
                .contentLength(cached.plainBody().length)
                .eTag(cached.eTag())
                .cacheControl(CacheControl.noCache().mustRevalidate())
                .body(cached.plainBody());
    }

    @Operation(summary = "Get books (paginated)",
            description = "Retrieve a page of books. " +
                    "Supports cursor pagination plus sort, facet, facet_logic, and query parameters; " +
                    "with none of these the legacy page/size behavior is preserved.")
    @ApiResponse(responseCode = "200", description = "Page of books returned successfully")
    @GetMapping("/page")
    public ResponseEntity<BrowsePage<Book>> getBooksPaged(
            @Parameter(hidden = true) final Pageable pageable,
            @Parameter(description = "Comma-separated sort keys; " +
                    "prefix a key with '-' for descending (e.g. seriesName,-seriesNumber)")
            @RequestParam(required = false) final String sort,
            @Parameter(description = "Facet selection in key:value form; " +
                    "repeatable (e.g. facet=genre:Horror&facet=read_status:READ)")
            @RequestParam(required = false) final List<String> facet,
            @Parameter(description = "How facet values combine within a group: and, or, or not")
            @RequestParam(name = "facet_logic", required = false) final String facetLogic,
            @Parameter(description = "Free-text search across title, series, author, genre, tag, ISBN, and ASIN")
            @RequestParam(required = false) final String query,
            @Parameter(description = "Opaque pagination cursor from a prior response's links")
            @RequestParam(required = false) final String cursor) {
        final boolean browseMode = sort != null || facet != null || facetLogic != null || query != null || cursor != null;
        if (browseMode) {
            return ResponseEntity.ok(bookBrowseService.browse(sort, facet, facetLogic, query, cursor, pageable));
        }
        return ResponseEntity.ok(bookBrowseService.wrapLegacy(bookService.getBookDTOsPaged(pageable), pageable));
    }

    @Operation(summary = "Get book facets",
            description = "Available facet values and counts for the current user, " +
                    "scoped by the same facet, facet_logic, and query parameters as the page endpoint. " +
                    "Each facet omits its own selections from its counts.")
    @ApiResponse(responseCode = "200", description = "Facet groups returned successfully")
    @GetMapping("/facets")
    public ResponseEntity<FacetGroupsResponse> getBookFacets(
            @Parameter(description = "Facet selection in key:value form; repeatable")
            @RequestParam(required = false) final List<String> facet,
            @Parameter(description = "How facet values combine within a group: and, or, or not")
            @RequestParam(name = "facet_logic", required = false) final String facetLogic,
            @Parameter(description = "Free-text search applied to the counts")
            @RequestParam(required = false) final String query) {
        return ResponseEntity.ok(bookFacetService.getFacets(facet, facetLogic, query));
    }

    @Operation(summary = "Get matching book ids",
            description = "Returns every book id matching the given sort, facet, facet_logic, " +
                    "and query parameters, in sort order. For select-all over the current filters.")
    @ApiResponse(responseCode = "200", description = "Matching book ids returned successfully")
    @GetMapping("/ids")
    public ResponseEntity<List<Long>> getBookIds(
            @Parameter(description = "Comma-separated sort keys; prefix a key with '-' for descending")
            @RequestParam(required = false) final String sort,
            @Parameter(description = "Facet selection in key:value form; repeatable")
            @RequestParam(required = false) final List<String> facet,
            @Parameter(description = "How facet values combine within a group: and, or, or not")
            @RequestParam(name = "facet_logic", required = false) final String facetLogic,
            @Parameter(description = "Free-text search")
            @RequestParam(required = false) final String query) {
        return ResponseEntity.ok(bookBrowseService.findAllIds(sort, facet, facetLogic, query));
    }

    @Operation(summary = "Get a book by ID", description = "Retrieve details of a specific book by its ID.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Book details returned successfully"),
            @ApiResponse(responseCode = "404", description = "Book not found")
    })
    @GetMapping("/{bookId}")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<Book> getBook(
            @Parameter(description = "ID of the book to retrieve") @PathVariable final long bookId,
            @Parameter(description = "Include book description in the response")
            @RequestParam(required = false, defaultValue = "false") final boolean withDescription) {
        return ResponseEntity.ok(bookService.getBook(bookId, withDescription));
    }

    @Operation(summary = "Create a physical book",
            description = "Create a physical book without digital files. " +
                    "Requires library management permission or admin.")
    @ApiResponses({
            @ApiResponse(responseCode = "201", description = "Physical book created successfully"),
            @ApiResponse(responseCode = "400", description = "Invalid request"),
            @ApiResponse(responseCode = "403", description = "Forbidden"),
            @ApiResponse(responseCode = "404", description = "Library not found")
    })
    @PostMapping("/physical")
    @PreAuthorize("@securityUtil.canManageLibrary() or @securityUtil.isAdmin()")
    public ResponseEntity<Book> createPhysicalBook(
            @Parameter(description = "Physical book creation request")
            @RequestBody @Valid final CreatePhysicalBookRequest request) {
        return ResponseEntity.status(201).body(physicalBookService.createPhysicalBook(request));
    }

    @Operation(summary = "Delete books",
            description = "Delete one or more books by their IDs. Requires admin or delete permission.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Books deleted successfully"),
            @ApiResponse(responseCode = "403", description = "Forbidden")
    })
    @PreAuthorize("@securityUtil.canDeleteBook() or @securityUtil.isAdmin()")
    @DeleteMapping
    public ResponseEntity<BookDeletionResponse> deleteBooks(
            @Parameter(description = "Set of book IDs to delete") @RequestParam final Set<Long> ids) {
        return bookService.deleteBooks(ids);
    }

    @Operation(summary = "Get books by IDs",
            description = "Retrieve multiple books by their IDs. Optionally include descriptions.")
    @ApiResponse(responseCode = "200", description = "Books returned successfully")
    @GetMapping("/batch")
    public ResponseEntity<List<Book>> getBooksByIds(
            @Parameter(description = "Set of book IDs to retrieve") @RequestParam final Set<Long> ids,
            @Parameter(description = "Include book descriptions in the response")
            @RequestParam(required = false, defaultValue = "false") final boolean withDescription) {
        return ResponseEntity.ok(bookService.getBooksByIds(ids, withDescription));
    }

    @Operation(summary = "Get ComicInfo metadata", description = "Retrieve ComicInfo metadata for a specific book.")
    @ApiResponse(responseCode = "200", description = "ComicInfo metadata returned successfully")
    @GetMapping("/{bookId}/cbx/metadata/comicinfo")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<?> getComicInfoMetadata(
            @Parameter(description = "ID of the book") @PathVariable final long bookId) {
        return ResponseEntity.ok(bookMetadataService.getComicInfoMetadata(bookId));
    }

    @Operation(summary = "Get file metadata", description = "Extract embedded metadata from the book file.")
    @ApiResponse(responseCode = "200", description = "File metadata returned successfully")
    @GetMapping("/{bookId}/file-metadata")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<?> getFileMetadata(
            @Parameter(description = "ID of the book") @PathVariable final long bookId) {
        return ResponseEntity.ok(bookMetadataService.getFileMetadata(bookId));
    }

    @Operation(summary = "Get book content",
            description = "Retrieve the binary content of a book for reading. " +
                    "Supports HTTP Range requests for partial content streaming.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Full book content returned"),
            @ApiResponse(responseCode = "206", description = "Partial content returned for Range request")
    })
    @GetMapping("/{bookId}/content")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<Resource> getBookContent(
            @Parameter(description = "ID of the book") @PathVariable final long bookId,
            @Parameter(description = "Optional book type for alternative format (e.g., EPUB, PDF, MOBI)")
            @RequestParam(required = false) final String bookType) {
        return bookService.getBookContent(bookId, bookType);
    }

    @Operation(summary = "Replace book content",
            description = "Overwrite the primary PDF file for a book with the uploaded content. " +
                    "Used by the document viewer to persist annotation changes.")
    @ApiResponses({
            @ApiResponse(responseCode = "204", description = "Book content replaced successfully"),
            @ApiResponse(responseCode = "404", description = "Book not found")
    })
    @PutMapping("/{bookId}/content")
    @PreAuthorize("@securityUtil.canEditMetadata() or @securityUtil.isAdmin()")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<Void> replaceBookContent(
            @Parameter(description = "ID of the book") @PathVariable final long bookId,
            @Parameter(description = "Optional book type for alternative format")
            @RequestParam(required = false) final String bookType,
            final HttpServletRequest request) throws IOException {
        bookService.replaceBookContent(bookId, bookType, request.getInputStream());
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Download book",
            description = "Download the book file. Requires download permission or admin.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Book downloaded successfully"),
            @ApiResponse(responseCode = "403", description = "Forbidden")
    })
    @GetMapping("/{bookId}/download")
    @PreAuthorize("@securityUtil.canDownload() or @securityUtil.isAdmin()")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<StreamingResponseBody> downloadBook(@Parameter(description = "ID of the book to download")
                                                              @PathVariable("bookId") final Long bookId) {
        return bookService.downloadBook(bookId);
    }

    @Operation(summary = "Download all book files",
            description = "Download all files for a book as a ZIP archive. " +
                    "For single-file books, downloads the file directly. Requires download permission or admin.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Files downloaded successfully"),
            @ApiResponse(responseCode = "403", description = "Forbidden"),
            @ApiResponse(responseCode = "404", description = "Book not found")
    })
    @GetMapping("/{bookId}/download-all")
    @PreAuthorize("@securityUtil.canDownload() or @securityUtil.isAdmin()")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<StreamingResponseBody> downloadAllBookFiles(
            @Parameter(description = "ID of the book") @PathVariable("bookId") final Long bookId) {
        return bookService.downloadAllBookFiles(bookId);
    }

    @Operation(summary = "Get viewer settings", description = "Retrieve viewer settings for a specific book file.")
    @ApiResponse(responseCode = "200", description = "Viewer settings returned successfully")
    @GetMapping("/{bookId}/viewer-setting")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<BookViewerSettings> getBookViewerSettings(
            @Parameter(description = "ID of the book") @PathVariable final long bookId,
            @Parameter(description = "ID of the book file") @RequestParam final long bookFileId) {
        return ResponseEntity.ok(bookService.getBookViewerSetting(bookId, bookFileId));
    }

    @Operation(summary = "Update viewer settings", description = "Update viewer settings for a specific book.")
    @ApiResponse(responseCode = "204", description = "Viewer settings updated successfully")
    @PutMapping("/{bookId}/viewer-setting")
    @CheckBookAccess(bookIdParam = "bookId")
    public ResponseEntity<Void> updateBookViewerSettings(
            @Parameter(description = "Viewer settings to update")
            @RequestBody @Valid final BookViewerSettings bookViewerSettings,
            @Parameter(description = "ID of the book") @PathVariable final long bookId) {
        bookService.updateBookViewerSetting(bookId, bookViewerSettings);
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Assign books to shelves", description = "Assign or unassign books to/from shelves.")
    @ApiResponse(responseCode = "200", description = "Books assigned/unassigned to shelves successfully")
    @PostMapping("/shelves")
    public ResponseEntity<List<Book>> addBookToShelf(
            @Parameter(description = "Shelves assignment request")
            @RequestBody @Valid final ShelvesAssignmentRequest request) {
        final List<Book> result = bookService.assignShelvesToBooks(request.getBookIds(),
                request.getShelvesToAssign(), request.getShelvesToUnassign());
        BookCacheEvictionListener.evictBooksListView();
        return ResponseEntity.ok(result);
    }

    @Operation(summary = "Update read progress", description = "Update the read progress for a book.")
    @ApiResponse(responseCode = "204", description = "Read progress updated successfully")
    @PostMapping("/progress")
    public ResponseEntity<Void> addBookToProgress(
            @Parameter(description = "Read progress request") @RequestBody @Valid final ReadProgressRequest request) {
        bookService.updateReadProgress(request);
        BookCacheEvictionListener.evictBooksListView();
        return ResponseEntity.noContent().build();
    }

    @Operation(summary = "Get book recommendations", description = "Get recommended books based on a specific book.")
    @ApiResponse(responseCode = "200", description = "Recommendations returned successfully")
    @GetMapping("/{id}/recommendations")
    @CheckBookAccess(bookIdParam = "id")
    public ResponseEntity<List<BookRecommendation>> getRecommendations(
            @Parameter(description = "ID of the book for recommendations") @PathVariable final Long id,
            @Parameter(description = "Maximum number of recommendations to return (max 25)")
            @RequestParam(defaultValue = "25") @Max(25) @Min(1) final int limit) {
        return ResponseEntity.ok(bookRecommendationService.getRecommendations(id, limit));
    }

    @Operation(summary = "Update read status", description = "Update the read status for one or more books.")
    @ApiResponse(responseCode = "200", description = "Read status updated successfully")
    @PostMapping("/status")
    public List<BookStatusUpdateResponse> updateReadStatus(@RequestBody @Valid final ReadStatusUpdateRequest request) {
        final List<BookStatusUpdateResponse> result = bookService.updateReadStatus(request.getBookIds(), request.getStatus());
        BookCacheEvictionListener.evictBooksListView();
        return result;
    }

    @Operation(summary = "Reset reading progress", description = "Reset the reading progress for one or more books.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Progress reset successfully"),
            @ApiResponse(responseCode = "400", description = "No book IDs provided")
    })
    @PostMapping("/reset-progress")
    public ResponseEntity<List<BookStatusUpdateResponse>> resetProgress(
            @Parameter(description = "List of book IDs to reset progress for")
            @RequestBody @Size(max = 500) final List<Long> bookIds,
            @Parameter(description = "Type of progress reset") @RequestParam final ResetProgressType type) {
        if (bookIds == null || bookIds.isEmpty()) {
            throw ApiError.GENERIC_BAD_REQUEST.createException("No book IDs provided");
        }
        final List<BookStatusUpdateResponse> result = readingProgressService.resetProgress(bookIds, type);
        BookCacheEvictionListener.evictBooksListView();
        return ResponseEntity.ok(result);
    }

    @Operation(summary = "Update personal rating", description = "Update the personal rating for one or more books.")
    @ApiResponse(responseCode = "200", description = "Personal rating updated successfully")
    @PutMapping("/personal-rating")
    public ResponseEntity<List<PersonalRatingUpdateResponse>> updatePersonalRating(
            @Parameter(description = "Personal rating update request")
            @RequestBody @Valid final PersonalRatingUpdateRequest request) {
        final List<PersonalRatingUpdateResponse> result =
                bookUpdateService.updatePersonalRating(request.ids(), request.rating());
        BookCacheEvictionListener.evictBooksListView();
        return ResponseEntity.ok(result);
    }

    @Operation(summary = "Reset personal rating", description = "Reset the personal rating for one or more books.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Personal rating reset successfully"),
            @ApiResponse(responseCode = "400", description = "No book IDs provided")
    })
    @PostMapping("/reset-personal-rating")
    public ResponseEntity<List<PersonalRatingUpdateResponse>> resetPersonalRating(
            @Parameter(description = "List of book IDs to reset personal rating for")
            @RequestBody @Size(max = 500) final List<Long> bookIds) {
        if (bookIds == null || bookIds.isEmpty()) {
            throw ApiError.GENERIC_BAD_REQUEST.createException("No book IDs provided");
        }
        final List<PersonalRatingUpdateResponse> updatedBooks = bookUpdateService.resetPersonalRating(bookIds);
        BookCacheEvictionListener.evictBooksListView();
        return ResponseEntity.ok(updatedBooks);
    }

    @Operation(summary = "Find duplicate books",
            description = "Detect potential duplicate books in a library using configurable matching strategies.")
    @ApiResponse(responseCode = "200", description = "Duplicate groups returned successfully")
    @PostMapping("/duplicates")
    @PreAuthorize("@securityUtil.canManageLibrary() or @securityUtil.isAdmin()")
    public ResponseEntity<List<DuplicateGroup>> findDuplicates(
            @Parameter(description = "Duplicate detection configuration")
            @RequestBody @Valid final DuplicateDetectionRequest request) {
        return ResponseEntity.ok(duplicateDetectionService.findDuplicates(request));
    }

    @Operation(summary = "Toggle physical book flag", description = "Mark or unmark a book as a physical book.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Physical flag updated successfully"),
            @ApiResponse(responseCode = "404", description = "Book not found")
    })
    @PatchMapping("/{bookId}/physical")
    @CheckBookAccess(bookIdParam = "bookId")
    @PreAuthorize("@securityUtil.canManageLibrary() or @securityUtil.isAdmin()")
    public ResponseEntity<Book> togglePhysicalFlag(
            @Parameter(description = "ID of the book") @PathVariable final long bookId,
            @Parameter(description = "Whether the book is physical") @RequestParam final boolean physical) {
        return ResponseEntity.ok(physicalBookService.togglePhysicalFlag(bookId, physical));
    }

    @Operation(summary = "Attach book files",
            description = "Attach book files from single-file source books to a target book as alternative formats.")
    @ApiResponses({
            @ApiResponse(responseCode = "200", description = "Book files attached successfully"),
            @ApiResponse(responseCode = "400", description = "Invalid request - books must be in same library, " +
                    "                                           sources must have exactly one file each"),
            @ApiResponse(responseCode = "403", description = "Forbidden - requires library management permission"),
            @ApiResponse(responseCode = "404", description = "Book not found")
    })
    @PostMapping("/{targetBookId}/attach-file")
    @PreAuthorize("@securityUtil.canManageLibrary() or @securityUtil.isAdmin()")
    public ResponseEntity<AttachBookFileResponse> attachBookFiles(
            @Parameter(description = "ID of the target book to attach the files to") @PathVariable final Long targetBookId,
            @Parameter(description = "Request containing source book IDs and delete option")
            @RequestBody @Valid final AttachBookFileRequest request) {
        return ResponseEntity.ok(bookFileAttachmentService.attachBookFiles(targetBookId,
                request.getSourceBookIds(), request.isMoveFiles()));
    }
}