package com.norbertfila.hashtune.repository.fingerprint;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.jdbc.Sql;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest
@ActiveProfiles("test")
@Transactional
@Sql(
        statements =
                "CREATE TABLE IF NOT EXISTS fingerprint_index_metadata(track_id UUID PRIMARY KEY, profile_id VARCHAR(64), fingerprint_count BIGINT, indexed_at TIMESTAMP)")
class SqlFingerprintContractTest extends FingerprintRepositoryContract {
    @Autowired
    private FingerprintRepository index;

    @Override
    FingerprintRepository repository() {
        return index;
    }
}
