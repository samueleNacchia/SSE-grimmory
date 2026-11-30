package org.booklore.controller;

import com.github.benmanes.caffeine.cache.Caffeine;
import org.booklore.config.CacheConfig;
import org.booklore.controller.BookController.CachedJsonResponse;
import org.booklore.model.dto.Book;
import org.booklore.model.dto.BookMetadata;
import org.booklore.model.dto.Shelf;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;
import org.springframework.cache.Cache;
import org.springframework.cache.caffeine.CaffeineCacheManager;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class BookControllerSerializationBenchmark {

    private List<Book> books;
    private ObjectMapper objectMapper;
    private Cache jsonCache;
    private Long userId;
    private boolean withDescription;
    private boolean stripForListView;
    private String cacheKey;

    @Setup(Level.Trial)
    public void setup() throws IOException {
        userId = 1L;
        withDescription = false;
        stripForListView = true;
        cacheKey = BookController.booksJsonCacheKey(userId, withDescription, stripForListView);
        objectMapper = new ObjectMapper();

        books = new ArrayList<>(1000);
        for (long i = 1; i <= 1000; i++) {
            Set<Shelf> shelves = HashSet.newHashSet(2);
            shelves.add(Shelf.builder().id(10L).name("Favorites").userId(1L).build());

            BookMetadata metadata = BookMetadata.builder()
                    .bookId(i)
                    .title("Sample Book Title Number " + i)
                    .publisher("Publisher " + (i % 20))
                    .language("en")
                    .pageCount(320)
                    .allMetadataLocked(false)
                    .build();

            Book book = Book.builder()
                    .id(i)
                    .libraryId(1L)
                    .metadata(metadata)
                    .shelves(shelves)
                    .build();

            books.add(book);
        }

        CaffeineCacheManager cacheManager = new CaffeineCacheManager(CacheConfig.BOOKS_LIST_VIEW_JSON_CACHE);
        cacheManager.setCaffeine(Caffeine.newBuilder()
                .maximumSize(200)
                .expireAfterWrite(Duration.ofMinutes(10)));
        jsonCache = cacheManager.getCache(CacheConfig.BOOKS_LIST_VIEW_JSON_CACHE);

        // Pre-popola la cache per il benchmark di Cache Hit
        jsonCache.put(cacheKey, BookController.createCachedJsonResponse(objectMapper, books));
    }

    @Benchmark
    public void cachedJsonHit(Blackhole bh) {
        CachedJsonResponse cached = jsonCache.get(cacheKey, CachedJsonResponse.class);
        bh.consume(cached.gzipBody());
        bh.consume(cached.eTag());
    }

    @Benchmark
    public void cacheMissBuild(Blackhole bh) throws IOException {
        bh.consume(objectMapper.writeValueAsBytes(books));
    }

    @Benchmark
    public void cachedResponseBuild(Blackhole bh) throws IOException {
        bh.consume(BookController.createCachedJsonResponse(objectMapper, books));
    }
}