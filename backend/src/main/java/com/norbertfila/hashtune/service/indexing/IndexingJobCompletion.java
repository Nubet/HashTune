package com.norbertfila.hashtune.service.indexing;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import com.norbertfila.hashtune.entity.track.Track;
import com.norbertfila.hashtune.repository.indexing.IndexingJobRepository;
import com.norbertfila.hashtune.repository.track.TrackRepository;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
@RequiredArgsConstructor
public class IndexingJobCompletion {
    private final IndexingJobRepository jobs;
    private final TrackRepository tracks;

    @Transactional
    public void save(IndexingJob job, Track track) {
        if (track != null) tracks.save(track);
        jobs.save(job);
    }
}
