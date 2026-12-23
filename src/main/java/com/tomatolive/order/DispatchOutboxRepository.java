package com.tomatolive.order;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface DispatchOutboxRepository extends JpaRepository<DispatchOutbox, String> {

    List<DispatchOutbox> findByOrderId(String orderId);

    @Query(value = """
            SELECT * FROM dispatch_outbox
            WHERE status = 'PENDING' AND next_attempt_at <= NOW()
            ORDER BY created_at ASC
            LIMIT 50
            FOR UPDATE SKIP LOCKED
            """, nativeQuery = true)
    List<DispatchOutbox> findPendingForUpdateSkipLocked();
}
