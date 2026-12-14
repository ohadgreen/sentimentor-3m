package com.acme.repositories;

import com.acme.model.trend.TrendAnalysisJob;
import com.acme.model.trend.TrendJobStatus;
import org.springframework.data.mongodb.repository.MongoRepository;

import java.util.Collection;
import java.util.List;

public interface TrendAnalysisJobRepository extends MongoRepository<TrendAnalysisJob, String> {
    List<TrendAnalysisJob> findTop10ByUserIdOrderByCreateDateDesc(String userId);

    List<TrendAnalysisJob> findByUserIdAndJobStatusOrderByCreateDateDesc(String userId, TrendJobStatus status);

    List<TrendAnalysisJob> findByJobStatusIn(Collection<TrendJobStatus> statuses);

    List<TrendAnalysisJob> findByJobStatusAndNextForwardDateLessThanEqual(TrendJobStatus status, String date);
}
