package org.booklore.benchmark;

import org.booklore.model.entity.BookMetadataEntity;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.infra.Blackhole;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

@State(Scope.Benchmark)
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MICROSECONDS)
public class BookQueryMetadataLockBenchmark {

    private List<BookMetadataEntity> metadataEntities;

    @Setup(Level.Trial)
    public void setup() {
        metadataEntities = new ArrayList<>(1000);
        for (int i = 0; i < 1000; i++) {
            BookMetadataEntity metadata = new BookMetadataEntity();
            metadata.applyLockToAllFields(i % 10 == 0);
            metadataEntities.add(metadata);
        }
    }

    @Benchmark
    public void computeAllMetadataLockedFromEntity(Blackhole bh) {
        int lockedCount = 0;
        for (int i = 0; i < metadataEntities.size(); i++) {
            if (metadataEntities.get(i).areAllFieldsLocked()) {
                lockedCount++;
            }
        }
        bh.consume(lockedCount);
    }
}
