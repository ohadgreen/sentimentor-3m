package com.acme.services;

import com.acme.model.trend.TrendAnalysisJob;
import com.acme.repositories.TrendAnalysisJobRepository;
import org.springframework.stereotype.Service;

import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;

/**
 * Read-modify-write of a trend job under a per-job lock, so the forward scheduler and the extend endpoint
 * never overwrite each other's changes. In-process only: the app runs as a single instance.
 */
@Service
public class TrendJobStore {

    private final TrendAnalysisJobRepository repository;
    private final ConcurrentHashMap<String, Object> locks = new ConcurrentHashMap<>();

    public TrendJobStore(TrendAnalysisJobRepository repository) {
        this.repository = repository;
    }

    /**
     * Loads the job fresh, applies {@code mutation} and saves it. An exception thrown by the mutation
     * propagates and nothing is saved.
     *
     * @return the saved job, or empty when the job does not exist
     */
    public Optional<TrendAnalysisJob> update(String jobId, Consumer<TrendAnalysisJob> mutation) {
        Object lock = locks.computeIfAbsent(jobId, id -> new Object());
        synchronized (lock) {
            Optional<TrendAnalysisJob> found = repository.findById(jobId);
            if (found.isEmpty()) {
                return Optional.empty();
            }
            TrendAnalysisJob job = found.get();
            mutation.accept(job);
            return Optional.of(repository.save(job));
        }
    }
}
