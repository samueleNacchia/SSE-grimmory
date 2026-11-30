package org.booklore.service.book;

import org.booklore.model.dto.Book;
import org.booklore.model.dto.Shelf;
import org.booklore.model.entity.BookFileEntity;
import org.booklore.model.entity.UserBookFileProgressEntity;
import org.booklore.model.entity.UserBookProgressEntity;
import org.booklore.model.enums.BookFileType;
import org.booklore.model.enums.ReadStatus;
import org.booklore.service.progress.ReadingProgressService;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.util.*;
import java.util.concurrent.TimeUnit;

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
        books = new ArrayList<>(1000);
        progressMap = HashMap.newHashMap(1000);
        fileProgressMap = HashMap.newHashMap(1000);
        readingProgressService = new ReadingProgressService(
                null, null, null, null, null, null, null, null, null
        );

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
                UserBookProgressEntity progress = new UserBookProgressEntity();
                progress.setReadStatus(ReadStatus.READING);
                progress.setKoboProgressPercent(42.35f);
                progressMap.put(i, progress);
            }

            if (i % 5 == 0) {
                BookFileEntity bookFile = new BookFileEntity();
                bookFile.setBookType(BookFileType.EPUB);

                UserBookFileProgressEntity fileProgress = new UserBookFileProgressEntity();
                fileProgress.setBookFile(bookFile);
                fileProgress.setPositionData("epubcfi(/6/4)");
                fileProgress.setPositionHref("chapter.xhtml");
                fileProgress.setProgressPercent(35.5f);
                fileProgressMap.put(i, fileProgress);
            }
        }
    }

    @Benchmark
    public void postProcessing(Blackhole bh) {
        bh.consume(BookService.collectBookIds(books));
        bh.consume(BookService.postProcessBookDTOs(
                books,
                userId,
                includeDescription,
                progressMap,
                fileProgressMap,
                readingProgressService
        ));
    }
}