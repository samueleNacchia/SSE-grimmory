package org.booklore.benchmark;

import org.booklore.model.dto.Book;
import org.booklore.model.dto.Shelf;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.UserBookFileProgressEntity;
import org.booklore.model.entity.UserBookProgressEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.model.enums.ReadStatus;
import org.booklore.service.progress.ReadingProgressService;
import org.booklore.util.BookUtils;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.time.Instant;
import java.util.stream.Collectors;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class BookListPostProcessingBenchmark {

    private List<Book> books;
    private Map<Long, UserBookProgressEntity> progressMap;
    private Map<Long, UserBookFileProgressEntity> fileProgressMap;
    private ReadingProgressService readingProgressService;
    private Long userId;
    private boolean includeDescription;

    @Setup(Level.Invocation)
    public void setup() {
        userId = 1L;
        includeDescription = false;
        readingProgressService = createReadingProgressService();
        books = new ArrayList<>(1000);
        progressMap = HashMap.newHashMap(1000);
        fileProgressMap = HashMap.newHashMap(1000);

        for (long i = 1; i <= 1000; i++) {
            Set<Shelf> shelves = HashSet.newHashSet(4);
            Shelf s1 = Shelf.builder()
                    .id(10L)
                    .userId(1L)
                    .build();

            Shelf s2 = Shelf.builder()
                    .id(20L)
                    .userId(2L)
                    .build();

            shelves.add(s1);
            shelves.add(s2);

            Book b = Book.builder()
                    .id(i)
                    .shelves(shelves)
                    .build();

            books.add(b);

            if (i % 10 == 0) {
                progressMap.put(i, UserBookProgressEntity.builder()
                        .readStatus(ReadStatus.READING)
                        .personalRating(4)
                        .koboProgressPercent(42.35f)
                        .epubProgressPercent(35.5f)
                        .lastReadTime(Instant.parse("2026-01-01T12:00:00Z"))
                        .build());
            }
            if (i % 5 == 0) {
                BookFileEntity bookFile = new BookFileEntity();
                bookFile.setBookType(BookFileType.EPUB);
                fileProgressMap.put(i, UserBookFileProgressEntity.builder()
                        .bookFile(bookFile)
                        .progressPercent(35.5f)
                        .positionData("epubcfi(/6/4)")
                        .positionHref("chapter.xhtml")
                        .contentSourceProgressPercent(35.5f)
                        .lastReadTime(Instant.parse("2026-01-02T12:00:00Z"))
                        .build());
            }
        }
    }

    @Benchmark
    public void postProcessing(Blackhole bh) {
        Set<Long> bookIds = books.stream().map(Book::getId).collect(Collectors.toSet());

        books.forEach(book -> {
            readingProgressService.enrichBookWithProgress(
                    book,
                    progressMap.get(book.getId()),
                    fileProgressMap.get(book.getId())
            );
            Set<Shelf> filtered = BookUtils.filterShelvesByUserId(book.getShelves(), userId);
            book.setShelves(!includeDescription && filtered != null && filtered.isEmpty() ? null : filtered);
        });

        bh.consume(bookIds);
        bh.consume(books);
    }

    private ReadingProgressService createReadingProgressService() {
        try {
            java.lang.reflect.Constructor<ReadingProgressService> constructor =
                    ReadingProgressService.class.getDeclaredConstructor(
                            org.booklore.repository.UserBookProgressRepository.class,
                            org.booklore.repository.UserBookFileProgressRepository.class,
                            org.booklore.repository.BookRepository.class,
                            org.booklore.repository.BookFileRepository.class,
                            org.booklore.repository.UserRepository.class,
                            org.booklore.config.security.service.AuthenticationService.class,
                            org.booklore.service.kobo.KoboReadingStateService.class,
                            org.booklore.service.koreader.KoreaderService.class,
                            org.booklore.service.hardcover.HardcoverSyncService.class
                    );
            constructor.setAccessible(true);
            return constructor.newInstance(null, null, null, null, null, null, null, null, null);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("Impossibile istanziare ReadingProgressService", ex);
        }
    }
}