package com.norbertfila.hashtune.service.indexing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.norbertfila.hashtune.entity.indexing.IndexingJob;
import com.norbertfila.hashtune.entity.indexing.IndexingJobStatus;
import com.norbertfila.hashtune.entity.track.Track;
import com.norbertfila.hashtune.entity.track.TrackStatus;
import com.norbertfila.hashtune.repository.indexing.IndexingJobRepository;
import com.norbertfila.hashtune.repository.track.TrackRepository;
import java.time.Instant;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.test.context.junit.jupiter.SpringJUnitConfig;
import org.springframework.transaction.annotation.EnableTransactionManagement;

@SpringJUnitConfig(IndexingJobCompletionTest.Config.class)
class IndexingJobCompletionTest {
    @Autowired
    private IndexingJobCompletion completion;

    @Autowired
    private JdbcTemplate jdbc;

    @Test
    void rollsBackTrackStatusWhenSavingJobFails() {
        jdbc.execute("CREATE TABLE completion_test (status VARCHAR(32))");
        jdbc.update("INSERT INTO completion_test VALUES ('UPLOADED')");
        Instant now = Instant.now();
        UUID trackId = UUID.randomUUID();
        Track track =
                new Track(trackId, "Track", "Artist", "Album", null, null, null, null, TrackStatus.INDEXED, now, now);
        IndexingJob job = new IndexingJob(
                UUID.randomUUID(), trackId, IndexingJobStatus.COMPLETED, 100, 1, null, null, now, now, now);
        assertThatThrownBy(() -> completion.save(job, track)).isInstanceOf(IllegalStateException.class);
        assertThat(jdbc.queryForObject("SELECT status FROM completion_test", String.class))
                .isEqualTo("UPLOADED");
    }

    @Configuration
    @EnableTransactionManagement
    static class Config {
        @Bean
        DriverManagerDataSource dataSource() {
            return new DriverManagerDataSource("jdbc:h2:mem:completion;DB_CLOSE_DELAY=-1", "sa", "");
        }

        @Bean
        JdbcTemplate jdbc(DriverManagerDataSource source) {
            return new JdbcTemplate(source);
        }

        @Bean
        DataSourceTransactionManager transactionManager(DriverManagerDataSource source) {
            return new DataSourceTransactionManager(source);
        }

        @Bean
        IndexingJobCompletion completion(JdbcTemplate jdbc) {
            TrackRepository tracks = mock(TrackRepository.class);
            IndexingJobRepository jobs = mock(IndexingJobRepository.class);
            when(tracks.save(any())).thenAnswer(invocation -> {
                jdbc.update("UPDATE completion_test SET status = 'INDEXED'");
                return invocation.getArgument(0);
            });
            when(jobs.save(any())).thenThrow(new IllegalStateException("database save failed"));
            return new IndexingJobCompletion(jobs, tracks);
        }
    }
}
