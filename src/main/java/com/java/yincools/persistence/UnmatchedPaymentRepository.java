package com.java.yincools.persistence;

import com.java.yincools.domain.model.UnmatchedPayment;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface UnmatchedPaymentRepository extends JpaRepository<UnmatchedPayment, Long> {

    List<UnmatchedPayment> findByMatchedJobIdIsNullAndDismissedFalseOrderByReceivedOnAscIdAsc();

    boolean existsBySourceMessageId(Long sourceMessageId);
}
